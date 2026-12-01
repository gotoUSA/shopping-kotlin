package io.github.gotousa.shop.user

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Read-only view of Django's `shopping_users` with the two columns the order flow uses.
 * Users are created by the Django application, never by this one.
 */
@Entity
@Table(name = "shopping_users")
class User(
	@Id
	var id: Long,

	@Column(name = "membership_level", nullable = false, length = 10)
	var membershipLevel: String,

	@Column(nullable = false)
	var points: Int,
) {
	/** Port of Django `User.get_earn_rate`: percent of the payment earned back as points. */
	fun earnRate(): Int = when (membershipLevel) {
		"bronze" -> 1
		"silver" -> 2
		"gold" -> 3
		"vip" -> 5
		else -> 1
	}
}

interface UserRepository : JpaRepository<User, Long>
