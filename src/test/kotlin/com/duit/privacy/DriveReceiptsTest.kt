package com.duit.privacy

import com.duit.gmail.GmailTokenEncryptionService
import com.duit.provider.ProviderFailure
import com.duit.provider.ProviderFailureReason
import com.duit.receipt.ReceiptProcessingException
import com.duit.receipt.ReceiptService
import com.duit.transaction.TransactionResponse
import com.duit.transaction.TransactionService
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64
import java.util.UUID

class DriveReceiptsTest {
    private val user = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val receiptId = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
    private val photo = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
    private val connections = mockk<DriveConnectionRepository>()
    private val encryption = GmailTokenEncryptionService(Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }))
    private val drive = mockk<GoogleDriveClient>()
    private val receipts = mockk<ReceiptService> { every { validateReceiptImage(any(), any()) } just Runs }
    private val transactions = mockk<TransactionService>()
    private val consents = grantedConsents()
    private val service = DriveReceiptService(connections, encryption, drive, receipts, transactions, jacksonObjectMapper(), consents)

    private fun source(
        hash: String? = DriveReceiptService.sha256(photo),
        status: String = "pending",
        driveFileId: String? = null,
        transactionId: UUID? = null
    ) = DriveReceiptSource(
        imageHash = hash,
        status = status,
        extractedData = """{"merchantName":"Ikan Bakar / Pak Din","merchantCategoryHint":null,"date":"2026-12-18","currency":"MYR",
            "lineItems":[],"subtotal":null,"tax":null,"total":84.1,"paymentMethod":"cash","confidence":"high"}""",
        transactionId = transactionId,
        transactionOccurredAt = transactionId?.let { Instant.parse("2026-12-19T04:00:00Z") },
        createdAt = Instant.parse("2026-12-20T04:00:00Z"),
        driveFileId = driveFileId
    )

    private fun save() = runBlocking { service.save(user, receiptId, photo, "image/jpeg") }

    @Test
    fun `a photo that is not the scanned one is refused before Drive is touched`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source(hash = "0".repeat(64)))
        assertThrows<ReceiptProcessingException> { save() }

        every { connections.receipt(receiptId, user) } returns Mono.just(source(status = "discarded"))
        assertThrows<ReceiptProcessingException> { save() }

        every { connections.receipt(receiptId, user) } returns Mono.empty()
        assertThrows<ReceiptProcessingException> { save() }

        verify(exactly = 0) { connections.encryptedToken(any()) }
        verify(exactly = 0) { drive.refresh(any()) }
    }

    @Test
    fun `nothing is sent when Drive is off, and a saved receipt is not uploaded twice`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source())
        every { connections.encryptedToken(user) } returns Mono.empty()
        assertEquals(DriveReceiptResponse("not_connected"), save())

        every { connections.receipt(receiptId, user) } returns Mono.just(source(driveFileId = "already-1234"))
        assertEquals(DriveReceiptResponse("saved", "already-1234"), save())
        verify(exactly = 0) { drive.refresh(any()) }
    }

    @Test
    fun `a connection without permission counts as off and sends nothing`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source())
        every { connections.encryptedToken(user) } returns Mono.just(encryption.encrypt("refresh"))
        every { consents.isGranted(user, ConsentPurpose.drive_storage) } returns Mono.just(false)

        assertEquals(DriveStatusResponse(false), service.status(user).block())
        assertEquals(DriveReceiptResponse("not_connected"), save())
        verify(exactly = 0) { drive.refresh(any()) }
    }

    @Test
    fun `revoked or expired access asks the user to reconnect and forgets the token`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source())
        val stored = encryption.encrypt("refresh")
        every { connections.encryptedToken(user) } returns Mono.just(stored)
        every { drive.refresh("refresh") } returns Mono.error(DriveReconnectException())
        every { connections.delete(user, stored) } returns Mono.just(1L)

        assertEquals(DriveReceiptResponse("reconnect"), save())
        verify { connections.delete(user, stored) }
        verify(exactly = 0) { drive.folderPath(any(), any()) }
    }

    @Test
    fun `a server mistake never costs the user their connection`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source())
        every { connections.encryptedToken(user) } returns Mono.just(encryption.encrypt("refresh"))
        every { drive.refresh("refresh") } returns Mono.error(ProviderFailure(ProviderFailureReason.REAUTH_REQUIRED, 401))
        assertThrows<ProviderFailure> { save() }

        // Encrypted with another key, as after a bad deploy.
        val otherKey = GmailTokenEncryptionService(Base64.getEncoder().encodeToString(ByteArray(32) { 9 }))
        every { connections.encryptedToken(user) } returns Mono.just(otherKey.encrypt("refresh"))
        assertThrows<ProviderFailure> { save() }

        verify(exactly = 0) { connections.delete(any(), any()) }
    }

    @Test
    fun `the photo goes to Duit, Receipts, year, month with a readable safe name`() {
        every { connections.receipt(receiptId, user) } returns Mono.just(source())
        every { connections.encryptedToken(user) } returns Mono.just(encryption.encrypt("refresh"))
        every { drive.refresh("refresh") } returns Mono.just("access")
        every { drive.folderPath("access", listOf("Duit", "Receipts", "2026", "12")) } returns Mono.just("month-folder")
        every { drive.uploadFile("access", "2026-12-18 · Ikan Bakar Pak Din · RM84.10.jpg", "image/jpeg", photo, "month-folder") } returns Mono.just("photo-file-1")
        every { connections.markSaved(receiptId, user, "photo-file-1") } returns Mono.just("photo-file-1")

        assertEquals(DriveReceiptResponse("saved", "photo-file-1"), save())
    }

    @Test
    fun `a confirmed receipt is named from what the user confirmed`() {
        val transactionId = UUID.randomUUID()
        every { connections.receipt(receiptId, user) } returns Mono.just(source(transactionId = transactionId))
        coEvery { transactions.getTransactionForSourceReference(user, transactionId, any()) } returns mockk<TransactionResponse> {
            every { merchantName } returns "Pak Din"
            every { amount } returns "80.0000"
            every { currency } returns "MYR"
            every { occurredAt } returns Instant.parse("2026-11-30T17:00:00Z") // 1 Dec in Malaysia
        }
        every { connections.encryptedToken(user) } returns Mono.just(encryption.encrypt("refresh"))
        every { drive.refresh("refresh") } returns Mono.just("access")
        every { drive.folderPath("access", listOf("Duit", "Receipts", "2026", "12")) } returns Mono.just("month-folder")
        every { drive.uploadFile("access", "2026-12-01 · Pak Din · RM80.00.jpg", "image/jpeg", photo, "month-folder") } returns Mono.just("photo-file-2")
        every { connections.markSaved(receiptId, user, "photo-file-2") } returns Mono.just("photo-file-2")

        assertEquals(DriveReceiptResponse("saved", "photo-file-2"), save())
    }

    @Test
    fun `the Google calls find or make each folder, upload the bytes, and spot a revoked token`() {
        val created = mutableListOf<String>()
        val queries = mutableListOf<String>()
        var uploaded = ByteArray(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun reply(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/drive/v3/files") { exchange ->
            if (exchange.requestMethod == "GET") {
                val q = URLDecoder.decode(exchange.requestURI.rawQuery.substringAfter("q=").substringBefore("&"), Charsets.UTF_8)
                queries += q
                reply(exchange, 200, if ("name = 'Duit'" in q) """{"files":[{"id":"duit-folder-1"}]}""" else """{"files":[]}""")
            } else {
                created += exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
                reply(exchange, 200, """{"id":"receipts-folder-${created.size}"}""")
            }
        }
        server.createContext("/upload/drive/v3/files") { exchange ->
            uploaded = exchange.requestBody.readAllBytes()
            reply(exchange, 200, """{"id":"photo-file-1"}""")
        }
        var tokenStatus = 400
        server.createContext("/token") { exchange -> reply(exchange, tokenStatus, """{"error":"refused"}""") }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = GoogleDriveClient("id", "secret", "https://api.example.test/drive/callback", base, base, jacksonObjectMapper())

            assertEquals("receipts-folder-1", client.folderPath("token", listOf("Duit", "Receipts")).block())
            assertEquals(listOf(
                "name = 'Duit' and mimeType = 'application/vnd.google-apps.folder' and 'root' in parents and trashed = false",
                "name = 'Receipts' and mimeType = 'application/vnd.google-apps.folder' and 'duit-folder-1' in parents and trashed = false"
            ), queries)
            assertEquals(1, created.size)
            assertTrue("\"parents\":[\"duit-folder-1\"]" in created[0] && "\"name\":\"Receipts\"" in created[0], created[0])

            assertEquals("photo-file-1", client.uploadFile("token", "r.jpg", "image/jpeg", photo, "receipts-folder-1").block())
            val text = String(uploaded, Charsets.ISO_8859_1)
            assertTrue("Content-Type: image/jpeg\r\n\r\n${String(photo, Charsets.ISO_8859_1)}\r\n--duit-" in text)
            assertTrue("\"parents\":[\"receipts-folder-1\"]" in text)

            StepVerifier.create(client.refresh("revoked")).expectError(DriveReconnectException::class.java).verify()
            tokenStatus = 401 // invalid_client: Duit's secret, not the user's access
            StepVerifier.create(client.refresh("fine")).expectError(ProviderFailure::class.java).verify()
        } finally { server.stop(0) }
    }
}
