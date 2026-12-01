package io.github.gotousa.shop.order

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

/**
 * Django's `shopping_orders`.
 *
 * Django keeps model defaults in Python, so the table has no column defaults. Every NOT NULL
 * column therefore gets its Django default here (`payment_method = ""`, `earned_points = 0`, ...).
 */
@Entity
@Table(name = "shopping_orders")
class Order(
	@Column(name = "user_id")
	var userId: Long?,

	@Column(nullable = false, length = 20)
	var status: String,

	@Column(name = "total_amount", nullable = false, precision = 10, scale = 0)
	var totalAmount: BigDecimal,

	@Column(name = "shipping_fee", nullable = false, precision = 10, scale = 0)
	var shippingFee: BigDecimal,

	@Column(name = "additional_shipping_fee", nullable = false, precision = 10, scale = 0)
	var additionalShippingFee: BigDecimal,

	@Column(name = "is_free_shipping", nullable = false)
	var isFreeShipping: Boolean,

	@Column(name = "used_points", nullable = false)
	var usedPoints: Int,

	@Column(name = "final_amount", nullable = false, precision = 10, scale = 0)
	var finalAmount: BigDecimal,

	@Column(name = "shipping_name", nullable = false, length = 100)
	var shippingName: String,

	@Column(name = "shipping_phone", nullable = false, length = 20)
	var shippingPhone: String,

	@Column(name = "shipping_postal_code", nullable = false, length = 10)
	var shippingPostalCode: String,

	@Column(name = "shipping_address", nullable = false, length = 200)
	var shippingAddress: String,

	@Column(name = "shipping_address_detail", nullable = false, length = 255)
	var shippingAddressDetail: String,

	@Column(name = "order_memo", nullable = false)
	var orderMemo: String,

	/** Snapshot of the user's earn rate at order time (smallint in the Django schema). */
	@Column(name = "earn_rate_at_order", nullable = false)
	var earnRateAtOrder: Short,

	@Column(name = "membership_at_order", nullable = false, length = 10)
	var membershipAtOrder: String,

	@Column(name = "created_at", nullable = false)
	var createdAt: OffsetDateTime,

	@Column(name = "updated_at", nullable = false)
	var updatedAt: OffsetDateTime,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	var id: Long? = null

	@Column(name = "order_number", length = 20, unique = true)
	var orderNumber: String? = null

	@Column(name = "payment_method", nullable = false, length = 20)
	var paymentMethod: String = ""

	@Column(name = "earned_points", nullable = false)
	var earnedPoints: Int = 0

	@Column(name = "failure_reason", nullable = false)
	var failureReason: String = ""

	/** Set only by the asynchronous Django path; the synchronous path leaves it null. */
	@Column(name = "cart_id")
	var cartId: Long? = null
}

/** Django's `shopping_order_items`. Name and price are copied so later product edits do not change the order. */
@Entity
@Table(name = "shopping_order_items")
class OrderItem(
	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "order_id", nullable = false)
	var order: Order,

	@ManyToOne(fetch = FetchType.LAZY)
	@JoinColumn(name = "product_id")
	var product: Product?,

	@Column(name = "product_name", nullable = false, length = 255)
	var productName: String,

	@Column(nullable = false)
	var quantity: Int,

	@Column(nullable = false, precision = 10, scale = 0)
	var price: BigDecimal,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	var id: Long? = null
}
