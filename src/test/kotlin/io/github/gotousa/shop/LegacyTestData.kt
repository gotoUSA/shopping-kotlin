package io.github.gotousa.shop

import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime

/**
 * Committed test rows written with plain SQL, shaped like the rows the Django application writes.
 *
 * Concurrency tests cannot run inside a test-managed transaction (each worker thread needs its own
 * committed view), so they set up and clean up data through this helper instead of @Sql + rollback.
 */
class LegacyTestData(private val jdbc: JdbcTemplate) {

	/** Empties every table this project touches, leaving the database as other test classes expect it. */
	fun truncate() {
		jdbc.execute(
			"""
			TRUNCATE shopping_order_items, shopping_orders, shopping_cart_items, shopping_carts,
			         shopping_product, shopping_category, shopping_users
			RESTART IDENTITY CASCADE
			""".trimIndent(),
		)
	}

	/** [truncate] plus the one category every product needs. */
	fun reset() {
		truncate()
		jdbc.update(
			"""
			INSERT INTO shopping_category (id, name, slug, description, created_at, updated_at, is_active,
			    lft, rght, tree_id, level)
			VALUES (1, 'test', 'test', '', now(), now(), true, 1, 2, 1, 0)
			""".trimIndent(),
		)
	}

	fun user(
		id: Long,
		membershipLevel: String = "bronze",
		isStaff: Boolean = false,
		isActive: Boolean = true,
		emailVerified: Boolean = true,
	) {
		jdbc.update(
			"""
			INSERT INTO shopping_users (id, password, is_superuser, username, first_name, last_name, email,
			    is_staff, is_active, date_joined, phone_number, postal_code, address, address_detail,
			    is_email_verified, is_phone_verified, agree_marketing_email, agree_marketing_sms,
			    membership_level, points, is_withdrawn, is_seller)
			VALUES (?, '!', false, ?, '', '', ?, ?, ?, now(), '', '', '', '',
			    ?, false, false, false, ?, 0, false, false)
			""".trimIndent(),
			id, "buyer$id", "buyer$id@example.com", isStaff, isActive, emailVerified, membershipLevel,
		)
	}

	fun product(id: Long, price: BigDecimal, stock: Int) {
		jdbc.update(
			"""
			INSERT INTO shopping_product (id, name, slug, description, short_description, price, stock,
			    is_available, sku, brand, tags, view_count, sold_count, created_at, updated_at, is_active,
			    category_id)
			VALUES (?, ?, ?, '', '', ?, ?, true, ?, '', '', 0, 0, now(), now(), true, 1)
			""".trimIndent(),
			id, "Product $id", "product-$id", price, stock, "SKU-$id",
		)
	}

	fun cart(id: Long, userId: Long) {
		jdbc.update(
			"INSERT INTO shopping_carts (id, is_active, created_at, updated_at, user_id) VALUES (?, true, now(), now(), ?)",
			id, userId,
		)
	}

	/** Adds items in the given order, each one second after the previous (Django orders by -added_at). */
	fun fillCart(cartId: Long, vararg productIdsInAddOrder: Long, quantity: Int = 1) {
		jdbc.update("DELETE FROM shopping_cart_items WHERE cart_id = ?", cartId)
		val start = OffsetDateTime.parse("2026-12-01T10:00:00+09:00")
		productIdsInAddOrder.forEachIndexed { i, productId ->
			val at = start.plusSeconds(i.toLong())
			jdbc.update(
				"""
				INSERT INTO shopping_cart_items (quantity, added_at, updated_at, cart_id, product_id, price_at_add)
				SELECT ?, ?, ?, ?, id, price FROM shopping_product WHERE id = ?
				""".trimIndent(),
				quantity, at, at, cartId, productId,
			)
		}
	}

	/** Product ids in Django's default `cart.items.all()` order (newest first). */
	fun djangoDefaultOrder(cartId: Long): List<Long> =
		jdbc.queryForList(
			"SELECT product_id FROM shopping_cart_items WHERE cart_id = ? ORDER BY added_at DESC",
			Long::class.java, cartId,
		).map { it!! }

	fun stock(productId: Long): Int =
		jdbc.queryForObject("SELECT stock FROM shopping_product WHERE id = ?", Int::class.java, productId)!!

	fun count(table: String): Int =
		jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java)!!

	fun orderStatus(orderId: Long): String =
		jdbc.queryForObject("SELECT status FROM shopping_orders WHERE id = ?", String::class.java, orderId)!!

	fun failureReason(orderId: Long): String =
		jdbc.queryForObject("SELECT failure_reason FROM shopping_orders WHERE id = ?", String::class.java, orderId)!!

	fun orderItemCount(orderId: Long): Int =
		jdbc.queryForObject("SELECT count(*) FROM shopping_order_items WHERE order_id = ?", Int::class.java, orderId)!!

	fun cartActive(cartId: Long): Boolean =
		jdbc.queryForObject("SELECT is_active FROM shopping_carts WHERE id = ?", Boolean::class.java, cartId)!!

	/** product id to quantity for one cart. */
	fun cartContents(cartId: Long): Map<Long, Int> =
		jdbc.queryForList("SELECT product_id, quantity FROM shopping_cart_items WHERE cart_id = ?", cartId)
			.associate { (it["product_id"] as Number).toLong() to (it["quantity"] as Number).toInt() }

	/** Moves an order's creation time into the past, as if it had been waiting that long. */
	fun ageOrder(orderId: Long, minutes: Long) {
		jdbc.update("UPDATE shopping_orders SET created_at = now() - make_interval(mins => ?) WHERE id = ?", minutes.toInt(), orderId)
	}

	/** Polls until [condition] holds, failing after [timeoutMillis]. */
	fun awaitUntil(timeoutMillis: Long = 30_000, description: String, condition: () -> Boolean) {
		val deadline = System.currentTimeMillis() + timeoutMillis
		while (!condition()) {
			check(System.currentTimeMillis() < deadline) { "timed out waiting for: $description" }
			Thread.sleep(50)
		}
	}
}
