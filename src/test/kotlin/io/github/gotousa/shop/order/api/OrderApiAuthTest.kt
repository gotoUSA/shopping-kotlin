package io.github.gotousa.shop.order.api

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tokens issued by simplejwt are accepted; everything Django's JWTAuthentication refuses is refused (401). */
class OrderApiAuthTest : ApiTestSupport() {

	@Test
	fun `a request without a token gets 401 with the DRF message and a Bearer challenge`() {
		val response = get("/api/orders/", token = null)

		assertEquals(401, response.status, response.toString())
		assertEquals("자격 인증 데이터가 제공되지 않았습니다.", response.body!!["detail"].asString())
		assertTrue(response.headers["www-authenticate"].orEmpty().any { it.startsWith("Bearer") })
	}

	@Test
	fun `an access token issued by simplejwt is accepted`() {
		val response = get("/api/orders/", token("access.user1"))

		assertEquals(200, response.status, response.toString())
	}

	@Test
	fun `tokens simplejwt would refuse are refused`() {
		val refused = listOf(
			"access.expired1", // exp passed (no leeway)
			"refresh.user1", // token_type is refresh
			"access.wrongkey1", // signed with another key
			"access.missing99", // user does not exist
			"access.inactive5", // user is inactive
		)
		for (name in refused) {
			val response = get("/api/orders/", token(name))
			assertEquals(401, response.status, "$name: $response")
		}
		assertEquals(401, get("/api/orders/", token = "not-a-jwt").status)
	}

	@Test
	fun `paths outside the order API are closed`() {
		assertEquals(403, get("/api/products/", token("access.user1")).status)
	}
}
