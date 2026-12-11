package io.github.gotousa.shop.order.api

import io.github.gotousa.shop.cart.CartItemRepository
import io.github.gotousa.shop.order.ShippingInfo
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode

/** A DRF `ValidationError` detail: a field map (`{"field": ["message"]}`) or a bare list (`["message"]`). */
class ApiValidationException(val detail: Any) : RuntimeException(detail.toString())

const val EMPTY_CART_MESSAGE = "장바구니가 비어있습니다."

/**
 * Port of `OrderCreateSerializer` field checks and `validate()` (shopping/serializers/order_serializers.py).
 *
 * Field checks follow the DRF fields generated from the Django model, with DRF's Korean messages:
 * required, not null, string, whitespace trimmed, not blank (unless `blank=True`), `max_length`
 * counted in characters, no NUL character. `use_points` is accepted only as 0: point usage is not
 * ported, and silently ignoring a requested discount would charge the full amount.
 */
@Component
class OrderCreateValidator(private val cartItems: CartItemRepository) {

	fun shippingInfo(body: JsonNode?): ShippingInfo {
		if (body != null && !body.isNull && !body.isObject) {
			throw ApiValidationException(
				mapOf("non_field_errors" to listOf("유효하지 않은 데이터. 딕셔너리(dictionary)대신 ${pythonTypeName(body)}를 받았습니다.")),
			)
		}
		val errors = linkedMapOf<String, List<String>>()
		val values = mutableMapOf<String, String>()
		for (field in CHAR_FIELDS) {
			val result = charField(body?.get(field.name), field)
			result.error?.let { errors[field.name] = listOf(it) }
			result.value?.let { values[field.name] = it }
		}
		usePointsError(body?.get("use_points"))?.let { errors["use_points"] = listOf(it) }
		if (errors.isNotEmpty()) throw ApiValidationException(errors)

		return ShippingInfo(
			name = values.getValue("shipping_name"),
			phone = values.getValue("shipping_phone"),
			postalCode = values.getValue("shipping_postal_code"),
			address = values.getValue("shipping_address"),
			addressDetail = values["shipping_address_detail"] ?: "",
			memo = values["order_memo"] ?: "",
		)
	}

	/**
	 * `_validate_cart_items` and the price check: inactive, sold out, and more than the stock are
	 * reported per item; a changed price is reported once for the cart. Read without locks; the
	 * order transaction checks stock again under the row lock.
	 */
	fun checkCartItems(cartId: Long) {
		val items = cartItems.findNewestFirst(cartId)
		if (items.isEmpty()) throw ApiValidationException(mapOf("non_field_errors" to listOf(EMPTY_CART_MESSAGE)))

		val errors = mutableListOf<String>()
		for (item in items) {
			val product = item.product
			when {
				!product.isActive -> errors += "'${product.name}'은(는) 현재 판매하지 않는 상품입니다."
				product.stock == 0 -> errors += "'${product.name}'은(는) 품절되었습니다."
				item.quantity > product.stock ->
					errors += "'${product.name}'의 재고가 부족합니다. (주문: ${item.quantity}, 재고: ${product.stock})"
			}
		}
		val changed = items.filter { it.priceAtAdd != null && it.priceAtAdd!!.compareTo(it.product.price) != 0 }
		if (changed.isNotEmpty()) {
			val info = changed.joinToString(", ") { "${it.product.name}: ${it.priceAtAdd!!.drf()}원 → ${it.product.price.drf()}원" }
			errors += "일부 상품의 가격이 변경되었습니다. 장바구니에서 확인 후 다시 주문해주세요. ($info)"
		}
		if (errors.isNotEmpty()) throw ApiValidationException(mapOf("cart_items" to errors))
	}

	private data class CharFieldSpec(val name: String, val maxLength: Int?, val required: Boolean)

	private data class FieldResult(val value: String?, val error: String?)

	private fun charField(node: JsonNode?, spec: CharFieldSpec): FieldResult {
		if (node == null) return if (spec.required) FieldResult(null, "이 필드는 필수 항목입니다.") else FieldResult(null, null)
		if (node.isNull) return FieldResult(null, "이 필드는 null일 수 없습니다.")
		// DRF accepts numbers as strings but refuses booleans and containers.
		if (!(node.isString || node.isNumber)) return FieldResult(null, "유효한 문자열이 아닙니다.")
		val value = node.asString().trim()
		if (value.isEmpty() && spec.required) return FieldResult(null, "이 필드는 blank일 수 없습니다.")
		if (spec.maxLength != null && value.codePointCount(0, value.length) > spec.maxLength) {
			return FieldResult(null, "이 필드의 글자 수가 ${spec.maxLength} 이하인지 확인하세요.")
		}
		if ('\u0000' in value) return FieldResult(null, "null 문자는 사용할 수 없습니다. ")
		return FieldResult(value, null)
	}

	private fun usePointsError(node: JsonNode?): String? {
		if (node == null) return null
		if (node.isNull) return "이 필드는 null일 수 없습니다."
		val points = when {
			node.isIntegralNumber && node.canConvertToInt() -> node.intValue()
			node.isString -> node.asString().trim().toIntOrNull()
			else -> null
		} ?: return "유효한 정수를 입력하세요."
		if (points < 0) return "이 값이 0보다 크거나 같은지 확인하세요."
		if (points > 0) return "포인트 사용은 이 프로젝트에 옮기지 않았습니다. 0만 받습니다."
		return null
	}

	private fun pythonTypeName(node: JsonNode): String = when {
		node.isArray -> "list"
		node.isString -> "str"
		node.isBoolean -> "bool"
		node.isIntegralNumber -> "int"
		node.isNumber -> "float"
		else -> "object"
	}

	private companion object {
		/** Django `Order` model fields in `OrderCreateSerializer.Meta.fields` order. */
		val CHAR_FIELDS = listOf(
			CharFieldSpec("shipping_name", maxLength = 100, required = true),
			CharFieldSpec("shipping_phone", maxLength = 20, required = true),
			CharFieldSpec("shipping_postal_code", maxLength = 10, required = true),
			CharFieldSpec("shipping_address", maxLength = 200, required = true),
			CharFieldSpec("shipping_address_detail", maxLength = 255, required = false),
			CharFieldSpec("order_memo", maxLength = null, required = false),
		)
	}
}
