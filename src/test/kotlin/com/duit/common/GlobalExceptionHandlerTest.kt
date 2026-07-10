package com.duit.common

import com.duit.auth.EmailAlreadyExistsException
import com.duit.auth.InvalidCredentialsException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class GlobalExceptionHandlerTest {

    private val handler = GlobalExceptionHandler()

    @Test
    fun `invalid credentials maps to auth error code`() {
        val response = handler.handleInvalidCredentials(
            InvalidCredentialsException("Invalid email or password")
        )

        assertEquals(ErrorCode.ERR_AUTH_001, response.error.code)
        assertEquals("Invalid email or password", response.error.message)
        assertNull(response.error.fields)
    }

    @Test
    fun `existing email maps to auth conflict code`() {
        val response = handler.handleEmailExists(
            EmailAlreadyExistsException("An account with this email already exists")
        )

        assertEquals(ErrorCode.ERR_AUTH_002, response.error.code)
        assertEquals("An account with this email already exists", response.error.message)
        assertNull(response.error.fields)
    }

    @Test
    fun `illegal argument maps to bad request code`() {
        val response = handler.handleIllegalArgument(
            IllegalArgumentException("Invalid request parameters")
        )

        assertEquals(ErrorCode.ERR_BAD_REQUEST_001, response.error.code)
        assertEquals("Invalid request parameters", response.error.message)
        assertNull(response.error.fields)
    }

    @Test
    fun `unexpected exception maps to internal error code without leaking details`() {
        val response = handler.handleGeneric(
            IllegalStateException("database password leaked in exception detail")
        )

        assertEquals(ErrorCode.ERR_INTERNAL_500, response.error.code)
        assertEquals("An unexpected error occurred", response.error.message)
        assertNull(response.error.fields)
    }
}
