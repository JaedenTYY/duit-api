package com.duit.merchant

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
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
        @RequestParam q: String
    ): ApiResponse<List<MerchantResponse>> =
        merchantService.search(q).toApiResponse()

    @GetMapping("/categorise")
    suspend fun categorise(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam @Size(min = 1, max = 255, message = "Merchant name must be at most 255 characters") name: String
    ): ApiResponse<CategorisationResult> {
        require(name.isNotBlank()) { "Merchant name must not be blank" }
        return resolutionService.resolveByMerchantName(userId, name).toApiResponse()
    }

    @PutMapping("/{merchantId}/category-preference")
    suspend fun saveCategoryPreference(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable merchantId: UUID,
        @Valid @RequestBody request: UpsertMerchantCategoryPreferenceRequest
    ): ApiResponse<MerchantCategoryPreferenceResponse> =
        preferenceService.upsert(
            userId = userId,
            merchantId = merchantId,
            categoryId = request.categoryId,
            source = UserMerchantCategoryPreferenceSource.EXPLICIT_API
        ).toResponse().toApiResponse()

    @DeleteMapping("/{merchantId}/category-preference")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteCategoryPreference(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable merchantId: UUID
    ) {
        preferenceService.delete(userId, merchantId)
    }
}
