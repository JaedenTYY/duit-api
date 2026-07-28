package com.duit.statement

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/statements")
class StatementController(
    private val statementService: StatementService,
    private val importService: StatementImportService,
    private val rateLimitCoordinator: RateLimitCoordinator
) {
    @PostMapping("/upload")
    @ResponseStatus(HttpStatus.CREATED)
    fun upload(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<StatementUploadResponse>> =
        Mono.fromSupplier {
            val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
            rateLimitCoordinator.requireConsumedPermit(
                exchange,
                RateLimitPolicyNames.STATEMENT_PROCESSING,
                subject
            )
        }.flatMap { permit ->
            DataBufferUtils.join(file.content(), StatementPdfValidator.MAX_PDF_BYTES + 1)
            .map { buffer ->
                try {
                    ByteArray(buffer.readableByteCount()).also(buffer::read)
                } finally {
                    DataBufferUtils.release(buffer)
                }
            }
            .flatMap { bytes ->
                statementService.upload(
                    userId = userId,
                    originalFileName = file.filename(),
                    contentType = file.headers().contentType?.toString(),
                    bytes = bytes,
                    permit = permit
                )
            }
            .onErrorMap(DataBufferLimitException::class.java) {
                StatementValidationException("PDF must not exceed 10 MB")
            }
            .map { it.toApiResponse(exchange) }
        }

    @GetMapping("/{uploadId}")
    fun get(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable uploadId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<StatementUploadResponse>> =
        statementService.get(userId, uploadId).map { it.toApiResponse(exchange) }

    @GetMapping("/{uploadId}/rows")
    fun rows(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable uploadId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<List<StatementRowResponse>>> =
        statementService.rows(userId, uploadId).map { it.toApiResponse(exchange) }

    @PostMapping("/{uploadId}/confirm")
    fun confirm(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable uploadId: UUID,
        @RequestBody request: ConfirmStatementRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<StatementImportResponse>> =
        importService.confirm(userId, uploadId, request).map { it.toApiResponse(exchange) }

    @DeleteMapping("/{uploadId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable uploadId: UUID
    ): Mono<Void> = statementService.delete(userId, uploadId)
}
