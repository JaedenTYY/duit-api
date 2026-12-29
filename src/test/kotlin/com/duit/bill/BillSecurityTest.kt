package com.duit.bill

import com.duit.common.ErrorCode
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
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
    fun `changing a split's items, people, payer or currency needs an account, and so does answering for a payer`() {
        val (bill, group, person) = List(3) { UUID.randomUUID() }
        for ((method, path) in listOf(
            HttpMethod.PATCH to "/bills/$bill/items",
            HttpMethod.POST to "/bills/$bill/items",
            HttpMethod.DELETE to "/bills/$bill/items/$person",
            HttpMethod.PUT to "/bills/$bill/payer-qr",
            HttpMethod.PATCH to "/bills/$bill/payer",
            HttpMethod.POST to "/bills/$bill/participants",
            HttpMethod.DELETE to "/bills/$bill/participants/$person",
            HttpMethod.POST to "/bills/shared/any-link/payer-qr",
            HttpMethod.PATCH to "/split-groups/$group",
            HttpMethod.POST to "/split-groups/$group/members",
            HttpMethod.DELETE to "/split-groups/$group/members/$person",
            HttpMethod.POST to "/split-groups/$group/payments",
            HttpMethod.DELETE to "/split-groups/$group/payments/$person",
            HttpMethod.GET to "/split-groups/$group/events",
            HttpMethod.POST to "/split-groups/shared/any-link/expenses"
        )) {
            webTestClient.method(method).uri(path).exchange().expectStatus().isUnauthorized
        }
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
