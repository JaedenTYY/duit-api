package com.duit.receipt

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.SupportedCurrency
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import com.duit.provider.*
import jakarta.annotation.PostConstruct

@Service
class AiExtractionService(
    providers: List<AiExtractionProvider>,
    @Value("\${ai.provider:gemini}") private val configuredProvider: String,
    @Value("\${app.mock-ai:false}") private val mockAi: Boolean,
    @Value("\${receipt.max-ocr-chars:12000}") private val maxOcrChars: Int = 12000,
    private val providerMetrics: ProviderMetrics? = null
) {
    private val logger = LoggerFactory.getLogger(AiExtractionService::class.java)
    private val providersByName = providerRegistry(providers) { it.name }

    fun isMockMode(): Boolean = selectedProviderName() == "mock"

    @PostConstruct
    fun validateSelection() { selectedProvider() }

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
        if (ocrText.isBlank() || ocrText.length > maxOcrChars || !ocrConfidence.isFinite() || ocrConfidence !in 0.0..1.0) {
            throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
        }
        val data = providerMetrics.observeSuspend(ProviderOperation.RECEIPT, provider.name) {
            providerBudget(65) {
                try { provider.extract(ocrText, ocrConfidence) }
                catch (error: Exception) {
                    if (error is java.util.concurrent.CancellationException || error is ProviderFailure) throw error
                    throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
                }
            }
        }
        return normalize(data).let {
            if (ocrConfidence < 0.5) it.copy(confidence = "low", fieldsNeedingReview = (it.fieldsNeedingReview + "ocr_text").distinct())
            else it
        }
    }

    internal fun normalize(data: ExtractedReceiptData): ExtractedReceiptData {
        try {
            if ((data.merchantName?.length ?: 0) > 255 || data.lineItems.size > 500 ||
                data.lineItems.any { it.name.isBlank() || it.name.length > 255 } ||
                data.fieldsNeedingReview.size > 32 || data.fieldsNeedingReview.any { it.length > 100 } ||
                (data.merchantCategoryHint?.length ?: 0) > 255) {
                throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE)
            }
            data.date?.let {
                try { java.time.LocalDate.parse(it) }
                catch (_: java.time.DateTimeException) { throw ProviderFailure(ProviderFailureReason.INVALID_RESPONSE) }
            }
            val currency = SupportedCurrency.parse(data.currency).name
            val normalizedItems = data.lineItems.mapIndexed { index, item ->
                val normalized = item.copy(
                    qty = FinancialDecimalPolicy.validateQuantity(item.qty, "lineItems[$index].qty"),
                    unitPrice = FinancialDecimalPolicy.validateNonNegativeAmount(
                        item.unitPrice,
                        "lineItems[$index].unitPrice"
                    )
                )
                normalized to FinancialDecimalPolicy.multiplyAmounts(
                    normalized.qty,
                    normalized.unitPrice,
                    "lineItems[$index].lineTotal"
                )
            }
            val items = normalizedItems.map { it.first }
            val subtotal = data.subtotal?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "subtotal")
            }
            val tax = data.tax?.let { FinancialDecimalPolicy.validateNonNegativeAmount(it, "tax") }
            val serviceCharge = data.serviceCharge?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "serviceCharge")
            }
            val discount = data.discountAmount?.let {
                FinancialDecimalPolicy.validateNonNegativeAmount(it, "discountAmount")
            }
            val total = FinancialDecimalPolicy.validateAmount(data.total, "total")
            val review = data.fieldsNeedingReview.toMutableSet()
            if (data.merchantName.isNullOrBlank()) review += "merchant_name"
            val itemSubtotal = normalizedItems.fold(java.math.BigDecimal.ZERO) { sum, item ->
                sum.add(item.second)
            }
            val base = subtotal ?: itemSubtotal.takeIf { items.isNotEmpty() }
            if (base != null) {
                val expected = base.add(tax ?: java.math.BigDecimal.ZERO)
                    .add(serviceCharge ?: java.math.BigDecimal.ZERO)
                    .subtract(discount ?: java.math.BigDecimal.ZERO)
                if (expected.subtract(total).abs() > java.math.BigDecimal("0.05")) {
                    review += "total_amount"
                }
            }
            return data.copy(
                currency = currency,
                lineItems = items,
                subtotal = subtotal,
                tax = tax,
                serviceCharge = serviceCharge,
                discountAmount = discount,
                total = total,
                confidence = when {
                    data.merchantName.isNullOrBlank() || data.confidence !in setOf("high", "medium", "low") -> "low"
                    review.isNotEmpty() && data.confidence == "high" -> "medium"
                    else -> data.confidence
                },
                fieldsNeedingReview = review.sorted()
            )
        } catch (error: FinancialValidationException) {
            throw ReceiptProcessingException(
                message = "Receipt extraction financial field ${error.field} is invalid: ${error.reason}",
                safePublicMessage = "Receipt financial values require review before confirmation"
            )
        }
    }
}
