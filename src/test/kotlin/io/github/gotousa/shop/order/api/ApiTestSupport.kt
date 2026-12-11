package io.github.gotousa.shop.order.api

import io.github.gotousa.shop.LegacyTestData
import io.github.gotousa.shop.TestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Properties

/**
 * Real HTTP against the application on a random port: the security filter chain, JSON mapping and
 * error handling run as in production. Order tasks run on the real executor, so tests that create
 * orders wait for them to finish ([awaitProcessed]) before the tables are emptied.
 *
 * Users: 1 and 2 buyers, 3 staff, 4 email not verified, 5 inactive. Tokens come from simplejwt.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration::class)
abstract class ApiTestSupport {
	@Autowired
	protected lateinit var jdbc: JdbcTemplate

	@Autowired
	private lateinit var environment: Environment

	protected val data by lazy { LegacyTestData(jdbc) }
	protected val json: JsonMapper = JsonMapper.builder().build()
	private val http: HttpClient = HttpClient.newHttpClient()

	data class Response(val status: Int, val body: JsonNode?, val headers: Map<String, List<String>>) {
		override fun toString() = "$status $body"
	}

	@BeforeEach
	fun resetData() {
		data.reset()
		data.user(1)
		data.user(2)
		data.user(3, isStaff = true)
		data.user(4, emailVerified = false)
		data.user(5, isActive = false)
		data.product(10, BigDecimal("10000"), stock = 5)
		data.product(20, BigDecimal("8000"), stock = 5)
	}

	@AfterEach
	fun truncateData() {
		awaitProcessed()
		data.truncate()
	}

	/** Waits until no order is pending with zero items, i.e. every dispatched task has run. */
	protected fun awaitProcessed() {
		data.awaitUntil(description = "order tasks finished") {
			jdbc.queryForObject(
				"""
				SELECT count(*) FROM shopping_orders o
				WHERE o.status = 'pending' AND o.cart_id IS NOT NULL
				  AND NOT EXISTS (SELECT 1 FROM shopping_order_items i WHERE i.order_id = o.id)
				""".trimIndent(),
				Int::class.java,
			) == 0
		}
	}

	protected fun get(path: String, token: String? = TOKENS.getProperty("access.user1")): Response =
		send(HttpRequest.newBuilder(uri(path)).GET(), token)

	protected fun post(path: String, body: String, token: String? = TOKENS.getProperty("access.user1")): Response =
		send(
			HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body)),
			token,
		)

	protected fun token(name: String): String = TOKENS.getProperty(name) ?: error("no token $name")

	protected fun uri(path: String): URI = URI.create("http://localhost:${environment.getProperty("local.server.port")}$path")

	private fun send(builder: HttpRequest.Builder, token: String?): Response {
		if (token != null) builder.header("Authorization", "Bearer $token")
		val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
		val body = response.body().takeIf { it.isNotBlank() }?.let { json.readTree(it) }
		return Response(response.statusCode(), body, response.headers().map())
	}

	protected companion object {
		val TOKENS = Properties().apply {
			ApiTestSupport::class.java.getResourceAsStream("/jwt/simplejwt-tokens.properties")!!.use { load(it) }
		}

		const val SHIPPING = """
			{"shipping_name": "홍길동", "shipping_phone": "010-0000-0000", "shipping_postal_code": "06236",
			 "shipping_address": "서울시 강남구", "shipping_address_detail": "101호", "order_memo": "문 앞"}
		"""
	}
}
