package com.duit.transaction

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ServerWebExchange
import java.time.Instant
import java.util.UUID

@RestController
@RequestMapping("/transactions")
@Validated
class TransactionController(
    private val transactionService: TransactionService,
    private val idempotencyService: com.duit.integrity.IdempotencyService
) {

    @GetMapping
    suspend fun listTransactions(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam(defaultValue = "20")
        @Min(1, message = "Transaction page limit must be at least 1")
        @Max(100, message = "Transaction page limit must be at most 100")
        @Parameter(
            description = "Page size. Defaults to 20; maximum 100.",
            schema = Schema(type = "integer", format = "int32", defaultValue = "20", minimum = "1", maximum = "100")
        )
        limit: Int,
        @RequestParam(required = false)
        @Parameter(description = "Cursor timestamp from the previous page; must be supplied with cursorId.")
        cursor: Instant?,
        @RequestParam(required = false)
        @Parameter(description = "Cursor UUID from the previous page; must be supplied with cursor.")
        cursorId: UUID?,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionPageResponse> {
        require((cursor == null) == (cursorId == null)) {
            "cursor and cursorId must be supplied together"
        }
        return transactionService.getTransactions(userId, limit, cursor, cursorId).toApiResponse(exchange)
    }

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
        @RequestHeader("Idempotency-Key")
        @Parameter(
            description = "Required operation key for manual transaction creation. Use 1-128 ASCII characters matching [A-Za-z0-9._:-]+. The server keeps a 24-hour idempotency window: the same key with the same canonical request replays the committed response, while the same key with a different request conflicts.",
            required = true,
            schema = Schema(minLength = 1, maxLength = 128, pattern = "[A-Za-z0-9._:-]+")
        )
        @Size(min = 1, max = 128)
        @Pattern(regexp = "[A-Za-z0-9._:-]+")
        idempotencyKey: String,
        @Valid @RequestBody request: CreateTransactionRequest,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionResponse> =
        idempotencyService.createTransaction(userId, idempotencyKey, request).toApiResponse(exchange)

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
        @PathVariable id: UUID,
        @RequestParam @PositiveOrZero expectedVersion: Long
    ) = transactionService.deleteTransaction(userId, id, expectedVersion)

    @GetMapping("/summary/monthly")
    suspend fun getMonthlySummary(
        @AuthenticationPrincipal userId: UUID,
        @RequestParam year: Int,
        @RequestParam
        @Min(1, message = "Month must be between 1 and 12")
        @Max(12, message = "Month must be between 1 and 12")
        @Parameter(description = "Month number interpreted in Asia/Kuala_Lumpur reporting time.", schema = Schema(minimum = "1", maximum = "12"))
        month: Int,
        exchange: ServerWebExchange
    ): ApiResponse<MonthlySummaryResponse> =
        transactionService.getMonthlySummary(userId, year, month).toApiResponse(exchange)
}
