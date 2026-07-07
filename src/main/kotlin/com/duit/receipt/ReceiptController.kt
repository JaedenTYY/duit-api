package com.duit.receipt

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.transaction.TransactionResponse
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import kotlinx.coroutines.reactor.awaitSingle
import java.util.UUID

@RestController
@RequestMapping("/receipt")
class ReceiptController(private val receiptService: ReceiptService) {

    @PostMapping("/upload")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun uploadReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart
    ): ApiResponse<ReceiptExtractionResponse> {
        val bytes = file.content().map { it.asByteBuffer() }
            .collectList()
            .map { buffers ->
                val totalSize = buffers.sumOf { it.remaining() }
                val byteArray = ByteArray(totalSize)
                var offset = 0
                for (buffer in buffers) {
                    val size = buffer.remaining()
                    buffer.get(byteArray, offset, size)
                    offset += size
                }
                byteArray
            }.awaitSingle()

        val contentType = file.headers().contentType?.toString() ?: "image/jpeg"
        return receiptService.processReceipt(userId, bytes, contentType).toApiResponse()
    }

    @PostMapping("/confirm")
    suspend fun confirmExtraction(
        @AuthenticationPrincipal userId: UUID,
        @RequestBody request: ConfirmExtractionRequest
    ): ApiResponse<TransactionResponse> =
        receiptService.confirmExtraction(userId, request).toApiResponse()

    @GetMapping("/pending")
    fun getPendingExtractions(
        @AuthenticationPrincipal userId: UUID
    ): kotlinx.coroutines.flow.Flow<ReceiptExtractionResponse> {
        return receiptService.getPendingExtractions(userId)
    }
}
