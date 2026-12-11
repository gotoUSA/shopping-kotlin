package io.github.gotousa.shop.cart

import io.github.gotousa.shop.catalog.Product
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.OffsetDateTime

/** Django's `shopping_carts`. A user has at most one active cart (partial unique index). */
@Entity
@Table(name = "shopping_carts")
class Cart(
	@Column(name = "user_id")
	var userId: Long?,

	@Column(name = "is_active", nullable = false)
	var isActive: Boolean,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	var id: Long? = null
}

/**
 * Django's `shopping_cart_items`.
 *
 * Django's model declares `ordering = ["-added_at"]`, so `cart.items.all()` returns the newest item
 * first. That order is not used for locking; see [CartItemRepository.findLockOrder].
 */
@Entity
@Table(name = "shopping_cart_items")
class CartItem(
	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "cart_id", nullable = false)
	var cart: Cart,

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "product_id", nullable = false)
	var product: Product,

	@Column(nullable = false)
	var quantity: Int,

	@Column(name = "added_at", nullable = false)
	var addedAt: OffsetDateTime,

	/** Product price when the item was added; null for items added before the column existed. */
	@Column(name = "price_at_add", precision = 10, scale = 0)
	var priceAtAdd: BigDecimal? = null,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	var id: Long? = null
}
