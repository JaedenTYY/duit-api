package com.duit.merchant

import com.duit.auth.JwtService
import com.duit.auth.ValidatedAccessToken
import com.duit.common.ErrorCode
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.UUID
import java.time.Instant
import com.duit.privacy.DeletionMarkerStore

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("test")
class MerchantControllerIntegrationTest {
    @Autowired
    private lateinit var webTestClient: WebTestClient

    @MockkBean
    private lateinit var jwtService: JwtService

    @MockkBean
    private lateinit var deletionMarkerStore: DeletionMarkerStore

    @MockkBean(relaxed = true)
    private lateinit var merchantService: MerchantService

    @MockkBean
    private lateinit var merchantRepository: MerchantRepository

    @MockkBean
    private lateinit var preferenceService: UserMerchantCategoryPreferenceService

    @MockkBean
    private lateinit var globalCategorisationService: GlobalMerchantCategorisationService

    private val userId = UUID.fromString("00000000-0000-0000-0000-000000000456")

    @BeforeEach
    fun setUp() {
        every { jwtService.validateAccessToken("valid-token") } returns ValidatedAccessToken(
            userId = userId,
            jti = "merchant-validation-jti",
            issuedAt = Instant.parse("2026-07-27T00:00:00Z"),
            expiresAt = Instant.parse("2026-07-28T00:00:00Z"),
            acceptedUntil = Instant.parse("2026-07-28T00:00:30Z")
        )
        coEvery { jwtService.isTokenBlocked("merchant-validation-jti") } returns false
        every { deletionMarkerStore.isMarked(any()) } returns reactor.core.publisher.Mono.just(false)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "   ", "---"])
    fun `invalid empty whitespace or punctuation merchant name returns controlled response without insertion`(
        name: String
    ) {
        categorise(name)
            .expectStatus().isEqualTo(422)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_MERCHANT_003.name)
            .jsonPath("$.error.message").isEqualTo("Merchant name is invalid")

        coVerify(exactly = 0) { merchantService.findOrCreate(any(), any(), any()) }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    @Test
    fun `merchant name longer than 255 characters returns controlled response without insertion`() {
        categorise("a".repeat(256))
            .expectStatus().isEqualTo(422)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_MERCHANT_003.name)

        coVerify(exactly = 0) { merchantService.findOrCreate(any(), any(), any()) }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    @Test
    fun `valid merchant name is accepted without creating a preview merchant`() {
        coEvery { merchantRepository.findByCanonical("validmerchant") } returns null
        coEvery {
            globalCategorisationService.categorise("Valid Merchant", null)
        } returns CategorisationResult.none("Valid Merchant")

        categorise(" Valid Merchant ")
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.data.source").isEqualTo(CategorisationSource.NONE.name)

        coVerify(exactly = 1) { merchantRepository.findByCanonical("validmerchant") }
        coVerify(exactly = 0) { merchantService.findOrCreate(any(), any(), any()) }
        coVerify(exactly = 0) { merchantRepository.save(any()) }
    }

    private fun categorise(name: String): WebTestClient.ResponseSpec =
        webTestClient.get()
            .uri { builder ->
                builder.path("/merchants/categorise")
                    .queryParam("name", name)
                    .build()
            }
            .header("Authorization", "Bearer valid-token")
            .exchange()
}
