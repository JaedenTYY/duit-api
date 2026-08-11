package com.duit.receipt

import com.duit.financial.FinancialDecimalPolicy
import com.duit.financial.FinancialValidationException
import com.duit.financial.SupportedCurrency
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
        return normalize(provider.extract(ocrText, ocrConfidence))
    }

    internal fun normalize(data: ExtractedReceiptData): ExtractedReceiptData {
        try {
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
                confidence = if (review.isNotEmpty() && data.confidence == "high") "medium" else data.confidence,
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
