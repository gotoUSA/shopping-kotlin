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
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Not @Transactional: every order runs in its own committed transaction, as in production,
 * so that concurrent orders really contend for the same rows.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class OrderServiceTest(
	@Autowired private val orderService: OrderService,
	@Autowired private val orderItems: OrderItemRepository,
	@Autowired jdbc: JdbcTemplate,
) {
	private val data = LegacyTestData(jdbc)
	private val shipping = ShippingInfo("홍길동", "010-0000-0000", "06236", "서울시 강남구", "101호")

	@BeforeEach
	fun setUp() = data.reset()

	@AfterEach
	fun tearDown() = data.truncate()

	@Test
	fun `creates order, items and stock change like the Django synchronous path`() {
		data.user(1, membershipLevel = "gold")
		data.product(10, BigDecimal("10000"), stock = 5)
		data.product(20, BigDecimal("8000"), stock = 5)
		data.cart(1, userId = 1)
		data.fillCart(1, 10, 20, quantity = 2) // 10000*2 + 8000*2 = 36000

		val order = orderService.createOrderFromCart(userId = 1, cartId = 1, shipping)

		assertEquals(BigDecimal("36000"), order.totalAmount)
		assertEquals(BigDecimal.ZERO, order.shippingFee, "36000 >= 30000: free shipping")
		assertEquals(true, order.isFreeShipping)
		assertEquals(BigDecimal("36000"), order.finalAmount)
		assertEquals("pending", order.status)
		assertEquals(3.toShort(), order.earnRateAtOrder, "gold = 3%")
		assertEquals("gold", order.membershipAtOrder)
		assertTrue(order.orderNumber!!.matches(Regex("""\d{8}0{5}1""")), "yyyyMMdd + 6-digit id: ${order.orderNumber}")

		val items = orderItems.findAllByOrder_Id(order.id!!).sortedBy { it.productName }
		assertEquals(listOf("Product 10" to 2, "Product 20" to 2), items.map { it.productName to it.quantity })
		assertEquals(3, data.stock(10))
		assertEquals(3, data.stock(20))
		assertEquals(0, data.count("shopping_cart_items"), "cart emptied")
		assertEquals(1, data.count("shopping_carts"), "cart row kept")
	}

	@Test
	fun `insufficient stock rolls back the whole order`() {
		data.user(1)
		data.product(10, BigDecimal("10000"), stock = 5)
		data.product(20, BigDecimal("10000"), stock = 1)
		data.cart(1, userId = 1)
		data.fillCart(1, 10, 20, quantity = 2)

		val e = assertFailsWith<InsufficientStockException> { orderService.createOrderFromCart(1, 1, shipping) }

		assertEquals(20L, e.productId)
		assertEquals(5, data.stock(10), "product 10 was decreased before product 20 failed, and rolled back")
		assertEquals(0, data.count("shopping_orders"))
		assertEquals(2, data.count("shopping_cart_items"), "cart untouched")
	}

	@Test
	fun `empty cart is rejected`() {
		data.user(1)
		data.cart(1, userId = 1)

		assertFailsWith<EmptyCartException> { orderService.createOrderFromCart(1, 1, shipping) }
	}

	/**
	 * Last unit, two buyers at the same moment: exactly one order, the other gets a stock error.
	 * The loser must see the stock the winner left (0) after acquiring the lock, not the value it
	 * read before the lock; otherwise it passes the check and fails on the CHECK (stock >= 0)
	 * constraint instead of with InsufficientStockException.
	 */
	@Test
	fun `last unit goes to exactly one of two concurrent buyers`() {
		data.product(10, BigDecimal("10000"), stock = 1)
		for (id in 1L..2L) {
			data.user(id)
			data.cart(id, userId = id)
			data.fillCart(id, 10)
		}

		val results = runConcurrently(2) { i -> orderService.createOrderFromCart(userId = i + 1L, cartId = i + 1L, shipping) }

		assertEquals(1, results.count { it.isSuccess }, "results: $results")
		assertIs<InsufficientStockException>(results.single { it.isFailure }.exceptionOrNull(), "results: $results")
		assertEquals(0, data.stock(10))
		assertEquals(1, data.count("shopping_orders"))
	}

	/**
	 * Kotlin counterpart of Django `TestOrderLockOrderInvariant.test_opposite_cart_order_does_not_deadlock`
	 * (same scenario: two products, two carts filled in opposite order, both ordered at once, 10 rounds).
	 * The Django test goes through the API and the Celery path; this one calls the synchronous service.
	 *
	 * If products were locked in Django's default cart order (newest first) instead of by product id,
	 * the two transactions would each hold one product and wait for the other, and PostgreSQL would
	 * abort one of them with a deadlock error.
	 */
	@Test
	fun `carts filled in opposite order do not deadlock`() {
		val rounds = 10
		val initialStock = 100
		data.product(10, BigDecimal("10000"), initialStock)
		data.product(20, BigDecimal("10000"), initialStock)
		for (id in 1L..2L) {
			data.user(id)
			data.cart(id, userId = id)
		}

		repeat(rounds) { round ->
			data.fillCart(1, 10, 20)
			data.fillCart(2, 20, 10)
			if (round == 0) {
				assertEquals(data.djangoDefaultOrder(1), data.djangoDefaultOrder(2).reversed(), "precondition: opposite order")
			}

			val results = runConcurrently(2) { i -> orderService.createOrderFromCart(userId = i + 1L, cartId = i + 1L, shipping) }

			assertTrue(results.all { it.isSuccess }, "round $round: $results")
		}

		assertEquals(rounds * 2, data.count("shopping_orders"))
		assertEquals(initialStock - rounds * 2, data.stock(10))
		assertEquals(initialStock - rounds * 2, data.stock(20))
	}

	/** Runs [action] on [threads] threads released at the same instant by a barrier. */
	private fun <T> runConcurrently(threads: Int, action: (Int) -> T): List<Result<T>> {
		val barrier = CyclicBarrier(threads)
		val pool = Executors.newFixedThreadPool(threads)
		try {
			val futures = (0 until threads).map { i ->
				pool.submit<Result<T>> {
					barrier.await(30, TimeUnit.SECONDS)
					runCatching { action(i) }
				}
			}
			return futures.map { it.get(60, TimeUnit.SECONDS) }
		} finally {
			pool.shutdownNow()
		}
	}
}
