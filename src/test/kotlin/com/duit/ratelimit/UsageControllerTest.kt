package com.duit.ratelimit

import com.duit.common.RequestContext
import com.duit.common.RequestCorrelation
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

class UsageControllerTest {
    private val coordinator = mockk<RateLimitCoordinator>()
    private val userId = UUID.randomUUID()
    private val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
    private val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/usage")).apply {
        attributes[RequestCorrelation.CONTEXT_ATTRIBUTE] = RequestContext(UUID.randomUUID(), Instant.EPOCH)
    }

    @Test
    fun `lists the signed-in user's allowances in order and leaves out features with no limit`() {
        val reset = Instant.parse("2026-12-23T00:00:00Z")
        every { coordinator.allowance(RateLimitPolicyNames.RECEIPT_PROCESSING, subject) } returns
            Mono.just(RateLimitAllowance(30, 26, reset, null))
        every { coordinator.allowance(RateLimitPolicyNames.STATEMENT_PROCESSING, subject) } returns Mono.empty()
        every { coordinator.allowance(RateLimitPolicyNames.INSIGHT_GENERATION, subject) } returns
            Mono.just(RateLimitAllowance(8, 0, reset, reset))

        val usage = UsageController(coordinator).usage(userId, exchange).block()!!.data

        assertThat(usage).containsExactly(
            UsageResponse("receipt", 30, 26, reset, null),
            UsageResponse("insight", 8, 0, reset, reset)
        )
    }
}
