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
import org.springframework.core.io.buffer.DataBufferUtils

@RestController
@RequestMapping("/receipt")
class ReceiptController(private val receiptService: ReceiptService) {

    @PostMapping("/upload")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun uploadReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart
    ): ApiResponse<ReceiptExtractionResponse> {
        val dataBuffer = DataBufferUtils.join(file.content()).awaitSingle()
        val bytes = ByteArray(dataBuffer.readableByteCount())
        dataBuffer.read(bytes)
        DataBufferUtils.release(dataBuffer)

        val contentType = file.headers().contentType?.toString() ?: "image/jpeg"
        return receiptService.processReceipt(userId, bytes, contentType).toApiResponse()
    }

    @PostMapping("/confirm")
    suspend fun confirmExtraction(
        @AuthenticationPrincipal userId: UUID,
        @RequestBody request: ConfirmExtractionRequest
    ): ApiResponse<TransactionResponse> =
        receiptService.confirmExtraction(userId, request).toApiResponse()
}
