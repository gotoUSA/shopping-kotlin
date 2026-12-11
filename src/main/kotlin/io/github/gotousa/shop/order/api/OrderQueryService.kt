package io.github.gotousa.shop.order.api

import io.github.gotousa.shop.order.Order
import io.github.gotousa.shop.order.OrderItemRepository
import io.github.gotousa.shop.order.OrderRepository
import io.github.gotousa.shop.security.ShopPrincipal
import io.github.gotousa.shop.user.UserRepository
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class NotFoundException(val detail: String) : RuntimeException(detail)

data class OrderListQuery(val status: String?, val newestFirst: Boolean, val page: Int, val pageSize: Int)

data class OrderListPage(val count: Long, val hasNext: Boolean, val hasPrevious: Boolean, val results: List<OrderListItem>)

/**
 * Read side of `OrderViewSet` (`list`, `retrieve`). Staff and superusers see every order, other users
 * only their own (`get_queryset`); someone else's order is a 404, the same as a missing one.
 */
@Service
@Transactional(readOnly = true)
class OrderQueryService(
	private val orders: OrderRepository,
	private val orderItems: OrderItemRepository,
	private val users: UserRepository,
) {

	fun detail(principal: ShopPrincipal, orderId: Long): OrderDetail {
		val order = orders.findById(orderId).orElse(null)
			?.takeIf { principal.isAdmin || it.userId == principal.userId }
			?: throw NotFoundException("No Order matches the given query.")
		val items = orderItems.findAllByOrder_Id(orderId).sortedBy { it.id }.map {
			OrderItemView(
				id = it.id!!,
				product = it.product?.id,
				productName = it.productName,
				quantity = it.quantity,
				price = it.price.drf(),
				subtotal = (it.price * it.quantity.toBigDecimal()).drf(),
			)
		}
		return OrderDetail(
			id = order.id!!,
			user = order.userId,
			userUsername = order.userId?.let { id -> users.findById(id).map { it.username }.orElse(null) },
			status = order.status,
			statusDisplay = ORDER_STATUS_DISPLAY[order.status] ?: order.status,
			orderItems = items,
			totalAmount = order.totalAmount.drf(),
			shippingFee = order.shippingFee.drf(),
			additionalShippingFee = order.additionalShippingFee.drf(),
			isFreeShipping = order.isFreeShipping,
			totalShippingFee = (order.shippingFee + order.additionalShippingFee).drf(),
			usedPoints = order.usedPoints,
			finalAmount = order.finalAmount.drf(),
			earnedPoints = order.earnedPoints,
			shippingName = order.shippingName,
			shippingPhone = order.shippingPhone,
			shippingPostalCode = order.shippingPostalCode,
			shippingAddress = order.shippingAddress,
			shippingAddressDetail = order.shippingAddressDetail,
			orderMemo = order.orderMemo,
			paymentMethod = order.paymentMethod,
			canCancel = canCancel(order.status),
			createdAt = order.createdAt.drf(),
			updatedAt = order.updatedAt.drf(),
		)
	}

	/**
	 * One query for the page, one for the item counts, one for the usernames: no query per order.
	 * Rows with the same `created_at` are ordered by id; Django sorts by `created_at` only.
	 */
	fun list(principal: ShopPrincipal, query: OrderListQuery): OrderListPage {
		val direction = if (query.newestFirst) Sort.Direction.DESC else Sort.Direction.ASC
		val pageable = PageRequest.of(query.page - 1, query.pageSize, Sort.by(direction, "createdAt", "id"))
		val page = orders.search(if (principal.isAdmin) null else principal.userId, query.status, pageable)

		val orderIds = page.content.map { it.id!! }
		val itemCounts = if (orderIds.isEmpty()) emptyMap() else
			orderItems.countByOrderIds(orderIds).associate { (it[0] as Number).toLong() to (it[1] as Number).toLong() }
		val userIds = page.content.mapNotNull { it.userId }.toSet()
		val usernames = users.findAllById(userIds).associate { it.id to it.username }

		return OrderListPage(
			count = page.totalElements,
			hasNext = page.hasNext(),
			hasPrevious = page.hasPrevious(),
			results = page.content.map { it.toListItem(usernames, itemCounts) },
		)
	}

	/** Total rows for [principal] and [status], to validate a page number before reading the page. */
	fun count(principal: ShopPrincipal, status: String?): Long =
		orders.search(if (principal.isAdmin) null else principal.userId, status, PageRequest.of(0, 1)).totalElements

	private fun Order.toListItem(usernames: Map<Long, String>, itemCounts: Map<Long, Long>) = OrderListItem(
		id = id!!,
		userUsername = userId?.let { usernames[it] },
		status = status,
		statusDisplay = ORDER_STATUS_DISPLAY[status] ?: status,
		totalAmount = totalAmount.drf(),
		shippingFee = shippingFee.drf(),
		totalShippingFee = (shippingFee + additionalShippingFee).drf(),
		usedPoints = usedPoints,
		finalAmount = finalAmount.drf(),
		itemCount = itemCounts[id] ?: 0,
		createdAt = createdAt.drf(),
	)
}
