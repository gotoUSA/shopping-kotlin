package io.github.gotousa.shop.order

import io.github.gotousa.shop.LegacyTestData
import io.github.gotousa.shop.TestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The asynchronous path one step at a time. Dispatching only records the call; each test runs
 * [OrderProcessor.process] itself, the way the Django tests run Celery tasks eagerly.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class, OrderHybridTest.RecordingDispatcherConfig::class)
class OrderHybridTest(
	@Autowired private val orderService: OrderService,
	@Autowired private val processor: OrderProcessor,
	@Autowired private val republisher: StalledOrderRepublisher,
	@Autowired private val dispatcher: RecordingDispatcher,
	@Autowired private val jdbc: JdbcTemplate,
) {
	private val data = LegacyTestData(jdbc)
	private val shipping = ShippingInfo("홍길동", "010-0000-0000", "06236", "서울시 강남구", "101호")

	/** Records dispatches; can be told to fail, like a broker that is down. */
	class RecordingDispatcher(private val jdbc: JdbcTemplate) : OrderTaskDispatcher {
		data class Call(val orderId: Long, val cartId: Long, val orderVisibleToOtherConnections: Boolean)

		val calls = mutableListOf<Call>()
		var failing = false

		override fun dispatch(orderId: Long, cartId: Long) {
			if (failing) throw IllegalStateException("broker unavailable")
			// Checked from another thread: on this thread JdbcTemplate would join the order transaction
			// (same connection) and see the row even before commit.
			val visible = CompletableFuture.supplyAsync {
				jdbc.queryForObject("SELECT count(*) FROM shopping_orders WHERE id = ?", Int::class.java, orderId) == 1
			}.get(10, TimeUnit.SECONDS)
			calls += Call(orderId, cartId, visible)
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	class RecordingDispatcherConfig {
		@Bean
		@Primary
		fun recordingDispatcher(jdbc: JdbcTemplate) = RecordingDispatcher(jdbc)
	}

	@BeforeEach
	fun setUp() {
		data.reset()
		dispatcher.calls.clear()
		dispatcher.failing = false
		data.user(1)
		data.product(10, BigDecimal("10000"), stock = 5)
		data.product(20, BigDecimal("8000"), stock = 5)
		data.cart(1, userId = 1)
		data.fillCart(1, 10, 20, quantity = 2)
	}

	@AfterEach
	fun tearDown() = data.truncate()

	@Test
	fun `accepting an order records it, deactivates the cart and dispatches after commit`() {
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)

		assertEquals("pending", data.orderStatus(order.id!!))
		assertEquals(1L, order.cartId)
		assertEquals(false, data.cartActive(1))
		assertEquals(mapOf(10L to 2, 20L to 2), data.cartContents(1), "items stay until the task runs")
		assertEquals(5, data.stock(10), "stock untouched until the task runs")
		assertEquals(listOf(RecordingDispatcher.Call(order.id!!, 1, orderVisibleToOtherConnections = true)), dispatcher.calls)
	}

	@Test
	fun `a rejected order is not dispatched`() {
		data.user(2)
		data.cart(2, userId = 2) // no items
		assertFailsWith<EmptyCartException> { orderService.createOrderHybrid(userId = 2, cartId = 2, shipping) }
		assertEquals(0, data.count("shopping_orders"))
		assertTrue(dispatcher.calls.isEmpty())
	}

	@Test
	fun `the same cart cannot be ordered twice`() {
		orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		assertFailsWith<CartAlreadyOrderedException> { orderService.createOrderHybrid(userId = 1, cartId = 1, shipping) }
		assertEquals(1, data.count("shopping_orders"))
	}

	@Test
	fun `the task takes stock, writes items and confirms`() {
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)

		val result = processor.process(order.id!!, 1)

		assertEquals(ProcessResult.Confirmed, result)
		assertEquals("confirmed", data.orderStatus(order.id!!))
		assertEquals(2, data.orderItemCount(order.id!!))
		assertEquals(3, data.stock(10))
		assertEquals(3, data.stock(20))
		assertEquals(emptyMap(), data.cartContents(1))
	}

	@Test
	fun `a second delivery of the same task changes nothing`() {
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		processor.process(order.id!!, 1)

		val second = processor.process(order.id!!, 1)

		assertEquals(ProcessResult.AlreadyProcessed("confirmed"), second)
		assertEquals(3, data.stock(10), "stock taken once")
		assertEquals(2, data.orderItemCount(order.id!!))
	}

	@Test
	fun `a shortage fails the order, gives back stock already taken and reactivates the cart`() {
		data.fillCart(1, 10, 20, quantity = 1)
		jdbc.update("UPDATE shopping_cart_items SET quantity = 9 WHERE product_id = 20") // 10 fits, 20 is short
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)

		val result = processor.process(order.id!!, 1)

		assertIs<ProcessResult.Failed>(result)
		assertEquals("failed", data.orderStatus(order.id!!))
		assertEquals("재고 부족: Product 20 (요청: 9개, 재고: 5개)", data.failureReason(order.id!!))
		assertEquals(5, data.stock(10), "product 10 was taken, then given back")
		assertEquals(5, data.stock(20))
		assertEquals(true, data.cartActive(1))
		assertEquals(mapOf(10L to 1, 20L to 9), data.cartContents(1))
		// Django commits the item written before the shortage together with the failed order.
		assertEquals(1, data.orderItemCount(order.id!!))
	}

	@Test
	fun `on failure, items move to a cart the user started meanwhile`() {
		jdbc.update("UPDATE shopping_cart_items SET quantity = 9 WHERE product_id = 20")
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		data.cart(2, userId = 1) // new active cart while the order waits
		data.fillCart(2, 20, quantity = 1)

		processor.process(order.id!!, 1)

		assertEquals(false, data.cartActive(1), "old cart stays inactive: one active cart per user")
		assertEquals(mapOf(10L to 2, 20L to 1), data.cartContents(2), "product 20 keeps the newer quantity")
		assertEquals(mapOf(20L to 9), data.cartContents(1), "the duplicate stays behind")
	}

	@Test
	fun `an order whose dispatch failed is dispatched again by the republisher`() {
		dispatcher.failing = true
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		assertEquals("pending", data.orderStatus(order.id!!), "dispatch failure does not undo the committed order")
		dispatcher.failing = false

		assertEquals(0, republisher.run().candidates, "too recent to count as stalled")

		data.ageOrder(order.id!!, minutes = 6)
		val result = republisher.run()

		assertEquals(RepublishResult(1, republished = 1, abandoned = 0, skipped = 0, errors = emptyList()), result)
		assertEquals(order.id, dispatcher.calls.single().orderId)
		assertEquals(ProcessResult.Confirmed, processor.process(order.id!!, 1))
	}

	@Test
	fun `an order stalled past the give-up time is closed and the cart given back`() {
		dispatcher.failing = true
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		data.ageOrder(order.id!!, minutes = 31)

		val result = republisher.run()

		assertEquals(1, result.abandoned)
		assertEquals("failed", data.orderStatus(order.id!!))
		assertEquals(ORDER_STALLED_FAILURE_REASON, data.failureReason(order.id!!))
		assertEquals(true, data.cartActive(1))
		assertEquals(5, data.stock(10), "nothing to give back: stock was never taken")
	}

	@Test
	fun `processed orders are not republished`() {
		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		processor.process(order.id!!, 1)
		data.ageOrder(order.id!!, minutes = 60)
		dispatcher.calls.clear()

		assertEquals(0, republisher.run().candidates)
		assertTrue(dispatcher.calls.isEmpty())
	}
}
