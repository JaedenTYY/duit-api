package com.duit.receipt

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

@Service
class AiExtractionService(
    providers: List<AiExtractionProvider>,
    @Value("\${ai.provider:gemini}") private val configuredProvider: String,
    @Value("\${app.mock-ai:false}") private val mockAi: Boolean
) {
    private val logger = LoggerFactory.getLogger(AiExtractionService::class.java)
    private val providersByName = providers.associateBy { it.name.lowercase() }

    fun isMockMode(): Boolean = selectedProviderName() == "mock"

    fun selectedProviderName(): String = if (mockAi) "mock" else configuredProvider.trim().lowercase()

    fun selectedProvider(): AiExtractionProvider {
        val providerName = selectedProviderName()
        return providersByName[providerName]
            ?: throw ReceiptProcessingException("Unsupported AI provider '$providerName'. Supported providers: ${providersByName.keys.sorted()}")
    }

    suspend fun extract(ocrText: String, ocrConfidence: Double): ExtractedReceiptData {
        val provider = selectedProvider()
        if (provider.name == "mock") {
            logger.warn("Using mock AI receipt extraction")
        }
        return provider.extract(ocrText, ocrConfidence)
    }
}
