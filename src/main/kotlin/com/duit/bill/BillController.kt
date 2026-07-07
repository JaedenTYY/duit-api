package com.duit.bill

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/bills")
class BillController(private val billService: BillService) {

    @PostMapping("/from-receipt")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createFromReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart
    ): ApiResponse<BillResponse> {
        val contentType = file.headers().contentType
        if (contentType == null || contentType.type != "image") {
            throw BillUploadException("The uploaded file must be an image.")
        }

        val bytes = DataBufferUtils.join(file.content())
            .map { buffer ->
                try {
                    ByteArray(buffer.readableByteCount()).also(buffer::read)
                } finally {
                    DataBufferUtils.release(buffer)
                }
            }
            .awaitSingle()

        if (bytes.isEmpty()) {
            throw BillUploadException("The uploaded image is empty.")
        }

        return billService.createFromReceipt(userId, bytes).toApiResponse()
    }
}
