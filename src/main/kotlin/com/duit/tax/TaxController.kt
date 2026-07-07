package com.duit.tax

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/tax")
class TaxController(private val taxService: TaxService) {

    @GetMapping("/summary")
    suspend fun getTaxSummary(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam year: Int
    ): ApiResponse<TaxSummaryResponse> =
        taxService.getTaxSummary(userId, year).toApiResponse()
}
