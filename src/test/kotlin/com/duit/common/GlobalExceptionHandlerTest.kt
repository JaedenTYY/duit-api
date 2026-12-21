package com.duit.common

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.InvalidCredentialsException
import com.duit.receipt.ReceiptProcessingException
import com.duit.financial.FinancialValidationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import java.time.Instant
import java.util.UUID

class GlobalExceptionHandlerTest {

    private val handler = GlobalExceptionHandler()

    @Test
    fun `invalid credentials maps to auth error code`() {
        val exchange = exchange()
        val response = handler.handleInvalidCredentials(
            InvalidCredentialsException("internal authentication provider detail"),
            exchange
        )

        assertEquals(ErrorCode.ERR_AUTH_001, response.error.code)
        assertEquals("Invalid credentials", response.error.message)
        assertEquals(RequestCorrelation.context(exchange).requestId, response.error.requestId)
        assertNull(response.error.fields)
    }

    @Test
    fun `existing email maps to auth conflict code`() {
        val exchange = exchange()
        val response = handler.handleEmailExists(
            EmailAlreadyExistsException("users_email_key SQL constraint"),
            exchange
        )

        assertEquals(ErrorCode.ERR_AUTH_002, response.error.code)
        assertEquals("Email already registered", response.error.message)
        assertNull(response.error.fields)
    }

    @Test
    fun `statement validation tells the user what was wrong with the file`() {
        val response = handler.handleStatementValidation(
            com.duit.statement.StatementValidationException("This file isn't a PDF."),
            exchange()
        )

        assertEquals(ErrorCode.ERR_STMT_002, response.error.code)
        assertEquals("This file isn't a PDF.", response.error.message)
    }

    @Test
    fun `illegal argument maps to bad request code`() {
        val exchange = exchange()
        val response = handler.handleIllegalArgument(
            IllegalArgumentException("SELECT secret FROM credentials"),
            exchange
        )

        assertEquals(ErrorCode.ERR_BAD_REQUEST_001, response.error.code)
        assertEquals("Invalid request parameters", response.error.message)
        assertNull(response.error.fields)
    }

    @Test
    fun `unexpected exception maps to internal error code without leaking details`() {
        val exchange = exchange()
        val internalMessage =
            "SIMULATED_CREDENTIAL_MATERIAL SQL SELECT * FROM users path=/srv/duit/private/key.json"
        val response = handler.handleGeneric(
            IllegalStateException(internalMessage),
            exchange
        )

        assertEquals(ErrorCode.ERR_INTERNAL_500, response.error.code)
        assertEquals("An unexpected error occurred", response.error.message)
        assertEquals(
            IllegalStateException::class.java,
            exchange.getAttribute<Throwable>(RequestCorrelation.FAILURE_ATTRIBUTE)?.javaClass
        )
        assertNull(response.error.fields)
    }

    @Test
    fun `receipt internals are hidden unless a separate safe public message is supplied`() {
        val exchange = exchange()
        val response = handler.handleReceiptProcessing(
            ReceiptProcessingException(
                "SIMULATED_PROVIDER_CREDENTIAL SQL error /srv/private/credential.json"
            ),
            exchange
        )

        assertEquals("Receipt processing failed", response.error.message)
    }

    @Test
    fun `derived monetary overflow maps to stable controlled financial validation`() {
        val exchange = exchange()
        val response = handler.handleFinancialValidation(
            FinancialValidationException("amountMyr", "Value exceeds the supported maximum"),
            exchange
        )

        assertEquals(ErrorCode.ERR_VALIDATION_001, response.error.code)
        assertEquals("Financial validation failed", response.error.message)
        assertEquals(
            "Value exceeds the supported maximum",
            response.error.fields?.get("amountMyr")
        )
    }

    private fun exchange(): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/test").build())
        exchange.attributes[RequestCorrelation.CONTEXT_ATTRIBUTE] = RequestContext(
            requestId = UUID.randomUUID(),
            startedAt = Instant.parse("2026-07-27T00:00:00Z")
        )
        return exchange
    }
}
