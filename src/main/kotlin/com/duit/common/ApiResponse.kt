package com.duit.common

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.InvalidCredentialsException
import org.springframework.http.HttpStatus
import org.springframework.validation.FieldError
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.bind.support.WebExchangeBindException
import java.time.Instant
import java.util.UUID

// ── Response envelope ────────────────────────────────────────────────────────

data class ApiResponse<T>(
    val data: T,
    val meta: ResponseMeta = ResponseMeta()
)

data class ResponseMeta(
    val timestamp: Instant = Instant.now(),
    val requestId: UUID = UUID.randomUUID()
)

data class ApiError(
    val error: ErrorDetail
)

data class ErrorDetail(
    val code: String,
    val message: String,
    val requestId: UUID = UUID.randomUUID(),
    val fields: Map<String, String>? = null  // For validation errors
)

fun <T> T.toApiResponse() = ApiResponse(data = this)

// ── Global exception handler ─────────────────────────────────────────────────

@RestControllerAdvice
class GlobalExceptionHandler {
    private val logger = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(EmailAlreadyExistsException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleEmailExists(ex: EmailAlreadyExistsException) = ApiError(
        error = ErrorDetail(code = "EMAIL_EXISTS", message = ex.message ?: "Email already registered")
    )

    @ExceptionHandler(InvalidCredentialsException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleInvalidCredentials(ex: InvalidCredentialsException) = ApiError(
        error = ErrorDetail(code = "INVALID_CREDENTIALS", message = ex.message ?: "Invalid credentials")
    )

    @ExceptionHandler(WebExchangeBindException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleValidation(ex: WebExchangeBindException): ApiError {
        val fields = ex.bindingResult.allErrors
            .filterIsInstance<FieldError>()
            .associate { it.field to (it.defaultMessage ?: "Invalid value") }
        return ApiError(
            error = ErrorDetail(
                code = "VALIDATION_ERROR",
                message = "Request validation failed",
                fields = fields
            )
        )
    }

    @ExceptionHandler(com.duit.transaction.TransactionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleTransactionNotFound(ex: com.duit.transaction.TransactionNotFoundException) = ApiError(
        error = ErrorDetail(code = "NOT_FOUND", message = ex.message ?: "Resource not found")
    )

    @ExceptionHandler(com.duit.transaction.InvalidTransactionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidTransaction(ex: com.duit.transaction.InvalidTransactionException) = ApiError(
        error = ErrorDetail(code = "INVALID_TRANSACTION", message = ex.message ?: "Invalid transaction data")
    )

    @ExceptionHandler(com.duit.receipt.ReceiptProcessingException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleReceiptProcessing(ex: com.duit.receipt.ReceiptProcessingException) = ApiError(
        error = ErrorDetail(code = "RECEIPT_PROCESSING_ERROR", message = ex.message ?: "Receipt processing failed")
    )

    @ExceptionHandler(com.duit.bill.BillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleBillNotFound(ex: com.duit.bill.BillNotFoundException) = ApiError(
        error = ErrorDetail(code = "BILL_NOT_FOUND", message = ex.message ?: "Bill not found")
    )

    @ExceptionHandler(com.duit.bill.GuestBillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGuestBillNotFound(ex: com.duit.bill.GuestBillNotFoundException) = ApiError(
        error = ErrorDetail(code = "BILL_UNAVAILABLE", message = ex.message ?: "Bill not found or unavailable")
    )

    @ExceptionHandler(com.duit.bill.BillExpiredException::class)
    @ResponseStatus(HttpStatus.GONE)
    fun handleBillExpired(ex: com.duit.bill.BillExpiredException) = ApiError(
        error = ErrorDetail(code = "BILL_EXPIRED", message = ex.message ?: "Bill split has expired")
    )

    @ExceptionHandler(com.duit.bill.BillValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleBillValidation(ex: com.duit.bill.BillValidationException) = ApiError(
        error = ErrorDetail(code = "BILL_VALIDATION_ERROR", message = ex.message ?: "Invalid bill split request")
    )

    @ExceptionHandler(com.duit.bill.ParticipantNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleParticipantNotFound(ex: com.duit.bill.ParticipantNotFoundException) = ApiError(
        error = ErrorDetail(code = "PARTICIPANT_NOT_FOUND", message = ex.message ?: "Participant not found")
    )

    @ExceptionHandler(com.duit.bill.PaymentQrProfileNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handlePaymentQrProfileNotFound(ex: com.duit.bill.PaymentQrProfileNotFoundException) = ApiError(
        error = ErrorDetail(code = "PAYMENT_QR_PROFILE_NOT_FOUND", message = ex.message ?: "Payment QR profile not found")
    )

    @ExceptionHandler(com.duit.insight.InsightNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleInsightNotFound(ex: com.duit.insight.InsightNotFoundException) = ApiError(
        error = ErrorDetail(code = "INSIGHT_NOT_FOUND", message = ex.message ?: "Insight not found")
    )

    @ExceptionHandler(com.duit.anomaly.AnomalyNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleAnomalyNotFound(ex: com.duit.anomaly.AnomalyNotFoundException) = ApiError(
        error = ErrorDetail(code = "ANOMALY_NOT_FOUND", message = ex.message ?: "Anomaly alert not found")
    )

    @ExceptionHandler(com.duit.anomaly.InvalidAnomalyResolutionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidAnomalyResolution(ex: com.duit.anomaly.InvalidAnomalyResolutionException) = ApiError(
        error = ErrorDetail(code = "INVALID_ANOMALY_RESOLUTION", message = ex.message ?: "Invalid anomaly status")
    )

    @ExceptionHandler(com.duit.statement.StatementNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleStatementNotFound(ex: com.duit.statement.StatementNotFoundException) = ApiError(
        error = ErrorDetail(code = "STATEMENT_NOT_FOUND", message = ex.message ?: "Statement upload not found")
    )

    @ExceptionHandler(com.duit.statement.StatementValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleStatementValidation(ex: com.duit.statement.StatementValidationException) = ApiError(
        error = ErrorDetail(code = "INVALID_STATEMENT", message = ex.message ?: "Invalid bank statement")
    )

    @ExceptionHandler(com.duit.statement.StatementConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleStatementConflict(ex: com.duit.statement.StatementConflictException) = ApiError(
        error = ErrorDetail(code = "STATEMENT_CONFLICT", message = ex.message ?: "Statement cannot be changed")
    )

    @ExceptionHandler(com.duit.gmail.GmailConnectionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailConnection(ex: com.duit.gmail.GmailConnectionException) = ApiError(
        error = ErrorDetail(code = "GMAIL_CONNECTION_ERROR", message = ex.message ?: "Gmail connection failed")
    )

    @ExceptionHandler(com.duit.gmail.GmailExtractionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGmailExtractionNotFound(ex: com.duit.gmail.GmailExtractionNotFoundException) = ApiError(
        error = ErrorDetail(code = "GMAIL_EXTRACTION_NOT_FOUND", message = ex.message ?: "eReceipt not found")
    )

    @ExceptionHandler(com.duit.gmail.GmailExtractionConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleGmailExtractionConflict(ex: com.duit.gmail.GmailExtractionConflictException) = ApiError(
        error = ErrorDetail(code = "GMAIL_EXTRACTION_CONFLICT", message = ex.message ?: "eReceipt cannot be changed")
    )

    @ExceptionHandler(com.duit.gmail.GmailValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailValidation(ex: com.duit.gmail.GmailValidationException) = ApiError(
        error = ErrorDetail(code = "INVALID_GMAIL_ERECEIPT", message = ex.message ?: "Invalid eReceipt")
    )

    @ExceptionHandler(Exception::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleGeneric(ex: Exception): ApiError {
        logger.error("Unexpected error occurred", ex)
        return ApiError(
            error = ErrorDetail(code = "INTERNAL_ERROR", message = "An unexpected error occurred")
        )
    }
}
