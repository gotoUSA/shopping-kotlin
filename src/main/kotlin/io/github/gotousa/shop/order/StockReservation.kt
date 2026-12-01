package io.github.gotousa.shop.order

import io.github.gotousa.shop.cart.CartItemRepository
import io.github.gotousa.shop.catalog.ProductRepository
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/** Stock taken for one product, so it can be given back. */
data class ReservedLine(val productId: Long, val quantity: Int)

sealed interface ReservationResult {
	data class Reserved(val lines: List<ReservedLine>) : ReservationResult

	/** Stopped at [productId]; [reservedBefore] were already decreased in this transaction. */
	data class Shortage(
		val productId: Long,
		val productName: String,
		val requested: Int,
		val available: Int,
		val reservedBefore: List<ReservedLine>,
	) : ReservationResult
}

/**
 * The stock-locking core shared by both Django order paths
 * (`_create_order_items_and_decrease_stock` and `process_order_heavy_tasks`):
 * products are locked in ascending id order, stock is re-checked under the lock,
 * decreased with `stock = stock - n`, and an order item is written per cart item.
 *
 * What to do on a shortage differs per path, so this returns the result instead of throwing.
 */
@Component
class StockReservation(
	private val cartItems: CartItemRepository,
	private val products: ProductRepository,
	private val orderItems: OrderItemRepository,
	private val entityManager: EntityManager,
) {
	@Transactional(propagation = Propagation.MANDATORY)
	fun reserve(order: Order, cartId: Long): ReservationResult {
		val reserved = mutableListOf<ReservedLine>()
		for (item in cartItems.findLockOrder(cartId)) {
			val product = item.product

			// SELECT ... FOR UPDATE that also reloads the row.
			// findLockOrder already put this product in the persistence context with a value read
			// before any lock. A locking query for an entity that is already managed returns the
			// managed instance without overwriting its fields, so the stock check below would use
			// the old value. refresh() re-reads the row under the lock.
			entityManager.refresh(product, LockModeType.PESSIMISTIC_WRITE)

			if (product.stock < item.quantity) {
				return ReservationResult.Shortage(product.id!!, product.name, item.quantity, product.stock, reserved.toList())
			}
			products.decreaseStock(product.id!!, item.quantity)
			reserved += ReservedLine(product.id!!, item.quantity)

			orderItems.save(
				OrderItem(
					order = order,
					product = product,
					productName = product.name,
					quantity = item.quantity,
					price = product.price,
				),
			)
		}
		return ReservationResult.Reserved(reserved.toList())
	}
}
