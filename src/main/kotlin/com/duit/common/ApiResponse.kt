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
    val code: ErrorCode,
    val message: String,
    val requestId: UUID = UUID.randomUUID(),
    val fields: Map<String, String>? = null  // For validation errors
)

fun <T> T.toApiResponse() = ApiResponse(data = this)

enum class ErrorCode {
    ERR_AUTH_001,
    ERR_AUTH_002,
    ERR_VALIDATION_001,
    ERR_BAD_REQUEST_001,
    ERR_NOT_FOUND_404,
    ERR_TX_001,
    ERR_RECEIPT_001,
    ERR_BILL_001,
    ERR_BILL_002,
    ERR_BILL_003,
    ERR_BILL_004,
    ERR_BILL_005,
    ERR_BILL_006,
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
    ERR_MERCHANT_001,
    ERR_MERCHANT_002,
    ERR_MERCHANT_003,
    ERR_INTERNAL_500
}

// ── Global exception handler ─────────────────────────────────────────────────

@RestControllerAdvice
class GlobalExceptionHandler {
    private val logger = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(EmailAlreadyExistsException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleEmailExists(ex: EmailAlreadyExistsException) =
        ex.toApiError(ErrorCode.ERR_AUTH_002, "Email already registered")

    @ExceptionHandler(InvalidCredentialsException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleInvalidCredentials(ex: InvalidCredentialsException) =
        ex.toApiError(ErrorCode.ERR_AUTH_001, "Invalid credentials")

    @ExceptionHandler(WebExchangeBindException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleValidation(ex: WebExchangeBindException): ApiError {
        val fields = ex.bindingResult.allErrors
            .filterIsInstance<FieldError>()
            .associate { it.field to (it.defaultMessage ?: "Invalid value") }
        return ApiError(
            error = ErrorDetail(
                code = ErrorCode.ERR_VALIDATION_001,
                message = "Request validation failed",
                fields = fields
            )
        )
    }

    @ExceptionHandler(IllegalArgumentException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleIllegalArgument(ex: IllegalArgumentException) =
        ex.toApiError(ErrorCode.ERR_BAD_REQUEST_001, "Invalid request parameters")

    @ExceptionHandler(com.duit.transaction.TransactionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleTransactionNotFound(ex: com.duit.transaction.TransactionNotFoundException) =
        ex.toApiError(ErrorCode.ERR_NOT_FOUND_404, "Resource not found")

    @ExceptionHandler(com.duit.transaction.InvalidTransactionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidTransaction(ex: com.duit.transaction.InvalidTransactionException) =
        ex.toApiError(ErrorCode.ERR_TX_001, "Invalid transaction data")

    @ExceptionHandler(com.duit.receipt.ReceiptProcessingException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleReceiptProcessing(ex: com.duit.receipt.ReceiptProcessingException) =
        ex.toApiError(ErrorCode.ERR_RECEIPT_001, "Receipt processing failed")

    @ExceptionHandler(com.duit.bill.BillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleBillNotFound(ex: com.duit.bill.BillNotFoundException) =
        ex.toApiError(ErrorCode.ERR_BILL_001, "Bill not found")

    @ExceptionHandler(com.duit.bill.GuestBillNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGuestBillNotFound(ex: com.duit.bill.GuestBillNotFoundException) =
        ex.toApiError(ErrorCode.ERR_BILL_002, "Bill not found or unavailable")

    @ExceptionHandler(com.duit.bill.BillExpiredException::class)
    @ResponseStatus(HttpStatus.GONE)
    fun handleBillExpired(ex: com.duit.bill.BillExpiredException) =
        ex.toApiError(ErrorCode.ERR_BILL_003, "Bill split has expired")

    @ExceptionHandler(com.duit.bill.BillValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleBillValidation(ex: com.duit.bill.BillValidationException) =
        ex.toApiError(ErrorCode.ERR_BILL_004, "Invalid bill split request")

    @ExceptionHandler(com.duit.bill.ParticipantNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleParticipantNotFound(ex: com.duit.bill.ParticipantNotFoundException) =
        ex.toApiError(ErrorCode.ERR_BILL_005, "Participant not found")

    @ExceptionHandler(com.duit.bill.PaymentQrProfileNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handlePaymentQrProfileNotFound(ex: com.duit.bill.PaymentQrProfileNotFoundException) =
        ex.toApiError(ErrorCode.ERR_BILL_006, "Payment QR profile not found")

    @ExceptionHandler(com.duit.insight.InsightNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleInsightNotFound(ex: com.duit.insight.InsightNotFoundException) =
        ex.toApiError(ErrorCode.ERR_INSIGHT_001, "Insight not found")

    @ExceptionHandler(com.duit.anomaly.AnomalyNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleAnomalyNotFound(ex: com.duit.anomaly.AnomalyNotFoundException) =
        ex.toApiError(ErrorCode.ERR_ANOMALY_001, "Anomaly alert not found")

    @ExceptionHandler(com.duit.anomaly.InvalidAnomalyResolutionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidAnomalyResolution(ex: com.duit.anomaly.InvalidAnomalyResolutionException) =
        ex.toApiError(ErrorCode.ERR_ANOMALY_002, "Invalid anomaly status")

    @ExceptionHandler(com.duit.statement.StatementNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleStatementNotFound(ex: com.duit.statement.StatementNotFoundException) =
        ex.toApiError(ErrorCode.ERR_STMT_001, "Statement upload not found")

    @ExceptionHandler(com.duit.statement.StatementValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleStatementValidation(ex: com.duit.statement.StatementValidationException) =
        ex.toApiError(ErrorCode.ERR_STMT_002, "Invalid bank statement")

    @ExceptionHandler(com.duit.statement.StatementConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleStatementConflict(ex: com.duit.statement.StatementConflictException) =
        ex.toApiError(ErrorCode.ERR_STMT_003, "Statement cannot be changed")

    @ExceptionHandler(com.duit.gmail.GmailConnectionException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailConnection(ex: com.duit.gmail.GmailConnectionException) =
        ex.toApiError(ErrorCode.ERR_GMAIL_001, "Gmail connection failed")

    @ExceptionHandler(com.duit.gmail.GmailExtractionNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleGmailExtractionNotFound(ex: com.duit.gmail.GmailExtractionNotFoundException) =
        ex.toApiError(ErrorCode.ERR_GMAIL_002, "eReceipt not found")

    @ExceptionHandler(com.duit.gmail.GmailExtractionConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleGmailExtractionConflict(ex: com.duit.gmail.GmailExtractionConflictException) =
        ex.toApiError(ErrorCode.ERR_GMAIL_003, "eReceipt cannot be changed")

    @ExceptionHandler(com.duit.gmail.GmailValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleGmailValidation(ex: com.duit.gmail.GmailValidationException) =
        ex.toApiError(ErrorCode.ERR_GMAIL_004, "Invalid eReceipt")

    @ExceptionHandler(com.duit.merchant.MerchantNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleMerchantNotFound(ex: com.duit.merchant.MerchantNotFoundException) =
        ex.toApiError(ErrorCode.ERR_MERCHANT_001, "Merchant not found")

    @ExceptionHandler(com.duit.merchant.MerchantCategoryNotFoundException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleMerchantCategoryNotFound(ex: com.duit.merchant.MerchantCategoryNotFoundException) =
        ex.toApiError(ErrorCode.ERR_MERCHANT_002, "Category not found")

    @ExceptionHandler(com.duit.merchant.InvalidMerchantNameException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidMerchantName(ex: com.duit.merchant.InvalidMerchantNameException) =
        ex.toApiError(ErrorCode.ERR_MERCHANT_003, "Merchant name is invalid")

    @ExceptionHandler(Exception::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleGeneric(ex: Exception): ApiError {
        logger.error("Unexpected error occurred", ex)
        return apiError(ErrorCode.ERR_INTERNAL_500, "An unexpected error occurred")
    }

    private fun Throwable.toApiError(code: ErrorCode, fallbackMessage: String): ApiError =
        apiError(code, message ?: fallbackMessage)

    private fun apiError(
        code: ErrorCode,
        message: String,
        fields: Map<String, String>? = null
    ): ApiError = ApiError(
        error = ErrorDetail(
            code = code,
            message = message,
            fields = fields
        )
    )
}
