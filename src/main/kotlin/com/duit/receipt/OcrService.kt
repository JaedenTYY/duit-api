package com.duit.receipt

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import com.duit.provider.*
import jakarta.annotation.PostConstruct

@Service
class OcrService(
    providers: List<OcrProvider>,
    @Value("\${ocr.provider:google-vision}") private val configuredProvider: String,
    @Value("\${receipt.max-ocr-chars:12000}") private val maxOcrChars: Int = 12000,
    private val providerMetrics: ProviderMetrics? = null
) {
    private val logger = LoggerFactory.getLogger(OcrService::class.java)
    private val providersByName = providerRegistry(providers) { it.name }

    @PostConstruct
    fun validateSelection() { selectedProvider() }

    fun selectedProviderName(): String = configuredProvider.trim().lowercase()

    fun selectedProvider(): OcrProvider {
        val providerName = selectedProviderName()
        return providersByName[providerName]
            ?: throw ReceiptProcessingException("Unsupported OCR provider '$providerName'. Supported providers: ${providersByName.keys.sorted()}")
    }

    suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        val provider = selectedProvider()
        if (provider.name == "mock") {
            logger.info("Using mock OCR provider")
        } else {
            logger.info("Using OCR provider: {}", provider.name)
        }
        val result = providerMetrics.observeSuspend(ProviderOperation.OCR, provider.name) {
            providerBudget(35) { provider.performOcr(imageBytes, contentType) }
        }
        if (result.text.isBlank()) throw ReceiptProcessingException("No readable receipt text was detected")
        if (result.text.length > maxOcrChars || !Charsets.UTF_8.newEncoder().canEncode(result.text) || result.text.any {
                (it.isISOControl() && it !in "\n\r\t") || it == '\uFFFD'
            }) throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        if (!result.confidence.isFinite() || result.confidence !in 0.0..1.0) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        return result.copy(text = result.text.trim(), provider = provider.name.trim().lowercase())
    }
}
