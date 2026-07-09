package com.duit.merchant

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/merchants")
class MerchantController(
    private val merchantService: MerchantService,
    private val categorisationService: MerchantCategorisationService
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
        @RequestParam name: String
    ): ApiResponse<CategorisationResult> =
        categorisationService.categorise(name).toApiResponse()
}
