package com.duit.transaction

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

@RestController
@RequestMapping("/transactions")
class TransactionController(private val transactionService: TransactionService) {

    @GetMapping
    suspend fun listTransactions(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: Instant?,
        @RequestParam(required = false) cursorId: UUID?,
        @RequestParam(required = false) categoryId: UUID?
    ): ApiResponse<TransactionPageResponse> =
        transactionService.getTransactions(userId, limit, cursor, cursorId, categoryId).toApiResponse()

    @GetMapping("/{id}")
    suspend fun getTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ): ApiResponse<TransactionResponse> =
        transactionService.getTransaction(userId, id).toApiResponse()

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createTransaction(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: CreateTransactionRequest
    ): ApiResponse<TransactionResponse> =
        transactionService.createTransaction(userId, request).toApiResponse()

    @PatchMapping("/{id}")
    suspend fun updateTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdateTransactionRequest
    ): ApiResponse<TransactionResponse> =
        transactionService.updateTransaction(userId, id, request).toApiResponse()

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ) = transactionService.deleteTransaction(userId, id)

    @GetMapping("/summary/monthly")
    suspend fun getMonthlySummary(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam year: Int,
        @RequestParam month: Int
    ): ApiResponse<MonthlySummaryResponse> =
        transactionService.getMonthlySummary(userId, year, month).toApiResponse()
}
