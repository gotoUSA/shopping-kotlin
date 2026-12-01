package io.github.gotousa.shop.order

import jakarta.persistence.LockModeType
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
}

interface OrderItemRepository : JpaRepository<OrderItem, Long> {
	fun findAllByOrder_Id(orderId: Long): List<OrderItem>

	fun existsByOrder_Id(orderId: Long): Boolean
}
