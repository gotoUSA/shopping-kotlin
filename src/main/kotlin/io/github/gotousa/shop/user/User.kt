package io.github.gotousa.shop.user

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Read-only view of Django's `shopping_users` with the columns the order flow and the API use.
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

	@Column(nullable = false, length = 150)
	var username: String,

	/** Django refuses a valid token of an inactive user (simplejwt `CHECK_USER_IS_ACTIVE`). */
	@Column(name = "is_active", nullable = false)
	var isActive: Boolean,

	@Column(name = "is_staff", nullable = false)
	var isStaff: Boolean,

	@Column(name = "is_superuser", nullable = false)
	var isSuperuser: Boolean,

	@Column(name = "is_email_verified", nullable = false)
	var isEmailVerified: Boolean,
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
