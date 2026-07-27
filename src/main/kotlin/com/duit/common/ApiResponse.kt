package com.duit.common

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.InvalidCredentialsException
import org.springframework.http.HttpStatus
import org.springframework.validation.FieldError
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.bind.support.WebExchangeBindException
import org.springframework.web.server.ServerWebExchange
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

@RestControllerAdvice
class GlobalExceptionHandler {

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

    @ExceptionHandler(WebExchangeBindException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleValidation(ex: WebExchangeBindException, exchange: ServerWebExchange): ApiError {
        val fields = ex.bindingResult.allErrors
            .filterIsInstance<FieldError>()
            .associate { it.field to (it.defaultMessage ?: "Invalid value") }
        return apiError(
            exchange = exchange,
            code = ErrorCode.ERR_VALIDATION_001,
            message = "Request validation failed",
            fields = fields
        )
    }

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
    ) = apiError(exchange, ErrorCode.ERR_BILL_003, "Bill split has expired")

    @ExceptionHandler(com.duit.bill.BillValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleBillValidation(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.bill.BillValidationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_BILL_004, "Invalid bill split request")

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

    @ExceptionHandler(com.duit.statement.StatementNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleStatementNotFound(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.statement.StatementNotFoundException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_STMT_001, "Statement upload not found")

    @ExceptionHandler(com.duit.statement.StatementValidationException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleStatementValidation(
        @Suppress("UNUSED_PARAMETER") ex: com.duit.statement.StatementValidationException,
        exchange: ServerWebExchange
    ) = apiError(exchange, ErrorCode.ERR_STMT_002, "Invalid bank statement")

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
}
