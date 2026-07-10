package com.duit.bill

import com.duit.common.ErrorCode
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("test")
class BillSecurityTest {
    @Autowired
    private lateinit var webTestClient: WebTestClient

    @MockkBean
    private lateinit var billSplitService: BillSplitService

    @Test
    fun `guest cannot access authenticated owner endpoints`() {
        webTestClient.get()
            .uri("/bills/${UUID.randomUUID()}")
            .exchange()
            .expectStatus().isUnauthorized
    }

    @Test
    fun `guest bill routes are public but return safe errors`() {
        coEvery { billSplitService.getGuestBill("invalid") } throws GuestBillNotFoundException()

        webTestClient.get()
            .uri("/guest/bills/invalid")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_BILL_002.name)
    }
}
