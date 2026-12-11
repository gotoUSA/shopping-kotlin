package io.github.gotousa.shop.order.api

import io.github.gotousa.shop.cart.CartRepository
import io.github.gotousa.shop.order.CartAlreadyOrderedException
import io.github.gotousa.shop.order.EmptyCartException
import io.github.gotousa.shop.order.OrderException
import io.github.gotousa.shop.order.OrderRepository
import io.github.gotousa.shop.order.OrderService
import io.github.gotousa.shop.security.ShopPrincipal
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import tools.jackson.databind.JsonNode

/**
 * Port of Django `OrderViewSet` (shopping/views/order_views.py): create, list and retrieve, under
 * the same URLs, with the same status codes and bodies. `cancel` is not ported (it refunds through
 * the payment provider), nor are the rate limits (`OrderCreateRateThrottle`).
 */
@RestController
@RequestMapping("/api/orders")
class OrderController(
	private val validator: OrderCreateValidator,
	private val carts: CartRepository,
	private val orders: OrderRepository,
	private val orderService: OrderService,
	private val queries: OrderQueryService,
) {
	private val log = LoggerFactory.getLogger(javaClass)

	/**
	 * Accepts an order from the caller's active cart; stock is handled in the background (202).
	 *
	 * Same order of checks as Django: email verification (403), field checks, the cart, then the
	 * order transaction. An empty cart usually means the order was already placed (a resent request),
	 * so the most recent order in progress is returned with 200 instead of an error. A request that
	 * arrives at the same moment as the first one gets the same answer (Django: 400).
	 */
	@PostMapping("/")
	fun create(@AuthenticationPrincipal principal: ShopPrincipal, @RequestBody(required = false) body: JsonNode?): ResponseEntity<Any> {
		if (!principal.isEmailVerified) {
			log.warn("order attempt by unverified user: user_id={}", principal.userId)
			return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
				linkedMapOf(
					"error" to "이메일 인증이 필요합니다.",
					"message" to "주문을 생성하려면 먼저 이메일 인증을 완료해주세요.",
					"detail" to "이메일 인증 후 모든 기능을 사용하실 수 있습니다.",
					"verification_required" to true,
					"verification_url" to "/api/email-verification/send/",
				),
			)
		}
		try {
			val shipping = validator.shippingInfo(body)
			val cart = carts.findFirstByUserIdAndIsActiveTrueOrderByIdAsc(principal.userId)
				?: throw ApiValidationException(mapOf("non_field_errors" to listOf(EMPTY_CART_MESSAGE)))
			validator.checkCartItems(cart.id!!)

			val order = try {
				orderService.createOrderHybrid(principal.userId, cart.id!!, shipping)
			} catch (e: CartAlreadyOrderedException) {
				// Two requests for one cart at the same moment: both passed the checks above, and this one
				// waited on the cart lock until the other had placed the order. Answer with that order, the
				// same as a resent request. Django answers 400 here (README, "Django와 다르게 동작한 점").
				existingOrder(principal.userId)?.let { return ResponseEntity.ok(it) }
				throw ApiValidationException(listOf(e.message!!))
			} catch (e: OrderException) {
				// Django's serializer turns every service error into a ValidationError with a bare list detail.
				throw ApiValidationException(listOf(e.message!!))
			}
			log.info("order accepted via API: order_id={}, user_id={}", order.id, principal.userId)
			return ResponseEntity.status(HttpStatus.ACCEPTED).body(
				OrderAcceptedResponse(
					orderId = order.id!!,
					orderNumber = order.orderNumber!!,
					status = "pending",
					message = "주문 처리 중입니다. 잠시 후 주문 내역에서 확인해주세요.",
					statusUrl = "/api/orders/${order.id}/",
				),
			)
		} catch (e: ApiValidationException) {
			// A resent request finds the cart already deactivated, which the checks report as an empty cart.
			if (EMPTY_CART_MESSAGE in e.detail.toString()) {
				existingOrder(principal.userId)?.let { return ResponseEntity.ok(it) }
			}
			log.warn("order rejected: user_id={}, detail={}", principal.userId, e.detail)
			return ResponseEntity.badRequest().body(e.detail)
		} catch (e: Exception) {
			log.error("order creation failed: user_id={}", principal.userId, e)
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(mapOf("error" to "주문 생성 중 오류가 발생했습니다."))
		}
	}

	@GetMapping("/{id}/")
	fun retrieve(@AuthenticationPrincipal principal: ShopPrincipal, @PathVariable id: String): OrderDetail {
		// A non-numeric id is a 404 in DRF (get_object_or_404 swallows the ValueError), not a 400.
		val orderId = id.toLongOrNull() ?: throw NotFoundException("No Order matches the given query.")
		return queries.detail(principal, orderId)
	}

	/** `?status=` filter, `?ordering=created_at|-created_at`, `?page=`, `?page_size=` (at most 100), like DRF. */
	@GetMapping("/")
	fun list(
		@AuthenticationPrincipal principal: ShopPrincipal,
		@RequestParam(required = false) status: String?,
		@RequestParam(required = false) ordering: String?,
		@RequestParam(required = false) page: String?,
		@RequestParam(name = "page_size", required = false) pageSize: String?,
	): ResponseEntity<Any> {
		val statusFilter = status?.takeIf { it.isNotEmpty() }
		if (statusFilter != null && statusFilter !in ORDER_STATUS_DISPLAY) {
			return ResponseEntity.badRequest()
				.body(mapOf("status" to listOf("올바르게 선택해 주세요. $statusFilter 이/가 선택가능항목에 없습니다.")))
		}
		// OrderingFilter drops unknown fields and falls back to the default (-created_at).
		val newestFirst = ordering?.split(",")?.map { it.trim() }
			?.firstOrNull { it == "created_at" || it == "-created_at" }
			?.let { it.startsWith("-") } ?: true
		// An invalid or non-positive page_size falls back to the default; a larger one is capped.
		val size = pageSize?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_PAGE_SIZE) ?: PAGE_SIZE

		val pageNumber = when (page) {
			null -> 1
			"last" -> numPages(queries.count(principal, statusFilter), size)
			else -> page.toIntOrNull()?.takeIf { it >= 1 } ?: throw NotFoundException(INVALID_PAGE)
		}
		val result = queries.list(principal, OrderListQuery(statusFilter, newestFirst, pageNumber, size))
		if (pageNumber > numPages(result.count, size)) throw NotFoundException(INVALID_PAGE)

		return ResponseEntity.ok(
			PageResponse(
				count = result.count,
				next = if (result.hasNext) pageUrl(pageNumber + 1) else null,
				previous = if (result.hasPrevious) pageUrl(pageNumber - 1) else null,
				results = result.results,
			),
		)
	}

	private fun existingOrder(userId: Long): ExistingOrderResponse? {
		val order = orders.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(userId, IN_PROGRESS) ?: return null
		log.info("idempotent order response: order_id={}, user_id={}", order.id, userId)
		return ExistingOrderResponse(
			orderId = order.id!!,
			orderNumber = order.orderNumber,
			status = order.status,
			message = EXISTING_ORDER_MESSAGES[order.status] ?: "이미 접수된 주문이 있습니다.",
			statusUrl = "/api/orders/${order.id}/",
		)
	}

	/** Absolute URL of another page with the other query parameters kept; page 1 drops `page`, as DRF does. */
	private fun pageUrl(page: Int): String {
		val builder = ServletUriComponentsBuilder.fromCurrentRequest()
		return if (page == 1) builder.replaceQueryParam("page").toUriString() else builder.replaceQueryParam("page", page).toUriString()
	}

	private fun numPages(count: Long, size: Int): Int = maxOf(1, ((count + size - 1) / size).toInt())

	private companion object {
		const val PAGE_SIZE = 10
		const val MAX_PAGE_SIZE = 100
		const val INVALID_PAGE = "페이지가 유효하지 않습니다."
		val IN_PROGRESS = listOf("pending", "confirmed", "processing")

		/** A pending order has no stock reserved yet, so it must not be called complete. */
		val EXISTING_ORDER_MESSAGES = mapOf(
			"pending" to "주문이 처리 중입니다. 잠시 후 주문 내역에서 확인해주세요.",
			"confirmed" to "이미 접수된 주문이 있습니다. 주문 내역에서 결제를 진행해주세요.",
		)
	}
}

@RestControllerAdvice
class OrderApiErrors {

	@ExceptionHandler(NotFoundException::class)
	fun notFound(e: NotFoundException): ResponseEntity<Map<String, String>> =
		ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("detail" to e.detail))

	/** DRF answers a body that is not JSON with a ParseError (400), before any order logic runs. */
	@ExceptionHandler(HttpMessageNotReadableException::class)
	fun unreadable(e: HttpMessageNotReadableException): ResponseEntity<Map<String, String>> =
		ResponseEntity.badRequest().body(mapOf("detail" to "JSON parse error - ${e.mostSpecificCause.message}"))
}
