package io.github.gotousa.shop.catalog

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface ProductRepository : JpaRepository<Product, Long> {

	/**
	 * `UPDATE ... SET stock = stock - :quantity`, the counterpart of Django's
	 * `update(stock=F("stock") - quantity)`: the database computes the new value from the
	 * current row instead of writing back a number the application read earlier.
	 */
	@Modifying
	@Query("update Product p set p.stock = p.stock - :quantity where p.id = :productId")
	fun decreaseStock(productId: Long, quantity: Int): Int

	/** Gives back stock taken earlier in the same transaction (Django: `update(stock=F("stock") + quantity)`). */
	@Modifying
	@Query("update Product p set p.stock = p.stock + :quantity where p.id = :productId")
	fun increaseStock(productId: Long, quantity: Int): Int
}
