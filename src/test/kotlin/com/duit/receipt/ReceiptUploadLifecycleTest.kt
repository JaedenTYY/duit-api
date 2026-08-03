package com.duit.receipt

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.reactor.mono
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.core.io.buffer.PooledDataBuffer
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePart
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import io.netty.buffer.PooledByteBufAllocator
import java.time.Duration

class ReceiptUploadLifecycleTest {
    @Test
    fun `cancellation releases an accumulated multipart data buffer`() {
        val factory = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT)
        val buffer = factory.wrap(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        val file = mockk<FilePart>()
        every { file.content() } returns Flux.concat(Flux.just(buffer), Flux.never())

        StepVerifier.create(mono { ReceiptUploadReader().read(file) })
            .thenAwait(Duration.ofMillis(50))
            .thenCancel()
            .verify()

        assertFalse((buffer as PooledDataBuffer).isAllocated)
    }

    @Test
    fun `successful in-memory upload releases its multipart data buffer`() {
        val factory = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT)
        val buffer = factory.wrap(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        val file = mockk<FilePart>()
        val headers = HttpHeaders().apply { contentType = MediaType.IMAGE_JPEG }
        every { file.content() } returns Flux.just(buffer)
        every { file.headers() } returns headers

        StepVerifier.create(mono { ReceiptUploadReader().read(file) })
            .expectNextMatches { it.bytes.size == 3 && it.contentType == MediaType.IMAGE_JPEG_VALUE }
            .verifyComplete()

        assertFalse((buffer as PooledDataBuffer).isAllocated)
    }
}
