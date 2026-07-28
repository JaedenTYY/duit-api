package com.duit.receipt

import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePart
import org.springframework.stereotype.Component

data class ReceiptUpload(
    val bytes: ByteArray,
    val contentType: String
)

@Component
class ReceiptUploadReader(
    @Value("\${receipt.max-image-bytes:10485760}")
    private val maxImageBytes: Int = 10 * 1024 * 1024
) {
    suspend fun read(file: FilePart): ReceiptUpload {
        val bytes = try {
            DataBufferUtils.join(file.content(), maxImageBytes)
                .map { buffer ->
                    try {
                        ByteArray(buffer.readableByteCount()).also(buffer::read)
                    } finally {
                        DataBufferUtils.release(buffer)
                    }
                }
                .awaitSingle()
        } catch (_: DataBufferLimitException) {
            val message = "Receipt image must not exceed $maxImageBytes bytes"
            throw ReceiptProcessingException(message = message, safePublicMessage = message)
        }
        return ReceiptUpload(
            bytes = bytes,
            contentType = file.headers().contentType?.toString() ?: MediaType.IMAGE_JPEG_VALUE
        )
    }
}
