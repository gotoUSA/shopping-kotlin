package io.github.gotousa.shop.order.api

import io.github.gotousa.shop.order.OrderService
import io.github.gotousa.shop.order.ShippingInfo
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET /api/orders/{id}/` and `GET /api/orders/`: who sees what, field format, filter and pages. */
class OrderApiQueryTest : ApiTestSupport() {

	@Autowired
	private lateinit var orderService: OrderService

	private val shipping = ShippingInfo("홍길동", "010-0000-0000", "06236", "서울시 강남구", "101호", "문 앞")

	/** Places an order through the synchronous path (no background task) and returns its id. */
	private fun placeOrder(userId: Long, cartId: Long, vararg productIds: Long): Long {
		if (jdbc.queryForObject("SELECT count(*) FROM shopping_carts WHERE id = ?", Int::class.java, cartId) == 0) {
			data.cart(cartId, userId)
		}
		data.fillCart(cartId, *productIds)
		return orderService.createOrderFromCart(userId, cartId, shipping).id!!
	}

	@Test
	fun `the owner sees the order in the Django field format`() {
		val orderId = placeOrder(1, 1, 10, 20)
		jdbc.update("UPDATE shopping_orders SET created_at = '2026-12-01T00:00:00.5Z' WHERE id = ?", orderId)

		val response = get("/api/orders/$orderId/")

		assertEquals(200, response.status, response.toString())
		val body = response.body!!
		assertEquals(1, body["user"].asLong())
		assertEquals("buyer1", body["user_username"].asString())
		assertEquals("결제대기", body["status_display"].asString())
		assertEquals("18000", body["total_amount"].asString())
		assertEquals("3000", body["total_shipping_fee"].asString())
		assertFalse(body["is_free_shipping"].asBoolean())
		assertTrue(body["can_cancel"].asBoolean())
		assertEquals("2026-12-01T09:00:00.500000+09:00", body["created_at"].asString())
		val items = body["order_items"]
		assertEquals(listOf(10L, 20L), items.values().map { it["product"].asLong() })
		assertEquals("10000", items[0]["subtotal"].asString())
	}

	@Test
	fun `someone else's order is a 404, the same as a missing one, but staff can see it`() {
		val orderId = placeOrder(1, 1, 10)

		val other = get("/api/orders/$orderId/", token("access.user2"))
		assertEquals(404, other.status, other.toString())
		assertEquals("No Order matches the given query.", other.body!!["detail"].asString())
		assertEquals(404, get("/api/orders/999999/").status)
		assertEquals(404, get("/api/orders/abc/").status)

		assertEquals(200, get("/api/orders/$orderId/", token("access.staff3")).status)
	}

	@Test
	fun `the list shows only the caller's orders, newest first, with item counts`() {
		val first = placeOrder(1, 1, 10)
		val second = placeOrder(1, 1, 10, 20)
		placeOrder(2, 2, 10)

		val response = get("/api/orders/")

		assertEquals(200, response.status, response.toString())
		val body = response.body!!
		assertEquals(2, body["count"].asInt())
		assertEquals(listOf(second, first), body["results"].values().map { it["id"].asLong() })
		assertEquals(listOf(2, 1), body["results"].values().map { it["item_count"].asInt() })
		assertTrue(body["next"].isNull)

		assertEquals(3, get("/api/orders/", token("access.staff3")).body!!["count"].asInt())
		assertEquals(listOf(first, second), get("/api/orders/?ordering=created_at").body!!["results"].values().map { it["id"].asLong() })
	}

	@Test
	fun `pages, the status filter and invalid values behave like DRF`() {
		val ids = (1..3).map { placeOrder(1, 1, 10) }
		jdbc.update("UPDATE shopping_orders SET status = 'confirmed' WHERE id = ?", ids[0])

		val page1 = get("/api/orders/?page_size=2").body!!
		assertEquals(3, page1["count"].asInt())
		assertEquals(uri("/api/orders/?page_size=2&page=2").toString(), page1["next"].asString())
		assertNull(page1["previous"].takeUnless { it.isNull })

		val page2 = get("/api/orders/?page_size=2&page=2").body!!
		assertEquals(1, page2["results"].size())
		assertEquals(uri("/api/orders/?page_size=2").toString(), page2["previous"].asString())

		assertEquals(404, get("/api/orders/?page=3").status)
		assertEquals("페이지가 유효하지 않습니다.", get("/api/orders/?page=0").body!!["detail"].asString())

		val confirmed = get("/api/orders/?status=confirmed").body!!
		assertEquals(listOf(ids[0]), confirmed["results"].values().map { it["id"].asLong() })

		val invalid = get("/api/orders/?status=unknown")
		assertEquals(400, invalid.status)
		assertEquals("올바르게 선택해 주세요. unknown 이/가 선택가능항목에 없습니다.", invalid.body!!["status"][0].asString())
	}
}
