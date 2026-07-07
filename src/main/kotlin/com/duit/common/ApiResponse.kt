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

    @ExceptionHandler(com.duit.bill.BillUploadException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleBillUpload(ex: com.duit.bill.BillUploadException) = ApiError(
        error = ErrorDetail(code = "INVALID_BILL_UPLOAD", message = ex.message ?: "Invalid receipt image")
    )

    @ExceptionHandler(com.duit.bill.BillOcrException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleBillOcr(ex: com.duit.bill.BillOcrException) = ApiError(
        error = ErrorDetail(code = "BILL_OCR_FAILED", message = ex.message ?: "Receipt OCR failed")
    )

    @ExceptionHandler(com.duit.bill.InvalidBillReceiptException::class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    fun handleInvalidBillReceipt(ex: com.duit.bill.InvalidBillReceiptException) = ApiError(
        error = ErrorDetail(code = "INVALID_BILL_RECEIPT", message = ex.message ?: "Invalid receipt data")
    )

    @ExceptionHandler(Exception::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleGeneric(ex: Exception): ApiError {
        logger.error("Unexpected error occurred", ex)
        return ApiError(
            error = ErrorDetail(code = "INTERNAL_ERROR", message = "An unexpected error occurred: ${ex.message}")
        )
    }
}
