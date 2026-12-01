package io.github.gotousa.shop.order

import java.math.BigDecimal

/** Port of Django `ShippingService.calculate_fee` (services/shipping_service.py). */
data class ShippingFee(
	val shippingFee: BigDecimal,
	val additionalFee: BigDecimal,
	val isFreeShipping: Boolean,
) {
	companion object {
		val FREE_SHIPPING_THRESHOLD = BigDecimal("30000")
		val DEFAULT_SHIPPING_FEE = BigDecimal("3000")
		val REMOTE_AREA_FEE = BigDecimal("3000")

		/** Postal code prefixes treated as remote areas (Jeju, Ulleungdo and others). */
		val REMOTE_AREA_POSTAL_PREFIXES = listOf("63", "59", "52")

		/** @param totalAmount sum of item prices, shipping excluded */
		fun calculate(totalAmount: BigDecimal, postalCode: String): ShippingFee {
			val additional = if (isRemoteArea(postalCode)) REMOTE_AREA_FEE else BigDecimal.ZERO
			return if (totalAmount >= FREE_SHIPPING_THRESHOLD) {
				ShippingFee(BigDecimal.ZERO, additional, isFreeShipping = true)
			} else {
				ShippingFee(DEFAULT_SHIPPING_FEE, additional, isFreeShipping = false)
			}
		}

		fun isRemoteArea(postalCode: String): Boolean =
			postalCode.isNotEmpty() && REMOTE_AREA_POSTAL_PREFIXES.any { postalCode.startsWith(it) }
	}
}
