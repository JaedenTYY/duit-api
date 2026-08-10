package com.duit.receipt

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.transaction.TransactionResponse
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.util.UUID
import org.springframework.web.server.ServerWebExchange
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import jakarta.validation.Valid

@RestController
@RequestMapping("/receipt")
class ReceiptController(
    private val receiptService: ReceiptService,
    private val receiptUploadReader: ReceiptUploadReader,
    private val rateLimitCoordinator: RateLimitCoordinator
) {

    @PostMapping("/upload")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun uploadReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart,
        exchange: ServerWebExchange
    ): ApiResponse<ReceiptExtractionResponse> {
        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        val permit = rateLimitCoordinator.requireConsumedPermit(
            exchange,
            RateLimitPolicyNames.RECEIPT_PROCESSING,
            subject
        )
        val upload = receiptUploadReader.read(file)
        receiptService.validateReceiptImage(upload.bytes, upload.contentType)
        return rateLimitCoordinator.protectAfterRateCheckSuspend(
            permit
        ) {
            receiptService.processReceipt(userId, upload.bytes, upload.contentType)
        }.toApiResponse(exchange)
    }

    @PostMapping("/confirm")
    suspend fun confirmExtraction(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: ConfirmExtractionRequest,
        exchange: ServerWebExchange
    ): ApiResponse<TransactionResponse> =
        receiptService.confirmExtraction(userId, request).toApiResponse(exchange)
}
