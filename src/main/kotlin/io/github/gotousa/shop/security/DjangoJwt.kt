package io.github.gotousa.shop.security

import io.github.gotousa.shop.user.UserRepository
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.convert.converter.Converter
import org.springframework.http.MediaType
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.AuthenticationException
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import javax.crypto.spec.SecretKeySpec

/**
 * The key Django signs access tokens with: `SIMPLE_JWT["SIGNING_KEY"]`, which the Django project sets
 * to its `SECRET_KEY` (myproject/settings/base.py).
 */
@ConfigurationProperties("shop.jwt")
data class JwtProperties(val signingKey: String)

/** The caller, loaded from `shopping_users` after the token checks pass. */
data class ShopPrincipal(val userId: Long, val isAdmin: Boolean, val isEmailVerified: Boolean)

class ShopAuthentication(private val principal: ShopPrincipal, private val jwt: Jwt) : AbstractAuthenticationToken(emptyList()) {
	init {
		isAuthenticated = true
	}

	override fun getPrincipal(): ShopPrincipal = principal

	override fun getCredentials(): Jwt = jwt
}

/**
 * Accepts the access tokens the Django application issues, so one login serves both applications.
 *
 * What simplejwt 5.5.1 checks for an access token, and where each check lives here:
 * - HS256 signature with the signing key: [jwtDecoder]
 * - `exp` present and not passed, no leeway (`LEEWAY = 0`): timestamp validator with zero skew and a required `exp`
 * - `jti` present, `token_type == "access"` (a refresh token is refused): claim validators
 * - user from `user_id` exists and is active: [DjangoUserConverter]
 *
 * Access tokens are not checked against the blacklist in simplejwt (only refresh tokens are), so
 * nothing here reads the Django blacklist tables either.
 */
@Configuration
@EnableConfigurationProperties(JwtProperties::class)
class SecurityConfiguration {

	@Bean
	fun jwtDecoder(properties: JwtProperties): JwtDecoder {
		val key = SecretKeySpec(properties.signingKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
		val decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build()
		decoder.setJwtValidator(
			DelegatingOAuth2TokenValidator(
				JwtTimestampValidator(Duration.ZERO),
				claimCheck("exp") { it != null },
				claimCheck("jti") { it != null },
				claimCheck("token_type") { it == "access" },
			),
		)
		return decoder
	}

	/** Fails with `invalid_token` when [accept] rejects the claim value (null when the claim is absent). */
	private fun claimCheck(claim: String, accept: (Any?) -> Boolean) = OAuth2TokenValidator<Jwt> { jwt ->
		if (accept(jwt.claims[claim])) {
			OAuth2TokenValidatorResult.success()
		} else {
			OAuth2TokenValidatorResult.failure(OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "The $claim claim is not valid", null))
		}
	}

	@Bean
	fun securityFilterChain(
		http: HttpSecurity,
		converter: DjangoUserConverter,
		entryPoint: DrfStyleEntryPoint,
	): SecurityFilterChain {
		http
			// Token in the Authorization header only: no cookies, so no CSRF exposure and no session.
			.csrf { it.disable() }
			.sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
			.authorizeHttpRequests {
				it.requestMatchers("/error").permitAll()
				it.requestMatchers("/api/orders/**").authenticated()
				it.anyRequest().denyAll()
			}
			.exceptionHandling { it.authenticationEntryPoint(entryPoint) }
			.oauth2ResourceServer {
				it.authenticationEntryPoint(entryPoint)
				it.jwt { jwt -> jwt.jwtAuthenticationConverter(converter) }
			}
		return http.build()
	}
}

/**
 * Django `JWTAuthentication.get_user`: the `user_id` claim (a string since simplejwt 5.5) must name
 * an existing, active user.
 */
@Component
class DjangoUserConverter(private val users: UserRepository) : Converter<Jwt, AbstractAuthenticationToken> {

	override fun convert(jwt: Jwt): AbstractAuthenticationToken {
		val userId = jwt.claims["user_id"]?.toString()?.toLongOrNull()
			?: throw InvalidBearerTokenException("Token contained no recognizable user identification")
		val user = users.findById(userId).orElseThrow { InvalidBearerTokenException("User not found") }
		if (!user.isActive) throw InvalidBearerTokenException("User is inactive")
		val principal = ShopPrincipal(
			userId = user.id,
			isAdmin = user.isStaff || user.isSuperuser,
			isEmailVerified = user.isEmailVerified,
		)
		return ShopAuthentication(principal, jwt)
	}
}

/**
 * 401 with a DRF-shaped body (`{"detail": ...}`) and the `WWW-Authenticate: Bearer` header.
 * Without a token the text is DRF's Korean message; for a rejected token it is the reason the
 * check failed (simplejwt's own messages differ).
 */
@Component
class DrfStyleEntryPoint(private val json: JsonMapper) : AuthenticationEntryPoint {
	private val bearer = BearerTokenAuthenticationEntryPoint()

	override fun commence(request: HttpServletRequest, response: HttpServletResponse, authException: AuthenticationException) {
		bearer.commence(request, response, authException)
		val detail = if (request.getHeader("Authorization") == null) "자격 인증 데이터가 제공되지 않았습니다." else authException.message
		response.contentType = MediaType.APPLICATION_JSON_VALUE
		response.characterEncoding = "UTF-8"
		response.writer.write(json.writeValueAsString(mapOf("detail" to detail)))
	}
}
