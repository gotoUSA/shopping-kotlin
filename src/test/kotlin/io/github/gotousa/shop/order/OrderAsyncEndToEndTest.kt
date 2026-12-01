package io.github.gotousa.shop.order

import io.github.gotousa.shop.LegacyTestData
import io.github.gotousa.shop.TestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real background threads: orders are accepted, dispatched after commit, and processed by the executor. */
@SpringBootTest(properties = ["shop.order.retry-delay=PT0.05S"])
@Import(TestcontainersConfiguration::class)
class OrderAsyncEndToEndTest(
	@Autowired private val orderService: OrderService,
	@Autowired private val dispatcher: ExecutorOrderTaskDispatcher,
	@Autowired jdbc: JdbcTemplate,
) {
	private val data = LegacyTestData(jdbc)
	private val shipping = ShippingInfo("홍길동", "010-0000-0000", "06236", "서울시 강남구", "101호")

	@BeforeEach
	fun setUp() = data.reset()

	@AfterEach
	fun tearDown() = data.truncate()

	@Test
	fun `an accepted order is confirmed in the background`() {
		data.user(1)
		data.product(10, BigDecimal("10000"), stock = 5)
		data.cart(1, userId = 1)
		data.fillCart(1, 10, quantity = 2)

		val order = orderService.createOrderHybrid(userId = 1, cartId = 1, shipping)
		data.awaitUntil(description = "order confirmed") { data.orderStatus(order.id!!) != "pending" }

		assertEquals("confirmed", data.orderStatus(order.id!!))
		assertEquals(3, data.stock(10))
	}

	/**
	 * Same scenario as Django `TestOrderLockOrderInvariant.test_opposite_cart_order_does_not_deadlock`:
	 * two users fill carts with two products in opposite order and order at the same instant, 10 rounds;
	 * all 20 orders end confirmed and each product loses exactly 20.
	 *
	 * The task retries on any exception, so a deadlock would not leave an order unprocessed: the
	 * PostgreSQL victim would simply be retried and succeed. The Django test makes deadlocks visible by
	 * running tasks eagerly with retries raising; here the retry counter must stay at zero instead.
	 */
	@Test
	fun `carts filled in opposite order are all confirmed without a single retry`() {
		val rounds = 10
		val initialStock = 100
		data.product(10, BigDecimal("10000"), initialStock)
		data.product(20, BigDecimal("10000"), initialStock)
		data.user(1)
		data.user(2)
		val retriesBefore = dispatcher.retries.get()

		val orderIds = mutableListOf<Long>()
		repeat(rounds) { round ->
			// The previous carts are deactivated by their orders; each round starts new active carts.
			val cartA = 100L + round * 2
			val cartB = cartA + 1
			data.cart(cartA, userId = 1)
			data.cart(cartB, userId = 2)
			data.fillCart(cartA, 10, 20)
			data.fillCart(cartB, 20, 10)
			if (round == 0) {
				assertEquals(data.djangoDefaultOrder(cartA), data.djangoDefaultOrder(cartB).reversed(), "precondition: opposite order")
			}

			val barrier = CyclicBarrier(2)
			val pool = Executors.newFixedThreadPool(2)
			try {
				val futures = listOf(1L to cartA, 2L to cartB).map { (userId, cartId) ->
					pool.submit<Long> {
						barrier.await(30, TimeUnit.SECONDS)
						orderService.createOrderHybrid(userId, cartId, shipping).id!!
					}
				}
				futures.forEach { orderIds += it.get(60, TimeUnit.SECONDS) }
			} finally {
				pool.shutdownNow()
			}
			// Wait for this round's tasks, so both tasks of a round contend with each other.
			data.awaitUntil(description = "round $round processed") { orderIds.takeLast(2).all { data.orderStatus(it) != "pending" } }
		}

		assertTrue(orderIds.all { data.orderStatus(it) == "confirmed" }, orderIds.associateWith { data.orderStatus(it) }.toString())
		assertEquals(rounds * 2, orderIds.size)
		assertEquals(initialStock - rounds * 2, data.stock(10))
		assertEquals(initialStock - rounds * 2, data.stock(20))
		assertEquals(0, dispatcher.retries.get() - retriesBefore, "no attempt failed (a deadlock would be retried and hidden otherwise)")
	}
}
