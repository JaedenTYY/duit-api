package com.duit.provider

import com.duit.common.GlobalExceptionHandler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Mono

class ProviderErrorTranslationTest {
    @Test
    fun `provider outage is generic 503 while receipt input remains 422`() {
        val client = WebTestClient.bindToController(FailureController())
            .controllerAdvice(GlobalExceptionHandler())
            .webFilter<WebTestClient.ControllerSpec>(com.duit.common.RequestCorrelationWebFilter(java.time.Clock.systemUTC())).build()
        for (path in listOf("/provider", "/timeout", "/malformed")) {
            client.get().uri(path).exchange().expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error.code").isEqualTo("ERR_SERVICE_UNAVAILABLE_503")
                .jsonPath("$.error.message").isEqualTo("External service temporarily unavailable. Please try again later.")
        }
        client.get().uri("/input").exchange().expectStatus().value { assertEquals(422, it) }
            .expectBody().jsonPath("$.error.code").isEqualTo("ERR_RECEIPT_001")
    }
    @io.swagger.v3.oas.annotations.Hidden
    @RestController
    class FailureController {
        @GetMapping("/provider") fun provider(): Mono<String> = Mono.error(ProviderFailure())
        @GetMapping("/timeout") fun timeout(): Mono<String> = Mono.error(ProviderFailure(ProviderFailureReason.TIMEOUT))
        @GetMapping("/malformed") fun malformed(): Mono<String> = Mono.error(ProviderFailure(ProviderFailureReason.INVALID_RESPONSE))
        @GetMapping("/input") fun input(): Mono<String> = Mono.error(com.duit.receipt.ReceiptProcessingException("invalid image"))
    }
}
