package io.github.gotousa.shop.order

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.OffsetDateTime

interface OrderRepository : JpaRepository<Order, Long> {

	/**
	 * `SELECT ... FOR UPDATE` on the order row. Only call it when the order is not yet in the
	 * persistence context (a fresh transaction): a locking query does not reload an entity that is
	 * already managed.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select o from Order o where o.id = :orderId")
	fun findByIdForUpdate(orderId: Long): Order?

	/**
	 * Orders whose processing never happened: still pending, created before [createdBefore], and
	 * without any order item (stock has not been touched yet). Django: `republish_stalled_orders`.
	 */
	@Query(
		"""
		select o from Order o
		where o.status = 'pending'
		  and o.createdAt < :createdBefore
		  and not exists (select 1 from OrderItem i where i.order = o)
		order by o.id
		""",
	)
	fun findStalled(createdBefore: OffsetDateTime): List<Order>

	/**
	 * The user's most recent order still in progress. Django returns it instead of creating a new
	 * order when the cart turns out to be empty (`OrderViewSet.create`). `processing` is not one of
	 * Django's status choices; the filter is copied as written.
	 */
	fun findFirstByUserIdAndStatusInOrderByCreatedAtDesc(userId: Long, statuses: Collection<String>): Order?

	/** Order list: [userId] null means every user's orders (staff), [status] null means any status. */
	@Query(
		"""
		select o from Order o
		where (:userId is null or o.userId = :userId)
		  and (:status is null or o.status = :status)
		""",
	)
	fun search(userId: Long?, status: String?, pageable: Pageable): Page<Order>
}

interface OrderItemRepository : JpaRepository<OrderItem, Long> {
	fun findAllByOrder_Id(orderId: Long): List<OrderItem>

	fun existsByOrder_Id(orderId: Long): Boolean

	/** Item count per order in one query (Django: `annotate(item_count=Count("order_items"))`). */
	@Query("select i.order.id, count(i) from OrderItem i where i.order.id in :orderIds group by i.order.id")
	fun countByOrderIds(orderIds: Collection<Long>): List<Array<Any>>
}
