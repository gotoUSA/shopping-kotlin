package io.github.gotousa.shop.order.api

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import javax.sql.DataSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `POST /api/orders/`: the checks before the order, the 202 answer, and resent or simultaneous requests. */
class OrderApiCreateTest : ApiTestSupport() {

	@Autowired
	private lateinit var dataSource: DataSource

	private fun fillCartOfUser1() {
		data.cart(1, userId = 1)
		data.fillCart(1, 10, 20, quantity = 2)
	}

	private fun orderCount(): Int = data.count("shopping_orders")

	@Test
	fun `an order is accepted with 202 and confirmed in the background`() {
		fillCartOfUser1()

		val response = post("/api/orders/", SHIPPING)

		assertEquals(202, response.status, response.toString())
		val body = response.body!!
		val orderId = body["order_id"].asLong()
		assertEquals("pending", body["status"].asString())
		assertEquals("/api/orders/$orderId/", body["status_url"].asString())
		assertTrue(body["order_number"].asString().endsWith("%06d".format(orderId)))
		assertFalse(data.cartActive(1), "the cart is deactivated when the order is accepted")

		// Follow status_url the way a client would, until the background task has run.
		data.awaitUntil(description = "order confirmed") {
			get(body["status_url"].asString()).body!!["status"].asString() == "confirmed"
		}
		val detail = get("/api/orders/$orderId/").body!!
		assertEquals(2, detail["order_items"].size())
		assertEquals("36000", detail["total_amount"].asString())
		assertEquals(3, data.stock(10))
		assertEquals(3, data.stock(20))
	}

	@Test
	fun `a resent request returns the order already accepted instead of a second order`() {
		fillCartOfUser1()
		val first = post("/api/orders/", SHIPPING)
		assertEquals(202, first.status, first.toString())

		val again = post("/api/orders/", SHIPPING)

		assertEquals(200, again.status, again.toString())
		assertEquals(first.body!!["order_id"].asLong(), again.body!!["order_id"].asLong())
		assertTrue(again.body!!["idempotent"].asBoolean())
		assertEquals(1, orderCount())
	}

	/** Both responses point to the one order: the first is 202, the second answers with it as 200. */
	private fun assertOneOrderBothAnswered(responses: List<Response>, context: String) {
		assertEquals(1, orderCount(), "$context: $responses")
		assertEquals(listOf(200, 202), responses.map { it.status }.sorted(), "$context: $responses")
		val accepted = responses.single { it.status == 202 }.body!!
		val repeated = responses.single { it.status == 200 }.body!!
		assertEquals(accepted["order_id"].asLong(), repeated["order_id"].asLong(), context)
		assertTrue(repeated["idempotent"].asBoolean(), context)
	}

	private fun postTwiceAtOnce(): List<Response> {
		val barrier = CyclicBarrier(2)
		return List(2) {
			CompletableFuture.supplyAsync {
				barrier.await(10, TimeUnit.SECONDS)
				post("/api/orders/", SHIPPING)
			}
		}.map { it.get(30, TimeUnit.SECONDS) }
	}

	@Test
	fun `two requests for the same cart at the same moment create one order and both get it`() {
		repeat(5) { round ->
			awaitProcessed()
			data.truncate()
			resetData()
			fillCartOfUser1()

			assertOneOrderBothAnswered(postTwiceAtOnce(), "round $round")
		}
	}

	/**
	 * The case the timing test above usually but not always reaches: both requests pass the cart checks
	 * before either takes the cart lock. Holding the cart row lock from another connection until both
	 * requests are waiting on it makes that order certain. The later one then finds the cart deactivated
	 * by the first; Django answers it with 400, this port with the first order (200).
	 */
	@Test
	fun `a request that waited on the cart lock behind the first order gets that order`() {
		fillCartOfUser1()

		val responses = dataSource.connection.use { holder ->
			holder.autoCommit = false
			holder.createStatement().use { it.execute("SELECT id FROM shopping_carts WHERE id = 1 FOR UPDATE") }

			val pending = List(2) { CompletableFuture.supplyAsync { post("/api/orders/", SHIPPING) } }
			data.awaitUntil(description = "both requests waiting on the cart lock") {
				jdbc.queryForObject(
					"SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%shopping_carts%'",
					Int::class.java,
				) == 2
			}
			holder.commit()
			pending.map { it.get(30, TimeUnit.SECONDS) }
		}

		assertOneOrderBothAnswered(responses, "lock held")
	}

	@Test
	fun `an empty cart with no order in progress is a 400`() {
		data.cart(1, userId = 1)

		val response = post("/api/orders/", SHIPPING)

		assertEquals(400, response.status, response.toString())
		assertEquals("장바구니가 비어있습니다.", response.body!!["non_field_errors"][0].asString())
	}

	@Test
	fun `a user whose email is not verified gets 403`() {
		data.cart(4, userId = 4)
		data.fillCart(4, 10)

		val response = post("/api/orders/", SHIPPING, token("access.unverified4"))

		assertEquals(403, response.status, response.toString())
		assertTrue(response.body!!["verification_required"].asBoolean())
		assertEquals(0, orderCount())
	}

	@Test
	fun `field errors are reported per field with DRF messages`() {
		fillCartOfUser1()
		val body = """
			{"shipping_phone": "   ", "shipping_postal_code": "12345678901",
			 "shipping_address": "서울시", "use_points": 500}
		"""

		val response = post("/api/orders/", body)

		assertEquals(400, response.status, response.toString())
		val errors = response.body!!
		assertEquals("이 필드는 필수 항목입니다.", errors["shipping_name"][0].asString())
		assertEquals("이 필드는 blank일 수 없습니다.", errors["shipping_phone"][0].asString())
		assertEquals("이 필드의 글자 수가 10 이하인지 확인하세요.", errors["shipping_postal_code"][0].asString())
		assertTrue(errors["use_points"][0].asString().startsWith("포인트 사용은"))
		assertFalse(errors.has("shipping_address"))
		assertEquals(0, orderCount())
		assertTrue(data.cartActive(1))
	}

	@Test
	fun `cart problems are listed together before any order is made`() {
		fillCartOfUser1()
		jdbc.update("UPDATE shopping_product SET is_active = false WHERE id = 10")
		jdbc.update("UPDATE shopping_product SET price = 9000 WHERE id = 20")

		val response = post("/api/orders/", SHIPPING)

		assertEquals(400, response.status, response.toString())
		val messages = response.body!!["cart_items"].values().map { it.asString() }
		assertEquals(
			listOf(
				"'Product 10'은(는) 현재 판매하지 않는 상품입니다.",
				"일부 상품의 가격이 변경되었습니다. 장바구니에서 확인 후 다시 주문해주세요. (Product 20: 8000원 → 9000원)",
			),
			messages,
		)
		assertEquals(0, orderCount())
	}

	@Test
	fun `a body that is not JSON is a 400 before any check`() {
		fillCartOfUser1()

		val response = post("/api/orders/", "{not json")

		assertEquals(400, response.status, response.toString())
		assertTrue(response.body!!["detail"].asString().startsWith("JSON parse error"))
		assertEquals(0, orderCount())
	}
}
