package com.duit.transaction

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ServerWebExchange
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
        exchange: ServerWebExchange
    ): ApiResponse<TransactionPageResponse> =
        transactionService.getTransactions(userId, limit, cursor, cursorId).toApiResponse(exchange)

    @GetMapping("/{id}")
    suspend fun getTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionResponse> =
        transactionService.getTransaction(userId, id).toApiResponse(exchange)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createTransaction(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: CreateTransactionRequest,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionResponse> =
        transactionService.createTransaction(userId, request).toApiResponse(exchange)

    @PatchMapping("/{id}")
    suspend fun updateTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdateTransactionRequest,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionResponse> =
        transactionService.updateTransaction(userId, id, request).toApiResponse(exchange)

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
        @RequestParam month: Int,
        exchange: ServerWebExchange
    ): ApiResponse<MonthlySummaryResponse> =
        transactionService.getMonthlySummary(userId, year, month).toApiResponse(exchange)
}
