package io.github.gotousa.shop.cart

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal

interface CartRepository : JpaRepository<Cart, Long> {

	/** `SELECT ... FOR UPDATE` on the cart row: one order at a time per cart (Django: `select_for_update().get`). */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Cart c where c.id = :cartId")
	fun findByIdForUpdate(cartId: Long): Cart?

	/** The user's other active carts, locked (at most one exists: partial unique index `unique_active_cart_per_user`). */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Cart c where c.userId = :userId and c.isActive = true and c.id <> :excludeCartId order by c.id")
	fun findOtherActiveCartsForUpdate(userId: Long, excludeCartId: Long): List<Cart>

	/** Django: `Cart.objects.filter(user=user, is_active=True).first()`, which orders by primary key. */
	fun findFirstByUserIdAndIsActiveTrueOrderByIdAsc(userId: Long): Cart?
}

interface CartItemRepository : JpaRepository<CartItem, Long> {

	/**
	 * Items of one cart in the order their products must be locked: ascending product id.
	 *
	 * Every order transaction locks products in this single global order, so two carts holding the
	 * same products in opposite insertion order cannot wait on each other (Django:
	 * `cart.items.select_related("product").order_by("product_id")` in order_service.py).
	 */
	@Query(
		"""
		select ci from CartItem ci
		join fetch ci.product
		where ci.cart.id = :cartId
		order by ci.product.id asc
		""",
	)
	fun findLockOrder(cartId: Long): List<CartItem>

	fun existsByCart_Id(cartId: Long): Boolean

	/** Items with their products in Django's default `cart.items` order (`Meta.ordering = ["-added_at"]`). */
	@Query(
		"""
		select ci from CartItem ci
		join fetch ci.product
		where ci.cart.id = :cartId
		order by ci.addedAt desc
		""",
	)
	fun findNewestFirst(cartId: Long): List<CartItem>

	/** Django `Cart.get_total_amount`: SUM(price * quantity) computed by the database, 0 when empty. */
	@Query(
		"""
		select coalesce(sum(ci.product.price * ci.quantity), 0)
		from CartItem ci
		where ci.cart.id = :cartId
		""",
	)
	fun totalAmount(cartId: Long): BigDecimal

	@Modifying
	@Query("delete from CartItem ci where ci.cart.id = :cartId")
	fun deleteAllInCart(cartId: Long): Int

	/**
	 * Moves items from one cart to another, skipping products the target cart already has
	 * (the quantity the user chose later wins). Skipped items stay in the source cart.
	 */
	@Modifying
	@Query(
		"""
		update CartItem ci set ci.cart = :targetCart
		where ci.cart.id = :sourceCartId
		  and ci.product.id not in (select t.product.id from CartItem t where t.cart = :targetCart)
		""",
	)
	fun moveItemsNotIn(sourceCartId: Long, targetCart: Cart): Int
}
