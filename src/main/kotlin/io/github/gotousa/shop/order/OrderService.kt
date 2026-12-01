package io.github.gotousa.shop.order

import io.github.gotousa.shop.cart.CartItemRepository
import io.github.gotousa.shop.cart.CartRepository
import io.github.gotousa.shop.user.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

open class OrderException(message: String) : RuntimeException(message)

class EmptyCartException : OrderException("장바구니가 비어있습니다.")

class CartAlreadyOrderedException : OrderException("이미 주문이 진행 중이거나 완료된 장바구니입니다.")

class InsufficientStockException(val productId: Long, productName: String, requested: Int, available: Int) :
	OrderException("${productName}의 재고가 부족합니다. (요청: ${requested}개, 재고: ${available}개)")

data class ShippingInfo(
	val name: String,
	val phone: String,
	val postalCode: String,
	val address: String,
	val addressDetail: String,
	val memo: String = "",
)

/** Published inside the order transaction; handled only after it commits (see [OrderPlacedListener]). */
data class OrderPlacedEvent(val orderId: Long, val cartId: Long)

/**
 * Port of Django `OrderService` order creation (shopping/services/order_service.py), without point usage.
 *
 * - [createOrderFromCart]: synchronous path, everything in one transaction.
 * - [createOrderHybrid]: the path the Django order API uses. Records the order, deactivates the
 *   cart, and hands stock work to a background task after commit ([OrderProcessor]).
 */
@Service
class OrderService(
	private val carts: CartRepository,
	private val cartItems: CartItemRepository,
	private val users: UserRepository,
	private val orders: OrderRepository,
	private val stock: StockReservation,
	private val events: ApplicationEventPublisher,
	private val clock: Clock,
) {
	private val log = LoggerFactory.getLogger(javaClass)

	@Transactional
	fun createOrderFromCart(userId: Long, cartId: Long, shipping: ShippingInfo): Order {
		// Lock the cart row: the same cart cannot be ordered twice at once.
		carts.findByIdForUpdate(cartId) ?: throw OrderException("장바구니를 찾을 수 없습니다. (cart_id=$cartId)")
		if (!cartItems.existsByCart_Id(cartId)) throw EmptyCartException()

		val order = insertPendingOrder(userId, cartId, shipping, linkCart = false)

		when (val result = stock.reserve(order, cartId)) {
			is ReservationResult.Reserved -> Unit
			// Throwing rolls back the whole transaction, including stock already decreased.
			is ReservationResult.Shortage ->
				throw InsufficientStockException(result.productId, result.productName, result.requested, result.available)
		}

		// The cart row stays active in the Django synchronous path; only its items are removed.
		cartItems.deleteAllInCart(cartId)
		log.info("order created: order_id={}, order_number={}, user_id={}", order.id, order.orderNumber, userId)
		return order
	}

	/**
	 * Django `create_order_hybrid`. Returns a pending order; stock is handled by [OrderProcessor].
	 *
	 * Difference from Django: Django computes the amounts before taking the cart lock (outside the
	 * transaction) and re-checks inside; here everything runs after the cart lock.
	 */
	@Transactional
	fun createOrderHybrid(userId: Long, cartId: Long, shipping: ShippingInfo): Order {
		val cart = carts.findByIdForUpdate(cartId) ?: throw OrderException("장바구니를 찾을 수 없습니다. (cart_id=$cartId)")
		// A deactivated cart means an order from it is in progress or done: no duplicate order.
		if (!cart.isActive) throw CartAlreadyOrderedException()
		if (!cartItems.existsByCart_Id(cartId)) throw EmptyCartException()

		val order = insertPendingOrder(userId, cartId, shipping, linkCart = true)
		cart.isActive = false

		// Handled after commit, so the background task never looks for an order that is not committed yet.
		events.publishEvent(OrderPlacedEvent(order.id!!, cartId))
		log.info("order accepted: order_id={}, order_number={}", order.id, order.orderNumber)
		return order
	}

	/**
	 * Inserts the pending order for the items in [cartId]. With [linkCart] the order records the cart
	 * (`orders.cart_id`), which the background task and the republisher need; the Django
	 * synchronous path leaves it empty.
	 */
	private fun insertPendingOrder(userId: Long, cartId: Long, shipping: ShippingInfo, linkCart: Boolean): Order {
		val totalAmount = cartItems.totalAmount(cartId)
		val fee = ShippingFee.calculate(totalAmount, shipping.postalCode)
		val totalPayment = totalAmount + fee.shippingFee + fee.additionalFee
		val usePoints = 0
		val finalAmount = (totalPayment - BigDecimal(usePoints)).max(BigDecimal.ZERO)

		val user = users.findById(userId).orElseThrow { OrderException("사용자를 찾을 수 없습니다. (user_id=$userId)") }
		val now = OffsetDateTime.now(clock)
		val order = orders.save(
			Order(
				userId = userId,
				status = "pending",
				totalAmount = totalAmount,
				shippingFee = fee.shippingFee,
				additionalShippingFee = fee.additionalFee,
				isFreeShipping = fee.isFreeShipping,
				usedPoints = usePoints,
				finalAmount = finalAmount,
				shippingName = shipping.name,
				shippingPhone = shipping.phone,
				shippingPostalCode = shipping.postalCode,
				shippingAddress = shipping.address,
				shippingAddressDetail = shipping.addressDetail,
				orderMemo = shipping.memo,
				earnRateAtOrder = user.earnRate().toShort(),
				membershipAtOrder = user.membershipLevel,
				createdAt = now,
				updatedAt = now,
			),
		)
		if (linkCart) order.cartId = cartId
		// Django's post_save signal: insert first, then set the number from the new id.
		order.orderNumber = orderNumber(order.id!!, now)
		return order
	}

	companion object {
		private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd")

		/**
		 * Django: `timezone.now().strftime("%Y%m%d") + f"{id:06d}"`. `timezone.now()` is UTC, so an
		 * order placed before 09:00 KST carries the previous day's date. Kept as is.
		 */
		fun orderNumber(id: Long, at: OffsetDateTime): String =
			at.withOffsetSameInstant(ZoneOffset.UTC).format(DATE) + "%06d".format(id)
	}
}
