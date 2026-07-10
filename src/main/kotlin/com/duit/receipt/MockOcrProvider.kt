package com.duit.receipt

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class MockOcrProvider : OcrProvider {
    override val name = "mock"
    private val logger = LoggerFactory.getLogger(MockOcrProvider::class.java)

    override suspend fun performOcr(imageBytes: ByteArray, contentType: String): OcrResult {
        logger.info("Using mock OCR provider for receipt image (size {} bytes)", imageBytes.size)
        val text = """
            Drip & Brew Cafe
            Lot G-12, Sunway
            Latte RM12.00
            Iced Matcha RM14.00
            Chicken Sandwich RM18.00
            Burnt Cheesecake RM16.00
            Subtotal RM60.00
            Service Charge 10% RM6.00
            SST 6% RM3.96
            Total RM69.96
        """.trimIndent()
        return OcrResult(text = text, confidence = 0.99, provider = name)
    }
}
