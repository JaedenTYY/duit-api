package com.duit.statement

import com.duit.ratelimit.ConsumedRateLimitPermit
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.PooledByteBufAllocator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.core.io.buffer.PooledDataBuffer
import org.springframework.http.codec.multipart.FilePart
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import java.time.Duration
import java.util.UUID

class StatementUploadLifecycleTest {
    @Test
    fun `cancelling statement upload releases the accumulated multipart buffer`() {
        val userId = UUID.randomUUID()
        val factory = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT)
        val buffer = factory.wrap("%PDF-1.7".toByteArray())
        val file = mockk<FilePart>()
        every { file.content() } returns Flux.concat(Flux.just(buffer), Flux.never())
        val coordinator = mockk<RateLimitCoordinator>()
        every { coordinator.requireConsumedPermit(any(), any(), any()) } returns
            ConsumedRateLimitPermit(
                RateLimitPolicyNames.STATEMENT_PROCESSING,
                RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
            )
        val controller = StatementController(mockk(), mockk(), coordinator)

        StepVerifier.create(controller.upload(userId, file, mockk<ServerWebExchange>()))
            .thenAwait(Duration.ofMillis(50))
            .thenCancel()
            .verify()

        assertFalse((buffer as PooledDataBuffer).isAllocated)
    }
}
