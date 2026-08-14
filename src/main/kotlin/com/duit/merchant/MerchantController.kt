package com.duit.merchant

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.util.UUID

@RestController
@RequestMapping("/merchants")
@Validated
class MerchantController(
    private val merchantService: MerchantService,
    private val resolutionService: MerchantCategoryResolutionService,
    private val preferenceService: UserMerchantCategoryPreferenceService
) {

    @GetMapping("/search")
    suspend fun search(
        @AuthenticationPrincipal userId: UUID,
        @Parameter(
            description = "Merchant search query. It must contain a canonical merchant identity after normalisation.",
            required = true,
            schema = Schema(minLength = 1, maxLength = 255)
        )
        @RequestParam
        @NotBlank
        @Size(max = MerchantCanonicalizer.MAX_MERCHANT_NAME_LENGTH)
        q: String,
        exchange: ServerWebExchange
    ): ApiResponse<List<MerchantResponse>> =
        merchantService.search(q).toApiResponse(exchange)

    @GetMapping("/categorise")
    suspend fun categorise(
        @AuthenticationPrincipal userId: UUID,
        @Parameter(
            description = "Merchant display name to categorise. It must contain a canonical merchant identity after normalisation.",
            required = true,
            schema = Schema(minLength = 1, maxLength = 255)
        )
        @RequestParam
        @NotBlank
        @Size(max = MerchantCanonicalizer.MAX_MERCHANT_NAME_LENGTH)
        name: String,
        exchange: ServerWebExchange
    ): ApiResponse<CategorisationResult> =
        resolutionService.resolveByMerchantName(
            userId,
            name,
            SemanticCallMode.INTERACTIVE
        ).toApiResponse(exchange)

    @PutMapping("/{merchantId}/category-preference")
    suspend fun saveCategoryPreference(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable merchantId: UUID,
        @Valid @RequestBody request: UpsertMerchantCategoryPreferenceRequest,
        exchange: ServerWebExchange
    ): ApiResponse<MerchantCategoryPreferenceResponse> =
        preferenceService.upsert(
            userId = userId,
            merchantId = merchantId,
            categoryId = request.categoryId,
            source = UserMerchantCategoryPreferenceSource.EXPLICIT_API
        ).toResponse().toApiResponse(exchange)

    @DeleteMapping("/{merchantId}/category-preference")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteCategoryPreference(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable merchantId: UUID
    ) {
        preferenceService.delete(userId, merchantId)
    }
}
