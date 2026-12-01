package io.github.gotousa.shop.order

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

class ShippingFeeTest {

	@Test
	fun `below threshold pays default fee`() {
		assertEquals(ShippingFee(BigDecimal("3000"), BigDecimal.ZERO, false), ShippingFee.calculate(BigDecimal("29999"), "06236"))
	}

	@Test
	fun `threshold itself is free`() {
		assertEquals(ShippingFee(BigDecimal.ZERO, BigDecimal.ZERO, true), ShippingFee.calculate(BigDecimal("30000"), "06236"))
	}

	@Test
	fun `remote area adds fee even when shipping is free`() {
		assertEquals(ShippingFee(BigDecimal.ZERO, BigDecimal("3000"), true), ShippingFee.calculate(BigDecimal("50000"), "63100"))
		assertEquals(ShippingFee(BigDecimal("3000"), BigDecimal("3000"), false), ShippingFee.calculate(BigDecimal("1000"), "59000"))
	}

	@Test
	fun `empty postal code is not remote`() {
		assertEquals(false, ShippingFee.isRemoteArea(""))
	}
}
