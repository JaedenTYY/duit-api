package com.duit.integrity

import com.duit.transaction.CreateTransactionRequest
import com.duit.transaction.TransactionResponse
import com.duit.transaction.TransactionService
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import io.r2dbc.spi.R2dbcException
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.util.UUID

@Service
class IdempotencyService(
    private val repository: FinancialIdempotencyRepository,
    private val commandPolicy: ManualTransactionCommandPolicy,
    private val transactionService: TransactionService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${app.integrity.idempotency-wait-timeout:2s}") waitTimeout: Duration
) {
    private val waitTimeoutSetting = "${waitTimeout.toMillis().coerceIn(1, 10_000)}ms"

    @Transactional
    suspend fun createTransaction(
        userId: UUID,
        rawKey: String,
        request: CreateTransactionRequest
    ): TransactionResponse {
        val command = commandPolicy.normalize(request)
        val keyHash = commandPolicy.keyHash(rawKey)
        val requestHash = commandPolicy.requestHash(command)
        val operation = ManualTransactionCommandPolicy.OPERATION

        try {
            repository.configureBoundedWait(waitTimeoutSetting)
            val claim = repository.claimOrReclaim(
                userId = userId,
                operation = operation,
                keyHash = keyHash,
                requestHash = requestHash,
                expiresAt = clock.instant().plus(RETENTION)
            )
            if (claim != null) {
                metric("claimed")
                val response = transactionService.createNormalizedTransaction(userId, command)
                val responseJson = objectMapper.writeValueAsString(response)
                require(responseJson.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BYTES) {
                    "Idempotency response exceeded the bounded storage contract"
                }
                repository.complete(
                    userId,
                    operation,
                    keyHash,
                    requestHash,
                    HttpStatus.CREATED.value().toShort(),
                    responseJson
                )
                return response
            }

            val existing = repository.find(userId, operation, keyHash)
                ?: throw IdempotencyInProgressException()
            if (existing.requestHash != requestHash) {
                metric("conflict")
                throw IdempotencyConflictException()
            }
            if (existing.state != "completed" || existing.responseSchemaVersion != 1.toShort()) {
                metric("in_progress")
                throw IdempotencyInProgressException()
            }
            val stored = requireNotNull(existing.responseData)
            metric("replayed")
            return objectMapper.readValue(stored, TransactionResponse::class.java)
        } catch (error: DataAccessException) {
            if (error.hasSqlState("55P03")) {
                metric("in_progress")
                throw IdempotencyInProgressException()
            }
            throw error
        }
    }

    private fun metric(outcome: String) {
        meterRegistry.counter(
            "duit.integrity.idempotency",
            "operation", ManualTransactionCommandPolicy.OPERATION,
            "outcome", outcome
        ).increment()
    }

    private fun Throwable.hasSqlState(expected: String): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is R2dbcException && current.sqlState == expected) return true
            current = current.cause
        }
        return false
    }

    companion object {
        val RETENTION: Duration = Duration.ofHours(24)
        const val MAX_RESPONSE_BYTES = 16_384
    }
}

