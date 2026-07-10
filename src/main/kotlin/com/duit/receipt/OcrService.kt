package com.duit.receipt

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

@Service
class OcrService(
    providers: List<OcrProvider>,
    @Value("\${ocr.provider:google-vision}") private val configuredProvider: String
) {
    private val logger = LoggerFactory.getLogger(OcrService::class.java)
    private val providersByName = providers.associateBy { it.name.lowercase() }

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
        return provider.performOcr(imageBytes, contentType)
    }
}
