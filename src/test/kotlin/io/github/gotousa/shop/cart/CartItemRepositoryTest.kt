package io.github.gotousa.shop.cart

import io.github.gotousa.shop.TestcontainersConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.jdbc.Sql
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import kotlin.test.assertEquals

@SpringBootTest
@Import(TestcontainersConfiguration::class)
@Transactional
@Sql("/db/fixture-two-products.sql")
class CartItemRepositoryTest(
	@Autowired private val cartItems: CartItemRepository,
) {

	@Test
	fun `reads Django rows and returns them in product id order, not insertion order`() {
		val newestFirst = cartItems.findAll().sortedByDescending { it.addedAt }
		assertEquals(listOf(20L, 10L), newestFirst.map { it.product.id }, "precondition: insertion order is reversed")

		val lockOrder = cartItems.findLockOrder(cartId = 1L)

		assertEquals(listOf(10L, 20L), lockOrder.map { it.product.id })
		assertEquals(listOf(1, 2), lockOrder.map { it.quantity })
		assertEquals(BigDecimal("25000"), lockOrder[1].product.price)
		assertEquals(20, lockOrder[1].product.stock)
	}
}
