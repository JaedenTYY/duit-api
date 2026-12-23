package com.duit.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import io.r2dbc.postgresql.codec.Json
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.asFlux
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

@Service
class ReceiptPersistenceService(
    private val extractionRepository: ReceiptExtractionRepository,
    private val itemRepository: ReceiptItemRepository,
    private val objectMapper: ObjectMapper
) {
    internal fun receiptItems(extractionId: UUID) =
        itemRepository.findByReceiptExtractionIdOrderByCreatedAtAsc(extractionId).asFlux()

    /** The day printed on the receipt, or null when it is missing or not a date. */
    internal fun receiptDate(extraction: ReceiptExtraction): LocalDate? = runCatching {
        LocalDate.parse(objectMapper.readTree(extraction.extractedData.asString()).path("date").asText().take(10))
    }.getOrNull()

    @Transactional
    suspend fun persist(
        userId: UUID,
        imageHash: String,
        extractedData: ExtractedReceiptData,
        items: List<ReceiptItemDraft>
    ): ReceiptExtraction {
        val extraction = extractionRepository.save(
            ReceiptExtraction(
                userId = userId,
                imageHash = imageHash,
                rawOcrText = "",
                extractedData = Json.of(objectMapper.writeValueAsString(extractedData)),
                confidence = extractedData.confidence,
                status = "pending"
            )
        )
        val extractionId = requireNotNull(extraction.id) { "Extraction ID null after save" }
        itemRepository.saveAll(
            items.map { item ->
                ReceiptItem(
                    receiptExtractionId = extractionId,
                    name = item.name,
                    quantity = item.quantity,
                    unitPrice = item.unitPrice,
                    lineTotal = item.lineTotal
                )
            }
        ).toList()
        return extraction
    }
}
