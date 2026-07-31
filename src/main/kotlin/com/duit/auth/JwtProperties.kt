package com.duit.auth

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

@Validated
@ConfigurationProperties(prefix = "jwt")
data class JwtProperties(
    @field:NotBlank
    val secret: String,
    @field:Positive
    val expirySeconds: Long,
    @field:NotBlank
    val issuer: String,
    @field:NotBlank
    val audience: String,
    @field:NotBlank
    val accessTokenType: String = "access",
    @field:Min(0)
    @field:Max(300)
    val allowedClockSkewSeconds: Long = 30
) {
    init {
        require(expirySeconds > 0) {
            "jwt.expiry-seconds must be positive"
        }
        require(allowedClockSkewSeconds in 0..MAXIMUM_CLOCK_SKEW_SECONDS) {
            "jwt.allowed-clock-skew-seconds must be between 0 and $MAXIMUM_CLOCK_SKEW_SECONDS"
        }
        require(secret.toByteArray(Charsets.UTF_8).size >= MINIMUM_HMAC_SECRET_BYTES) {
            "jwt.secret must contain at least $MINIMUM_HMAC_SECRET_BYTES UTF-8 bytes for HMAC-SHA-256"
        }
        require(issuer.isNotBlank()) { "jwt.issuer must not be blank" }
        require(audience.isNotBlank()) { "jwt.audience must not be blank" }
        require(accessTokenType.isNotBlank()) { "jwt.access-token-type must not be blank" }
    }

    companion object {
        const val MINIMUM_HMAC_SECRET_BYTES = 32
        const val MAXIMUM_CLOCK_SKEW_SECONDS = 300L
    }
}
