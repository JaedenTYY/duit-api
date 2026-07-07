package com.duit.bill

import com.duit.receipt.ocr.ExpenseOcrService
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class BillService(
    private val expenseOcrService: ExpenseOcrService,
    private val receiptToBillMapper: ReceiptToBillMapper,
    private val billPersistenceService: BillPersistenceService
) {
    private val logger = LoggerFactory.getLogger(BillService::class.java)

    suspend fun createFromReceipt(ownerUserId: UUID, imageBytes: ByteArray): BillResponse {
        val parsedReceipt = try {
            expenseOcrService.parse(imageBytes).first
        } catch (error: Exception) {
            logger.warn("Receipt OCR failed while creating a bill for user {}", ownerUserId, error)
            throw BillOcrException("The receipt image could not be read. Try a clearer image.", error)
        }

        val draft = try {
            receiptToBillMapper.map(parsedReceipt)
        } catch (error: IllegalArgumentException) {
            throw InvalidBillReceiptException(
                error.message ?: "The receipt does not contain valid bill items.",
                error
            )
        }

        return billPersistenceService.save(ownerUserId, draft)
    }
}

@Service
class BillPersistenceService(
    private val billRepository: BillRepository,
    private val billItemRepository: BillItemRepository
) {
    @Transactional
    suspend fun save(ownerUserId: UUID, draft: BillDraft): BillResponse {
        val savedBill = billRepository.save(
            Bill(
                ownerUserId = ownerUserId,
                merchantName = draft.merchantName,
                totalAmount = draft.totalAmount,
                currency = draft.currency
            )
        )
        val billId = requireNotNull(savedBill.id) { "Persisted bill must have an ID" }

        val savedItems = billItemRepository.saveAll(
            draft.items.map { item ->
                BillItem(
                    billId = billId,
                    name = item.name,
                    quantity = item.quantity,
                    unitPrice = item.unitPrice,
                    lineTotal = item.lineTotal
                )
            }
        ).toList()

        return savedBill.toResponse(savedItems)
    }
}
