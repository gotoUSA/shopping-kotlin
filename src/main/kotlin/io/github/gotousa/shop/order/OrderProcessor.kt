package io.github.gotousa.shop.order

import io.github.gotousa.shop.cart.CartItemRepository
import io.github.gotousa.shop.cart.CartRepository
import io.github.gotousa.shop.catalog.ProductRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.OffsetDateTime

sealed interface ProcessResult {
	data object Confirmed : ProcessResult

	/** The order was no longer pending: a second delivery of the same task, or the republisher closed it. */
	data class AlreadyProcessed(val status: String) : ProcessResult

	data class Failed(val reason: String) : ProcessResult
}

/** Reason Django writes when the republisher gives up on an order (constants.ORDER_STALLED_FAILURE_REASON). */
const val ORDER_STALLED_FAILURE_REASON = "주문 처리 지연"

/**
 * Port of the Django Celery task `process_order_heavy_tasks` and its helpers
 * `_restore_cart` / `_abandon_stalled_order` (shopping/tasks/order_tasks.py), without point usage.
 */
@Service
class OrderProcessor(
	private val orders: OrderRepository,
	private val orderItems: OrderItemRepository,
	private val carts: CartRepository,
	private val cartItems: CartItemRepository,
	private val products: ProductRepository,
	private val stock: StockReservation,
	private val clock: Clock,
) {
	private val log = LoggerFactory.getLogger(javaClass)

	/**
	 * Safe to run more than once for the same order: the order row is locked first and anything
	 * but `pending` is skipped, so a late duplicate delivery or a republished task does nothing.
	 */
	@Transactional
	fun process(orderId: Long, cartId: Long): ProcessResult {
		val order = orders.findByIdForUpdate(orderId) ?: throw OrderException("주문을 찾을 수 없습니다. (order_id=$orderId)")
		if (order.status != "pending") {
			log.warn("order already processed: order_id={}, status={}", orderId, order.status)
			return ProcessResult.AlreadyProcessed(order.status)
		}
		carts.findByIdForUpdate(cartId) ?: throw OrderException("장바구니를 찾을 수 없습니다. (cart_id=$cartId)")

		when (val result = stock.reserve(order, cartId)) {
			is ReservationResult.Shortage -> {
				// This branch commits (the order is marked failed), so stock decreased earlier in the
				// loop has to be given back explicitly; a rollback would not happen.
				for (line in result.reservedBefore) products.increaseStock(line.productId, line.quantity)
				val reason = "재고 부족: ${result.productName} (요청: ${result.requested}개, 재고: ${result.available}개)"
				markFailed(order, reason)
				restoreCart(cartId)
				log.error("order failed: order_id={}, reason={}", orderId, reason)
				return ProcessResult.Failed(reason)
			}
			is ReservationResult.Reserved -> Unit
		}

		order.status = "confirmed"
		order.updatedAt = OffsetDateTime.now(clock)
		cartItems.deleteAllInCart(cartId)
		log.info("order confirmed: order_id={}", orderId)
		return ProcessResult.Confirmed
	}

	/**
	 * Closes an order that was never processed (pending, no items) and gives the cart back.
	 * Nothing else needs undoing: stock is only taken when items are written.
	 *
	 * @return false when, after locking, the order turned out to be processed in the meantime
	 */
	@Transactional
	fun abandonStalled(orderId: Long): Boolean {
		val order = orders.findByIdForUpdate(orderId) ?: return false
		if (order.status != "pending" || orderItems.existsByOrder_Id(orderId)) {
			log.info("stalled order skipped: order_id={}, status={}", orderId, order.status)
			return false
		}
		markFailed(order, ORDER_STALLED_FAILURE_REASON)
		order.cartId?.let { restoreCart(it) }
		log.warn("stalled order closed: order_id={}, order_number={}", orderId, order.orderNumber)
		return true
	}

	/**
	 * Gives the ordered cart's items back to the user, inside the caller's transaction.
	 *
	 * The user may have started a new cart while the order was being processed. Only one active cart
	 * per user is allowed (partial unique index), so re-activating the old cart would violate it and
	 * roll back the whole failure handling. In that case the items move to the new cart instead; a
	 * product already in the new cart keeps the quantity the user chose there.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	fun restoreCart(cartId: Long) {
		val cart = carts.findByIdForUpdate(cartId) ?: return
		val activeCart = cart.userId?.let { carts.findOtherActiveCartsForUpdate(it, cartId).firstOrNull() }
		if (activeCart == null) {
			cart.isActive = true
			log.info("cart restored: cart_id={}", cartId)
			return
		}
		val moved = cartItems.moveItemsNotIn(cartId, activeCart)
		log.info("cart restored: cart_id={} -> active_cart_id={}, moved_items={}", cartId, activeCart.id, moved)
	}

	private fun markFailed(order: Order, reason: String) {
		order.status = "failed"
		order.failureReason = reason
		order.updatedAt = OffsetDateTime.now(clock)
	}
}
