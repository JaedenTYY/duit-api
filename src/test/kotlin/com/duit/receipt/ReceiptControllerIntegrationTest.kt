package com.duit.receipt

import com.duit.auth.JwtService
import com.duit.auth.ValidatedAccessToken
import com.duit.category.CategoryRepository
import com.duit.common.ErrorCode
import com.duit.merchant.CategorisationResult
import com.duit.merchant.CategorisationSource
import com.duit.merchant.MerchantCategoryResolutionService
import com.duit.merchant.MerchantService
import com.duit.merchant.SemanticCallMode
import com.duit.privacy.ConsentPurpose
import com.duit.privacy.ConsentService
import com.duit.transaction.TransactionRepository
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.flow.flowOf
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.math.BigDecimal
import java.util.UUID
import java.time.Instant

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("test")
@TestPropertySource(
    properties = [
        "ocr.provider=integration-ocr",
        "ai.provider=integration-ai",
        "receipt.max-image-bytes=4"
    ]
)
class ReceiptControllerIntegrationTest {
    @Autowired
    private lateinit var webTestClient: WebTestClient

    @MockkBean
    private lateinit var jwtService: JwtService

    @MockkBean
    private lateinit var deletionMarkerStore: com.duit.privacy.DeletionMarkerStore

    @MockkBean
    private lateinit var receiptExtractionRepository: ReceiptExtractionRepository

    @MockkBean
    private lateinit var receiptItemRepository: ReceiptItemRepository

    @MockkBean
    private lateinit var receiptPersistenceService: ReceiptPersistenceService

    @MockkBean(relaxed = true)
    private lateinit var merchantService: MerchantService

    @MockkBean(relaxed = true)
    private lateinit var transactionRepository: TransactionRepository

    @MockkBean
    private lateinit var categoryRepository: CategoryRepository

    @MockkBean
    private lateinit var categoryResolutionService: MerchantCategoryResolutionService

    @MockkBean
    private lateinit var consents: ConsentService

    private val userId = UUID.fromString("00000000-0000-0000-0000-000000000123")
    private val extractionId = UUID.fromString("11111111-1111-1111-1111-111111111111")

    @BeforeEach
    fun setUp() {
        every { jwtService.validateAccessToken("valid-token") } returns ValidatedAccessToken(
            userId = userId,
            jti = "receipt-integration-jti",
            issuedAt = Instant.parse("2026-07-27T00:00:00Z"),
            expiresAt = Instant.parse("2026-07-28T00:00:00Z"),
            acceptedUntil = Instant.parse("2026-07-28T00:00:30Z")
        )
        coEvery { jwtService.isTokenBlocked(match { it.jti == "receipt-integration-jti" }) } returns false
        every { deletionMarkerStore.isMarked(any()) } returns reactor.core.publisher.Mono.just(false)

        every { consents.require(userId, ConsentPurpose.receipt_scan) } returns reactor.core.publisher.Mono.empty()

        coEvery { receiptExtractionRepository.save(any()) } answers {
            firstArg<ReceiptExtraction>().copy(id = extractionId)
        }
        coEvery { receiptPersistenceService.persist(userId, any(), any(), any()) } answers {
            ReceiptExtraction(
                id = extractionId,
                userId = userId,
                rawOcrText = "",
                extractedData = io.r2dbc.postgresql.codec.Json.of("{}"),
                confidence = "high",
                status = "pending"
            )
        }
        coEvery { receiptExtractionRepository.countByUserIdAndImageHash(userId, any()) } returns 1
        every { receiptItemRepository.saveAll(any<Iterable<ReceiptItem>>()) } answers {
            flowOf(*firstArg<Iterable<ReceiptItem>>().toList().toTypedArray())
        }
        coEvery {
            categoryResolutionService.resolveByMerchantName(
                userId,
                "Integration Cafe",
                SemanticCallMode.ENCLOSED_BY_EXPENSIVE_OPERATION
            )
        } returns CategorisationResult(
            merchantId = null,
            merchantName = "Integration Cafe",
            categoryId = null,
            source = CategorisationSource.NONE,
            personalised = false
        )
    }

    @Test
    fun `uploads receipt through OCR and AI providers without live Google credentials`() {
        webTestClient.post()
            .uri("/receipt/upload")
            .header("Authorization", "Bearer valid-token")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .bodyValue(multipartFile(validJpegBytes(), MediaType.IMAGE_JPEG))
            .exchange()
            .expectStatus().isCreated
            .expectBody()
            .jsonPath("$.data.extractionId").isEqualTo(extractionId.toString())
            .jsonPath("$.data.extractedData.merchantName").isEqualTo("Integration Cafe")
            .jsonPath("$.data.extractedData.currency").isEqualTo("MYR")
            .jsonPath("$.data.extractedData.total").isEqualTo("12.3400")
            .jsonPath("$.data.extractedData.lineItems[0].name").isEqualTo("Coffee")
            .jsonPath("$.data.confidence").isEqualTo("high")
    }

    @Test
    fun `calling the API directly without permission reaches neither OCR nor AI`() {
        every { consents.require(userId, ConsentPurpose.receipt_scan) } returns
            reactor.core.publisher.Mono.error(com.duit.privacy.ConsentRequiredException(ConsentPurpose.receipt_scan))
        providerCalls.set(0)

        webTestClient.post()
            .uri("/receipt/upload")
            .header("Authorization", "Bearer valid-token")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .bodyValue(multipartFile(validJpegBytes(), MediaType.IMAGE_JPEG))
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_CONSENT_REQUIRED_403.name)

        assertThat(providerCalls.get()).isZero()
    }

    @Test
    fun `rejects receipt upload that exceeds configured image limit`() {
        webTestClient.post()
            .uri("/receipt/upload")
            .header("Authorization", "Bearer valid-token")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .bodyValue(multipartFile(byteArrayOf(1, 2, 3, 4, 5), MediaType.IMAGE_JPEG))
            .exchange()
            .expectStatus().isEqualTo(422)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_RECEIPT_001.name)
            .jsonPath("$.error.message").isEqualTo("Receipt image must not exceed 4 bytes")
    }

    @Test
    fun `rejects unsupported receipt upload content type`() {
        webTestClient.post()
            .uri("/receipt/upload")
            .header("Authorization", "Bearer valid-token")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .bodyValue(multipartFile(byteArrayOf(1, 2, 3), MediaType.APPLICATION_PDF))
            .exchange()
            .expectStatus().isEqualTo(422)
            .expectBody()
            .jsonPath("$.error.code").isEqualTo(ErrorCode.ERR_RECEIPT_001.name)
            .jsonPath("$.error.message").isEqualTo("Unsupported receipt image type 'application/pdf'. Use JPEG, PNG, or WebP.")
    }

    private fun validJpegBytes() = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

    private fun multipartFile(bytes: ByteArray, contentType: MediaType) = MultipartBodyBuilder()
        .apply {
            part(
                "file",
                object : ByteArrayResource(bytes) {
                    override fun getFilename(): String = "receipt"
                }
            ).contentType(contentType)
        }
        .build()

    private companion object {
        val providerCalls = java.util.concurrent.atomic.AtomicInteger()
    }

    @TestConfiguration
    class ReceiptProviderTestConfig {
        @Bean
        fun integrationOcrProvider(): OcrProvider = object : OcrProvider {
            override val name = "integration-ocr"

            override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
                providerCalls.incrementAndGet()
                return OcrResult(
                    text = "Integration Cafe\nCoffee 12.34\nTotal 12.34",
                    confidence = 0.98,
                    provider = name
                )
            }
        }

        @Bean
        fun integrationAiExtractionProvider(): AiExtractionProvider = object : AiExtractionProvider {
            override val name = "integration-ai"

            override suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData =
                ExtractedReceiptData(
                    merchantName = "Integration Cafe",
                    merchantCategoryHint = "Cafe",
                    date = "2026-07-12",
                    currency = "MYR",
                    lineItems = listOf(LineItem("Coffee", BigDecimal.ONE, BigDecimal("12.34"))),
                    subtotal = BigDecimal("12.34"),
                    serviceCharge = null,
                    tax = BigDecimal.ZERO,
                    discountAmount = null,
                    total = BigDecimal("12.34"),
                    paymentMethod = "card",
                    confidence = "high",
                    fieldsNeedingReview = emptyList()
                )
        }
    }
}
