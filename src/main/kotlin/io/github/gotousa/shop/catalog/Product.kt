package io.github.gotousa.shop.catalog

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal

/**
 * Maps only the columns the order flow needs from Django's `shopping_product`.
 * Columns left unmapped keep whatever the Django application wrote.
 */
@Entity
@Table(name = "shopping_product")
class Product(
	@Column(nullable = false, length = 200)
	var name: String,

	@Column(nullable = false, precision = 10, scale = 0)
	var price: BigDecimal,

	@Column(nullable = false)
	var stock: Int,

	@Column(name = "is_active", nullable = false)
	var isActive: Boolean,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	var id: Long? = null
}
