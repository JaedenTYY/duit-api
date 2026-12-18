package com.duit.user

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.financial.SupportedCurrency
import com.duit.privacy.DeletionGuard
import jakarta.validation.constraints.NotBlank
import kotlinx.coroutines.reactor.mono
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import jakarta.validation.Valid
import reactor.core.publisher.Mono
import java.util.UUID

data class UpdatePreferencesRequest(
    @field:NotBlank
    val preferredCurrency: String
)

data class PreferencesResponse(
    val preferredCurrency: String
)

@Service
class UserPreferencesService(
    private val users: UserRepository,
    private val deletionGuard: DeletionGuard
) {
    // The preferred currency only picks the default for new expenses; reporting stays in MYR.
    suspend fun update(userId: UUID, request: UpdatePreferencesRequest): PreferencesResponse {
        val currency = SupportedCurrency.parse(request.preferredCurrency, "preferredCurrency").name
        deletionGuard.ensureActiveSuspend(userId)
        users.updatePreferredCurrency(userId, currency)
        return PreferencesResponse(currency)
    }
}

@RestController
@RequestMapping("/preferences")
class UserPreferencesController(
    private val service: UserPreferencesService
) {
    @PutMapping
    fun updatePreferences(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: UpdatePreferencesRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<PreferencesResponse>> =
        mono { service.update(userId, request).toApiResponse(exchange) }
}
