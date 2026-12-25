package com.duit.common

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.InvalidCredentialsException
import com.duit.auth.InvalidRefreshSessionException
import com.duit.auth.RefreshSessionUnavailableException
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.validation.FieldError
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.bind.support.WebExchangeBindException
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.reactive.resource.NoResourceFoundException
import org.springframework.web.reactive.result.method.annotation.ResponseEntityExceptionHandler
import org.springframework.web.server.MethodNotAllowedException
import org.springframework.web.server.MissingRequestValueException
import org.springframework.web.server.NotAcceptableStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.ServerWebInputException
import org.springframework.web.server.UnsupportedMediaTypeStatusException
import jakarta.validation.ConstraintViolationException
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

data class ApiResponse<T>(
    val data: T,
    val meta: ResponseMeta
)

data class ResponseMeta(
    val timestamp: Instant,
    val requestId: UUID
)

data class ApiError(
    val error: ErrorDetail
)

data class ErrorDetail(
    val code: ErrorCode,
    val message: String,
    val requestId: UUID,
    val fields: Map<String, String>? = null
)

fun <T> T.toApiResponse(exchange: ServerWebExchange): ApiResponse<T> {
    val context = RequestCorrelation.context(exchange)
    return ApiResponse(
        data = this,
        meta = ResponseMeta(
            timestamp = context.startedAt,
            requestId = context.requestId
        )
    )
}

enum class ErrorCode {
    ERR_AUTH_001,
    ERR_AUTH_002,
    ERR_AUTH_003,
    ERR_AUTH_REFRESH_401,
    ERR_AUTH_CSRF_403,
    ERR_AUTH_ORIGIN_403,
    ERR_AUTH_SESSION_SERVICE_503,
    ERR_AUTH_RESET_LINK_400,
    ERR_AUTH_CONFIRM_LINK_400,
    ERR_AUTH_EMAIL_UNCONFIRMED_403,
    ERR_AUTH_WAITING_403,
    ERR_VALIDATION_001,
    ERR_BAD_REQUEST_001,
    ERR_NOT_FOUND_404,
    ERR_METHOD_NOT_ALLOWED_405,
    ERR_NOT_ACCEPTABLE_406,
    ERR_PAYLOAD_TOO_LARGE_413,
    ERR_UNSUPPORTED_MEDIA_415,
    ERR_TX_001,
    ERR_TX_STALE_409,
    ERR_IDEMPOTENCY_CONFLICT_409,
    ERR_IDEMPOTENCY_IN_PROGRESS_409,
    ERR_RECEIPT_001,
    ERR_RECEIPT_CONFLICT_409,
    ERR_INTEGRITY_CONFLICT_409,
    ERR_BILL_001,
    ERR_BILL_002,
    ERR_BILL_003,
    ERR_BILL_004,
    ERR_BILL_005,
    ERR_BILL_006,
    ERR_BILL_STALE_409,
    ERR_BILL_PAID_ALLOCATION_CONFLICT_409,
    ERR_BILL_ITEM_TAKEN_409,
    ERR_BILL_JOIN_IDEMPOTENCY_CONFLICT_409,
    ERR_BILL_RECONCILIATION_REQUIRED_409,
    ERR_BILL_EXPIRED_410,
    ERR_BILL_CLOSED_410,
    ERR_INSIGHT_001,
    ERR_ANOMALY_001,
    ERR_ANOMALY_002,
    ERR_STMT_001,
    ERR_STMT_002,
    ERR_STMT_003,
    ERR_GMAIL_001,
    ERR_GMAIL_002,
    ERR_GMAIL_003,
    ERR_GMAIL_004,
    ERR_GMAIL_DISCONNECT_500,
    ERR_LEGAL_VERSION_409,
    ERR_LEGAL_REQUIRED_403,
    ERR_CONSENT_REQUIRED_403,
    ERR_PRIVACY_REAUTH_403,
    ERR_PRIVACY_CONFIRMATION_400,
    ERR_PRIVACY_CONFLICT_409,
    ERR_PRIVACY_EXPORT_TOO_LARGE_413,
    ERR_PRIVACY_SERVICE_503,
    ERR_MERCHANT_001,
    ERR_MERCHANT_002,
    ERR_MERCHANT_003,
    ERR_RATE_LIMIT_429,
    ERR_QUOTA_EXCEEDED_429,
    ERR_CONCURRENCY_LIMIT_429,
    ERR_RATE_LIMIT_SERVICE_503,
    ERR_SERVICE_UNAVAILABLE_503,
    ERR_INTERNAL_500
}

@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {

    override fun handleWebExchangeBindException(
        ex: WebExchangeBindException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        exchange: ServerWebExchange
    ): Mono<ResponseEntity<Any>> {
        val fields = ex.bindingResult.allErrors
            .filterIsInstance<FieldError>()
            .associate { it.field to (it.defaultMessage ?: "Invalid value") }
        return frameworkResponse(
            ex = ex,
            headers = headers,
            status = status,
            exchange = exchange,
            mapping = FrameworkError(
                code = ErrorCode.ERR_VALIDATION_001,
                message = "Request validation failed",
                fields = fields
            )
        )
    }

    override fun handleHandlerMethodValidationException(
        ex: HandlerMethodValidationException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        exchange: ServerWebExchange
    ): Mono<ResponseEntity<Any>> {
        val fields = ex.parameterValidationResults
            .associate { result ->
                val parameter = result.methodParameter.parameterName ?: "parameter"
                val message = result.resolvableErrors.firstOrNull()?.defaultMessage
                    ?: "Invalid value"
                parameter to message
            }
        return frameworkResponse(
            ex = ex,
            headers = headers,
            status = status,
            exchange = exchange,
            mapping = FrameworkError(
                code = ErrorCode.ERR_VALIDATION_001,
                message = "Request validation failed",
                fields = fields
            )
        )
    }

    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders?,
        status: HttpStatusCode,
        exchange: ServerWebExchange
    ): Mono<ResponseEntity<Any>> {
        if (exchange.response.isCommitted) {
            return Mono.error(ex)
        }
        val effectiveStatus = if (ex.hasCause<DataBufferLimitException>()) {
            HttpStatus.PAYLOAD_TOO_LARGE
        } else {
            status
        }
        return frameworkResponse(
            ex = ex,
            headers = headers,
            status = effectiveStatus,
            exchange = exchange,
            mapping = frameworkError(ex, effectiveStatus)
        )
    }

    @ExceptionHandler(DataBufferLimitException::class)
    fun handlePayloadTooLarge(
        ex: DataBufferLimitException,
        exchange: ServerWebExchange
    ): Mono<ResponseEntity<Any>> =
        frameworkResponse(
            ex = ex,
            headers = null,
            status = HttpStatus.PAYLOAD_TOO_LARGE,
            exchange = exchange,
            mapping = FrameworkError(
                ErrorCode.ERR_PAYLOAD_TOO_LARGE_413,
                "Request payload is too large"
            )
        )

    @ExceptionHandler(ConstraintViolationException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleConstraintViolation(
        ex: ConstraintViolationException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange = exchange,
        code = ErrorCode.ERR_VALIDATION_001,
        message = "Request validation failed",
        fields = ex.constraintViolations.associate { violation ->
            val field = violation.propertyPath.lastOrNull()?.name ?: "parameter"
            field to violation.message
        }.ifEmpty { null }
    )

    @ExceptionHandler(EmailAlreadyExistsException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleEmailExists(
        @Suppress("UNUSED_PARAMETER") ex: EmailAlreadyExistsException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_002, "Email already registered")

    @ExceptionHandler(InvalidCredentialsException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleInvalidCredentials(
        @Suppress("UNUSED_PARAMETER") ex: InvalidCredentialsException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_001, "Invalid credentials")

    @ExceptionHandler(InvalidRefreshSessionException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleInvalidRefreshSession(
        @Suppress("UNUSED_PARAMETER") ex: InvalidRefreshSessionException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_AUTH_REFRESH_401,
        "Session unavailable. Please sign in again."
    )

    @ExceptionHandler(com.duit.auth.InvalidResetLinkException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleInvalidResetLink(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.InvalidResetLinkException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_RESET_LINK_400, "This reset link has expired or was already used")

    @ExceptionHandler(com.duit.auth.InvalidConfirmationLinkException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleInvalidConfirmationLink(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.InvalidConfirmationLinkException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_CONFIRM_LINK_400, "This link has expired")

    @ExceptionHandler(com.duit.auth.EmailNotConfirmedException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handleEmailNotConfirmed(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.EmailNotConfirmedException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_EMAIL_UNCONFIRMED_403, "Confirm your email first")

    @ExceptionHandler(com.duit.auth.WaitingForApprovalException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handleWaitingForApproval(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.WaitingForApprovalException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_WAITING_403, "Your request to join hasn't been approved yet")

    @ExceptionHandler(com.duit.auth.AccessRequestNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleAccessRequestNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.AccessRequestNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_NOT_FOUND_404, "Resource not found")

    @ExceptionHandler(RefreshSessionUnavailableException::class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    fun handleRefreshSessionUnavailable(
        @Suppress("UNUSED_PARAMETER") ex: RefreshSessionUnavailableException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_AUTH_SESSION_SERVICE_503,
        "Session service is temporarily unavailable"
    )

    @ExceptionHandler(com.duit.auth.RefreshSessionLimitException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleRefreshSessionLimit(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.RefreshSessionLimitException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_AUTH_003,
        "You're signed in on too many devices. Sign out on one, or reset your password to sign out everywhere."
    )

    @ExceptionHandler(com.duit.auth.DeletedUserSessionException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleDeletedUserSession(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.auth.DeletedUserSessionException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_AUTH_REFRESH_401, "Session unavailable. Please sign in again.")

    @ExceptionHandler(com.duit.privacy.LegalVersionOutdatedException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleLegalVersionOutdated(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.LegalVersionOutdatedException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_LEGAL_VERSION_409,
        "The Terms or Privacy Notice has been updated. Read the current version and confirm again."
    )

    @ExceptionHandler(com.duit.privacy.LegalAcceptanceRequiredException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handleLegalAcceptanceRequired(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.LegalAcceptanceRequiredException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_LEGAL_REQUIRED_403,
        "Confirm the current Terms and Privacy Notice first"
    )

    @ExceptionHandler(com.duit.privacy.ConsentRequiredException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handleConsentRequired(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.ConsentRequiredException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_CONSENT_REQUIRED_403,
        "Duit needs your permission for this. You can change it in Privacy & Data."
    )

    @ExceptionHandler(IllegalArgumentException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleIllegalArgument(
        @Suppress("UNUSED_PARAMETER") ex: IllegalArgumentException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BAD_REQUEST_001, "Invalid request parameters")

    @ExceptionHandler(com.duit.transaction.TransactionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleTransactionNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.transaction.TransactionNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_NOT_FOUND_404, "Resource not found")

    @ExceptionHandler(com.duit.transaction.InvalidTransactionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidTransaction(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.transaction.InvalidTransactionException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_TX_001, "Invalid transaction data")

    @ExceptionHandler(com.duit.transaction.StaleTransactionException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleStaleTransaction(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.transaction.StaleTransactionException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_TX_STALE_409, "Transaction changed; refresh and review the latest version")

    @ExceptionHandler(com.duit.integrity.InvalidIdempotencyKeyException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleInvalidIdempotencyKey(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.integrity.InvalidIdempotencyKeyException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_VALIDATION_001, "Idempotency-Key is invalid")

    @ExceptionHandler(com.duit.integrity.IdempotencyConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleIdempotencyConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.integrity.IdempotencyConflictException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_IDEMPOTENCY_CONFLICT_409, "Idempotency-Key was used for a different request")

    @ExceptionHandler(com.duit.integrity.IdempotencyInProgressException::class)
    fun handleIdempotencyInProgress(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.integrity.IdempotencyInProgressException,
        exchange: ServerWebExchange
    ): ResponseEntity<ApiError> {
        val headers = HttpHeaders()
        headers.contentType = MediaType.APPLICATION_JSON
        headers.set(HttpHeaders.RETRY_AFTER, "2")
        return ResponseEntity(
            apiError(
                exchange,
                ErrorCode.ERR_IDEMPOTENCY_IN_PROGRESS_409,
                "Transaction creation is still in progress; retry with the same Idempotency-Key"
            ),
            headers,
            HttpStatus.CONFLICT
        )
    }

    @ExceptionHandler(com.duit.financial.FinancialValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleFinancialValidation(
        ex: com.duit.financial.FinancialValidationException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_VALIDATION_001,
        "Financial validation failed",
        mapOf(ex.field to ex.reason)
    )

    @ExceptionHandler(com.duit.provider.ProviderFailure::class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    fun handleProviderFailure(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.provider.ProviderFailure,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_SERVICE_UNAVAILABLE_503, "External service temporarily unavailable. Please try again later.")

    @ExceptionHandler(com.duit.receipt.ReceiptProcessingException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleReceiptProcessing(
        ex: com.duit.receipt.ReceiptProcessingException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_RECEIPT_001,
        ex.safePublicMessage ?: "Receipt processing failed"
    )

    @ExceptionHandler(com.duit.receipt.ReceiptConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleReceiptConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.receipt.ReceiptConflictException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_RECEIPT_CONFLICT_409, "Receipt source is already terminal")

    @ExceptionHandler(com.duit.bill.BillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleBillNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_001, "Bill not found")

    @ExceptionHandler(com.duit.bill.GuestBillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGuestBillNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.GuestBillNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_002, "Bill not found or unavailable")

    @ExceptionHandler(com.duit.bill.BillExpiredException::class)
    @ResponseStatus(HttpStatus.GONE)
    fun handleBillExpired(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillExpiredException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_EXPIRED_410, "Bill split has expired")

    @ExceptionHandler(com.duit.bill.BillClosedException::class)
    @ResponseStatus(HttpStatus.GONE)
    fun handleBillClosed(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillClosedException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_CLOSED_410, "Bill split is closed")

    @ExceptionHandler(com.duit.bill.BillValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleBillValidation(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillValidationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_004, "Invalid bill split request")

    @ExceptionHandler(com.duit.bill.StaleBillException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleStaleBill(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.StaleBillException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_STALE_409, "Bill changed; refresh and review the latest split")

    @ExceptionHandler(com.duit.bill.BillItemOverClaimedException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleBillItemOverClaimed(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillItemOverClaimedException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_ITEM_TAKEN_409, "Someone already claimed some of this item")

    @ExceptionHandler(com.duit.bill.BillPaidAllocationConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleBillPaidAllocationConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillPaidAllocationConflictException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_BILL_PAID_ALLOCATION_CONFLICT_409,
        "A settled participant would be changed; mark them unpaid before changing the split"
    )

    @ExceptionHandler(com.duit.bill.BillJoinIdempotencyConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleBillJoinIdempotencyConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillJoinIdempotencyConflictException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_BILL_JOIN_IDEMPOTENCY_CONFLICT_409,
        "Join Idempotency-Key was used for a different request"
    )

    @ExceptionHandler(com.duit.bill.BillReconciliationRequiredException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleBillReconciliationRequired(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillReconciliationRequiredException,
        exchange: ServerWebExchange
    ) = apiError(
        exchange,
        ErrorCode.ERR_BILL_RECONCILIATION_REQUIRED_409,
        "Legacy paid bill requires owner reconciliation before allocation changes"
    )

    @ExceptionHandler(com.duit.bill.ParticipantNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleParticipantNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.ParticipantNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_005, "Participant not found")

    @ExceptionHandler(com.duit.bill.PaymentQrProfileNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handlePaymentQrProfileNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.PaymentQrProfileNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_006, "Payment QR profile not found")

    @ExceptionHandler(com.duit.insight.InsightNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleInsightNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.insight.InsightNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_INSIGHT_001, "Insight not found")

    @ExceptionHandler(com.duit.anomaly.AnomalyNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleAnomalyNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.anomaly.AnomalyNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_ANOMALY_001, "Anomaly alert not found")

    @ExceptionHandler(com.duit.anomaly.InvalidAnomalyResolutionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidAnomalyResolution(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.anomaly.InvalidAnomalyResolutionException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_ANOMALY_002, "Invalid anomaly status")

    @ExceptionHandler(com.duit.anomaly.AnomalyConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleAnomalyConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.anomaly.AnomalyConflictException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_INTEGRITY_CONFLICT_409, "Anomaly alert was already resolved differently")

    @ExceptionHandler(com.duit.statement.StatementNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleStatementNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.statement.StatementNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_STMT_001, "Statement upload not found")

    @ExceptionHandler(com.duit.statement.StatementValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    // Every StatementValidationException message is fixed text written for the user (row numbers at most).
    fun handleStatementValidation(
        ex: com.duit.statement.StatementValidationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_STMT_002, ex.message ?: "Invalid bank statement")

    @ExceptionHandler(com.duit.statement.StatementConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleStatementConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.statement.StatementConflictException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_STMT_003, "Statement cannot be changed")

    @ExceptionHandler(com.duit.gmail.GmailConnectionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailConnection(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.gmail.GmailConnectionException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_GMAIL_001, "Gmail connection failed")

    @ExceptionHandler(com.duit.gmail.GmailExtractionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGmailExtractionNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.gmail.GmailExtractionNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_GMAIL_002, "eReceipt not found")

    @ExceptionHandler(com.duit.gmail.GmailExtractionConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleGmailExtractionConflict(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.gmail.GmailExtractionConflictException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_GMAIL_003, "eReceipt cannot be changed")

    @ExceptionHandler(com.duit.gmail.GmailValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailValidation(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.gmail.GmailValidationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_GMAIL_004, "Invalid eReceipt")

    @ExceptionHandler(com.duit.gmail.GmailLocalPersistenceException::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleGmailLocalPersistence(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.gmail.GmailLocalPersistenceException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_GMAIL_DISCONNECT_500, "Gmail disconnection did not complete")

    @ExceptionHandler(com.duit.privacy.PrivacyReauthenticationException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handlePrivacyReauthentication(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.PrivacyReauthenticationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_PRIVACY_REAUTH_403, "Current password is incorrect")

    @ExceptionHandler(com.duit.privacy.PrivacyConfirmationException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handlePrivacyConfirmation(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.PrivacyConfirmationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_PRIVACY_CONFIRMATION_400, "Account deletion confirmation is invalid")

    @ExceptionHandler(
        com.duit.privacy.PrivacyConflictException::class,
        com.duit.privacy.AccountDeletionInProgressException::class
    )
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handlePrivacyConflict(ex: Exception, exchange: ServerWebExchange) =
        apiError(exchange, ErrorCode.ERR_PRIVACY_CONFLICT_409, "A privacy operation is already in progress")

    @ExceptionHandler(com.duit.privacy.PrivacyExportTooLargeException::class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    fun handlePrivacyExportTooLarge(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.privacy.PrivacyExportTooLargeException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_PRIVACY_EXPORT_TOO_LARGE_413, "Personal data export exceeds the configured limit")

    @ExceptionHandler(
        com.duit.privacy.PrivacyInfrastructureUnavailableException::class,
        com.duit.privacy.PrivacyPostCommitException::class
    )
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    fun handlePrivacyUnavailable(ex: Exception, exchange: ServerWebExchange) =
        apiError(exchange, ErrorCode.ERR_PRIVACY_SERVICE_503, "Privacy service is temporarily unavailable")

    @ExceptionHandler(com.duit.merchant.MerchantNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleMerchantNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.merchant.MerchantNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_MERCHANT_001, "Merchant not found")

    @ExceptionHandler(com.duit.merchant.MerchantCategoryNotFoundException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleMerchantCategoryNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.merchant.MerchantCategoryNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_MERCHANT_002, "Category not found")

    @ExceptionHandler(com.duit.merchant.InvalidMerchantNameException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidMerchantName(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.merchant.InvalidMerchantNameException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_MERCHANT_003, "Merchant name is invalid")

    @ExceptionHandler(com.duit.ratelimit.RateLimitDeniedException::class)
    fun handleRateLimitDenied(
        ex: com.duit.ratelimit.RateLimitDeniedException,
        exchange: ServerWebExchange
    ): ResponseEntity<ApiError> {
        val (code, message) = when (ex.kind) {
            com.duit.ratelimit.LimitDenialKind.RATE ->
                ErrorCode.ERR_RATE_LIMIT_429 to "Too many requests. Please try again later."
            com.duit.ratelimit.LimitDenialKind.QUOTA ->
                ErrorCode.ERR_QUOTA_EXCEEDED_429 to
                    "Your usage limit for this operation has been reached."
            com.duit.ratelimit.LimitDenialKind.CONCURRENCY ->
                ErrorCode.ERR_CONCURRENCY_LIMIT_429 to "This operation is already in progress."
        }
        val headers = HttpHeaders()
        headers.contentType = MediaType.APPLICATION_JSON
        headers.set(
            HttpHeaders.RETRY_AFTER,
            com.duit.ratelimit.RateLimitErrorWriter.wholeSeconds(ex.decision.retryAfter).toString()
        )
        if (ex.decision.effectiveLimit != Long.MAX_VALUE) {
            headers.set(
                com.duit.ratelimit.RateLimitErrorWriter.RATE_LIMIT_LIMIT,
                ex.decision.effectiveLimit.toString()
            )
        }
        ex.decision.remaining?.let {
            headers.set(com.duit.ratelimit.RateLimitErrorWriter.RATE_LIMIT_REMAINING, it.toString())
        }
        ex.decision.resetAt?.let {
            headers.set(com.duit.ratelimit.RateLimitErrorWriter.RATE_LIMIT_RESET, it.epochSecond.toString())
        }
        return ResponseEntity(apiError(exchange, code, message), headers, HttpStatus.TOO_MANY_REQUESTS)
    }

    @ExceptionHandler(com.duit.ratelimit.RateLimitServiceUnavailableException::class)
    fun handleRateLimitUnavailable(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.ratelimit.RateLimitServiceUnavailableException,
        exchange: ServerWebExchange
    ): ResponseEntity<ApiError> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                apiError(
                    exchange,
                    ErrorCode.ERR_RATE_LIMIT_SERVICE_503,
                    "This service is temporarily unavailable. Please try again later."
                )
            )

    @ExceptionHandler(Exception::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleGeneric(ex: Exception, exchange: ServerWebExchange): ApiError {
        exchange.attributes[RequestCorrelation.FAILURE_ATTRIBUTE] = ex
        return apiError(exchange, ErrorCode.ERR_INTERNAL_500, "An unexpected error occurred")
    }

    private fun apiError(
        exchange: ServerWebExchange,
        code: ErrorCode,
        message: String,
        fields: Map<String, String>? = null
    ): ApiError {
        val context = RequestCorrelation.context(exchange)
        return ApiError(
            error = ErrorDetail(
                code = code,
                message = message,
                requestId = context.requestId,
                fields = fields
            )
        )
    }

    private fun frameworkResponse(
        ex: Exception,
        headers: HttpHeaders?,
        status: HttpStatusCode,
        exchange: ServerWebExchange,
        mapping: FrameworkError
    ): Mono<ResponseEntity<Any>> {
        if (status.is5xxServerError) {
            exchange.attributes[RequestCorrelation.FAILURE_ATTRIBUTE] = ex
        }
        val responseHeaders = HttpHeaders()
        headers?.let(responseHeaders::putAll)
        responseHeaders.contentType = MediaType.APPLICATION_JSON
        return Mono.just(
            ResponseEntity(
                apiError(
                    exchange = exchange,
                    code = mapping.code,
                    message = mapping.message,
                    fields = mapping.fields
                ),
                responseHeaders,
                status
            )
        )
    }

    private fun frameworkError(ex: Exception, status: HttpStatusCode): FrameworkError =
        when {
            ex.hasCause<DataBufferLimitException>() || status.value() == 413 ->
                FrameworkError(
                    ErrorCode.ERR_PAYLOAD_TOO_LARGE_413,
                    "Request payload is too large"
                )
            ex is MethodNotAllowedException || status.value() == 405 ->
                FrameworkError(
                    ErrorCode.ERR_METHOD_NOT_ALLOWED_405,
                    "HTTP method is not allowed"
                )
            ex is NotAcceptableStatusException || status.value() == 406 ->
                FrameworkError(
                    ErrorCode.ERR_NOT_ACCEPTABLE_406,
                    "Requested response format is not available"
                )
            ex is UnsupportedMediaTypeStatusException || status.value() == 415 ->
                FrameworkError(
                    ErrorCode.ERR_UNSUPPORTED_MEDIA_415,
                    "Request media type is not supported"
                )
            ex is NoResourceFoundException || status.value() == 404 ->
                FrameworkError(ErrorCode.ERR_NOT_FOUND_404, "Resource not found")
            ex is MissingRequestValueException ->
                FrameworkError(
                    ErrorCode.ERR_BAD_REQUEST_001,
                    "Required request value is missing"
                )
            ex is ServerWebInputException || status.value() == 400 ->
                FrameworkError(
                    ErrorCode.ERR_BAD_REQUEST_001,
                    "Request body or parameter is invalid"
                )
            status.is4xxClientError ->
                FrameworkError(
                    ErrorCode.ERR_BAD_REQUEST_001,
                    "Request could not be processed"
                )
            else ->
                FrameworkError(
                    ErrorCode.ERR_INTERNAL_500,
                    "An unexpected error occurred"
                )
        }

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean =
        generateSequence(this) { it.cause }.any { it is T }
}

private data class FrameworkError(
    val code: ErrorCode,
    val message: String,
    val fields: Map<String, String>? = null
)
