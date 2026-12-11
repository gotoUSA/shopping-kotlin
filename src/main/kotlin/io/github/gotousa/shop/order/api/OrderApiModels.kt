package io.github.gotousa.shop.order.api

import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * Request and response bodies of the Django order API (shopping/views/order_views.py,
 * shopping/serializers/order_serializers.py). JSON names are snake_case through
 * `spring.jackson.property-naming-strategy=SNAKE_CASE`, so `orderNumber` is written as `order_number`.
 *
 * Amounts are strings and times are Seoul-time ISO strings, because that is what DRF returns:
 * `DecimalField` with `COERCE_DECIMAL_TO_STRING` and `DateTimeField` with `TIME_ZONE = "Asia/Seoul"`.
 */

/** 202 body of `OrderViewSet.create`. Django also returns `task_id` (the Celery id); this port has no task id. */
data class OrderAcceptedResponse(
	val orderId: Long,
	val orderNumber: String,
	val status: String,
	val message: String,
	val statusUrl: String,
)

/** 200 body of `_existing_order_response`: the request is answered with the order already in progress. */
data class ExistingOrderResponse(
	val orderId: Long,
	val orderNumber: String?,
	val status: String,
	val message: String,
	val statusUrl: String,
	val idempotent: Boolean = true,
)

/** `OrderListSerializer`. */
data class OrderListItem(
	val id: Long,
	val userUsername: String?,
	val status: String,
	val statusDisplay: String,
	val totalAmount: String,
	val shippingFee: String,
	val totalShippingFee: String,
	val usedPoints: Int,
	val finalAmount: String,
	val itemCount: Long,
	val createdAt: String,
)

/** `OrderItemSerializer` without `product_info` (the product card belongs to the catalog API, which is not ported). */
data class OrderItemView(
	val id: Long,
	val product: Long?,
	val productName: String,
	val quantity: Int,
	val price: String,
	val subtotal: String,
)

/** `OrderDetailSerializer`. */
data class OrderDetail(
	val id: Long,
	val user: Long?,
	val userUsername: String?,
	val status: String,
	val statusDisplay: String,
	val orderItems: List<OrderItemView>,
	val totalAmount: String,
	val shippingFee: String,
	val additionalShippingFee: String,
	val isFreeShipping: Boolean,
	val totalShippingFee: String,
	val usedPoints: Int,
	val finalAmount: String,
	val earnedPoints: Int,
	val shippingName: String,
	val shippingPhone: String,
	val shippingPostalCode: String,
	val shippingAddress: String,
	val shippingAddressDetail: String,
	val orderMemo: String,
	val paymentMethod: String,
	val canCancel: Boolean,
	val createdAt: String,
	val updatedAt: String,
)

/** DRF `PageNumberPagination` envelope. */
data class PageResponse<T>(
	val count: Long,
	val next: String?,
	val previous: String?,
	val results: List<T>,
)

/** Django `Order.STATUS_CHOICES`, for `status_display` and for validating the `status` filter. */
val ORDER_STATUS_DISPLAY: Map<String, String> = linkedMapOf(
	"pending" to "결제대기",
	"confirmed" to "주문확정",
	"paid" to "결제완료",
	"preparing" to "배송준비중",
	"shipped" to "배송중",
	"delivered" to "배송완료",
	"canceled" to "주문취소",
	"refunded" to "환불완료",
	"payment_failed" to "결제실패",
	"failed" to "주문실패",
)

/** Django `Order.can_cancel`. */
fun canCancel(status: String): Boolean = status in setOf("pending", "confirmed", "paid")

/** Python `str(Decimal)` for the whole-number amounts of this schema (`numeric(10,0)`). */
fun BigDecimal.drf(): String = toPlainString()

private val SEOUL = ZoneId.of("Asia/Seoul")
private val WITHOUT_FRACTION = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
private val WITH_MICROS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx")

/** Python `datetime.isoformat()` in Seoul time: six fraction digits, or none when the microseconds are zero. */
fun OffsetDateTime.drf(): String {
	val local = atZoneSameInstant(SEOUL)
	return local.format(if (local.nano / 1000 == 0) WITHOUT_FRACTION else WITH_MICROS)
}
