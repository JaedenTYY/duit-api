package com.duit.integrity

import com.duit.bill.CreatePaymentQrProfileRequest
import com.duit.bill.BillPaidAllocationConflictException
import com.duit.bill.BillPaymentQrProfileRequest
import com.duit.bill.BillSplitService
import com.duit.bill.JoinBillRequest
import com.duit.bill.MarkPaidRequest
import com.duit.bill.SelectBillItemsRequest
import com.duit.bill.PaymentQrProfileService
import com.duit.anomaly.AnomalyConflictException
import com.duit.anomaly.AnomalyDetectionService
import com.duit.anomaly.AnomalyStatus
import com.duit.anomaly.ResolveAnomalyRequest
import com.duit.gmail.GmailConnectionService
import com.duit.gmail.GmailDisconnectRequest
import com.duit.gmail.GmailExtractionPersistenceService
import com.duit.gmail.GmailMessage
import com.duit.gmail.GmailRepository
import com.duit.gmail.ParsedEmailReceipt
import com.duit.privacy.DeletionMarkerStore
import com.duit.privacy.AccountDeletionRepository
import com.duit.receipt.ConfirmExtractionRequest
import com.duit.receipt.ExtractedReceiptData
import com.duit.receipt.ReceiptConflictException
import com.duit.receipt.ReceiptItemDraft
import com.duit.receipt.ReceiptPersistenceService
import com.duit.receipt.ReceiptService
import com.duit.statement.CategorisedStatementDraft
import com.duit.statement.ConfirmStatementRequest
import com.duit.statement.ConfirmStatementRow
import com.duit.statement.StatementDirection
import com.duit.statement.StatementDraftRow
import com.duit.statement.StatementImportService
import com.duit.statement.StatementPersistenceService
import com.duit.statement.StatementRepository
import com.duit.transaction.CreateTransactionRequest
import com.duit.transaction.ManualTransactionCommandPolicy
import com.duit.transaction.StaleTransactionException
import com.duit.transaction.TransactionService
import com.duit.transaction.UpdateTransactionRequest
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono
import java.time.Instant
import java.math.BigDecimal
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch

@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=true",
        "app.mock-ai=true",
        "app.integrity.idempotency-wait-timeout=2s"
    ]
)
class IntegrityConcurrencyIntegrationTest {
    @Autowired
    private lateinit var databaseClient: DatabaseClient

    @Autowired
    private lateinit var idempotencyService: IdempotencyService

    @Autowired
    private lateinit var idempotencyRepository: FinancialIdempotencyRepository

    @Autowired
    private lateinit var commandPolicy: ManualTransactionCommandPolicy

    @Autowired
    private lateinit var keyPolicy: IdempotencyKeyPolicy

    @Autowired
    private lateinit var transactionService: TransactionService

    @Autowired
    private lateinit var paymentQrProfileService: PaymentQrProfileService

    @Autowired
    private lateinit var billSplitService: BillSplitService

    @Autowired
    private lateinit var receiptService: ReceiptService

    @Autowired
    private lateinit var receiptPersistenceService: ReceiptPersistenceService

    @Autowired
    private lateinit var statementPersistenceService: StatementPersistenceService

    @Autowired
    private lateinit var statementRepository: StatementRepository

    @Autowired
    private lateinit var statementImportService: StatementImportService

    @Autowired
    private lateinit var gmailRepository: GmailRepository

    @Autowired
    private lateinit var gmailPersistenceService: GmailExtractionPersistenceService

    @Autowired
    private lateinit var gmailConnectionService: GmailConnectionService

    @Autowired
    private lateinit var anomalyDetectionService: AnomalyDetectionService

    @Autowired
    private lateinit var accountDeletionRepository: AccountDeletionRepository

    @Autowired
    private lateinit var transactionalOperator: TransactionalOperator

    @MockkBean
    private lateinit var deletionMarkerStore: DeletionMarkerStore

    @BeforeEach
    fun reset() = runBlocking {
        every { deletionMarkerStore.isMarked(any()) } returns Mono.just(false)
        databaseClient.sql("TRUNCATE users CASCADE").fetch().rowsUpdated().awaitSingle()
        databaseClient.sql(
            """
            INSERT INTO users(id,email,password_hash,full_name) VALUES
              ('$USER_A','a@example.test','hash','User A'),
              ('$USER_B','b@example.test','hash','User B')
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        Unit
    }

    @Test
    fun `concurrent same key creates one effect and replays one exact response`() = runBlocking {
        val gate = CountDownLatch(1)
        val responses = coroutineScope {
            List(2) {
                async(Dispatchers.Default) {
                    gate.await()
                    idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
                }
            }.also { gate.countDown() }.awaitAll()
        }

        assertEquals(responses.first(), responses.last())
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM financial_idempotency_records WHERE user_id = '$USER_A'"))
        assertEquals(64, text("SELECT key_hash FROM financial_idempotency_records WHERE user_id = '$USER_A'").length)
        assertNotEquals(OPERATION_KEY, text("SELECT key_hash FROM financial_idempotency_records WHERE user_id = '$USER_A'"))

        val replay = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        assertEquals(responses.first(), replay)
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
    }

    @Test
    fun `key scope conflicts safely and distinct keys preserve intentional identical expenses`() = runBlocking {
        idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())

        assertThrows(IdempotencyConflictException::class.java) {
            runBlocking {
                idempotencyService.createTransaction(
                    USER_A_UUID,
                    OPERATION_KEY,
                    request(amount = "13.0000")
                )
            }
        }

        val otherUser = idempotencyService.createTransaction(USER_B_UUID, OPERATION_KEY, request())
        val intentionalDuplicate = idempotencyService.createTransaction(
            USER_A_UUID,
            "22222222-2222-4222-8222-222222222222",
            request()
        )
        assertNotEquals(otherUser.id, intentionalDuplicate.id)
        assertEquals(2L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_B'"))
    }

    @Test
    fun `expired key is reclaimable before cleanup`() = runBlocking {
        val first = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        databaseClient.sql(
            "UPDATE financial_idempotency_records SET expires_at = NOW() - INTERVAL '1 second' WHERE user_id = :userId"
        ).bind("userId", USER_A_UUID).fetch().rowsUpdated().awaitSingle()

        val reclaimed = idempotencyService.createTransaction(
            USER_A_UUID,
            OPERATION_KEY,
            request(amount = "13.0000")
        )

        assertNotEquals(first.id, reclaimed.id)
        assertEquals(2L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM financial_idempotency_records WHERE user_id = '$USER_A'"))
    }

    @Test
    fun `same key is operation scoped and a live owner times out boundedly`() = runBlocking {
        val otherOperation = idempotencyRepository.claimOrReclaim(
            USER_A_UUID,
            "transaction.preview.v1",
            sha256(OPERATION_KEY),
            "f".repeat(64),
            Instant.now().plus(Duration.ofHours(24))
        )
        assertEquals("in_progress", otherOperation?.state)

        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.autoCommit = false
            connection.prepareStatement(
                """
                INSERT INTO financial_idempotency_records(
                  user_id,operation,key_hash,request_hash,state,expires_at
                ) VALUES (?,'transaction.create.v1',?,?,'in_progress',NOW() + INTERVAL '24 hours')
                """.trimIndent()
            ).use { statement ->
                statement.setObject(1, USER_A_UUID)
                statement.setString(2, sha256("locked-key"))
                statement.setString(3, "e".repeat(64))
                statement.executeUpdate()
            }
            try {
                assertThrows(IdempotencyInProgressException::class.java) {
                    runBlocking {
                        idempotencyService.createTransaction(USER_A_UUID, "locked-key", request())
                    }
                }
            } finally {
                connection.rollback()
            }
        }
        assertEquals(0L, scalar("SELECT count(*) FROM financial_idempotency_records WHERE key_hash = '${sha256("locked-key")}'"))
    }

    @Test
    fun `idempotency claim restores transaction lock timeout before normal work`() = runBlocking {
        val observed = transactionalOperator.transactional(
            mono {
                val previous = idempotencyRepository.currentLockTimeout()
                val command = commandPolicy.normalize(request())
                val claim = idempotencyRepository.claimOrReclaimWithBoundedWait(
                    timeout = "25ms",
                    userId = USER_A_UUID,
                    operation = ManualTransactionCommandPolicy.OPERATION,
                    keyHash = keyPolicy.keyHash("reset-key"),
                    requestHash = commandPolicy.requestHash(command),
                    expiresAt = Instant.now().plus(Duration.ofHours(24))
                )
                assertEquals("in_progress", claim?.state)
                previous to idempotencyRepository.currentLockTimeout()
            }
        ).awaitSingle()

        assertEquals(observed.first, observed.second)
        assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
    }

    @Test
    fun `downstream anomaly lock is not reported as idempotency in progress`() = runBlocking {
        databaseClient.sql(
            "INSERT INTO anomaly_models(user_id,state) VALUES ('$USER_A', CAST('{}' AS JSONB))"
        ).fetch().rowsUpdated().awaitSingle()

        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT user_id FROM anomaly_models WHERE user_id = '$USER_A' FOR UPDATE")
                    .use { assertTrue(it.next()) }
            }

            val creation = async(Dispatchers.Default) {
                runCatching {
                    idempotencyService.createTransaction(USER_A_UUID, "anomaly-lock-key", request())
                }
            }
            delay(2_500)
            assertFalse(creation.isCompleted)

            connection.commit()
            val result = creation.await()
            assertTrue(result.isSuccess)
            assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
            assertEquals(
                "completed",
                text(
                    "SELECT state FROM financial_idempotency_records WHERE key_hash = '${sha256("anomaly-lock-key")}'"
                )
            )
        }
    }

    @Test
    fun `downstream database failure rolls back idempotency claim and permits retry`() = runBlocking {
        val command = commandPolicy.normalize(request())
        val operationKey = "rollback-key"
        assertThrows(DataIntegrityViolationException::class.java) {
            runBlocking {
                transactionalOperator.transactional(
                    mono {
                        val claim = idempotencyRepository.claimOrReclaimWithBoundedWait(
                            timeout = "25ms",
                            userId = USER_A_UUID,
                            operation = ManualTransactionCommandPolicy.OPERATION,
                            keyHash = keyPolicy.keyHash(operationKey),
                            requestHash = commandPolicy.requestHash(command),
                            expiresAt = Instant.now().plus(Duration.ofHours(24))
                        )
                        assertEquals("in_progress", claim?.state)
                        databaseClient.sql(
                            """
                            INSERT INTO transactions(
                              id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at
                            ) VALUES (
                              :id,:userId,1.0000,'MYR',1.0000,1.000000,'manual','2026-08-11T00:00:00Z'
                            )
                            """.trimIndent()
                        )
                            .bind("id", UUID.randomUUID())
                            .bind("userId", UUID.randomUUID())
                            .fetch()
                            .rowsUpdated()
                            .awaitSingle()
                    }
                ).awaitSingle()
            }
        }

        assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
        assertEquals(
            0L,
            scalar(
                "SELECT count(*) FROM financial_idempotency_records WHERE key_hash = '${sha256(operationKey)}'"
            )
        )

        idempotencyService.createTransaction(USER_A_UUID, operationKey, request())
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
        assertEquals(
            "completed",
            text("SELECT state FROM financial_idempotency_records WHERE key_hash = '${sha256(operationKey)}'")
        )
    }

    @Test
    fun `concurrent patch uses version CAS and occurredAt cascades to anomaly result`() = runBlocking {
        val created = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        val oldOccurredAt = created.occurredAt
        assertEquals(1L, scalar("SELECT count(*) FROM anomaly_transaction_scores WHERE transaction_id = '${created.id}'"))
        val gate = CountDownLatch(1)
        val outcomes = coroutineScope {
            listOf("13.0000", "14.0000").map { amount ->
                async(Dispatchers.Default) {
                    gate.await()
                    runCatching {
                        transactionService.updateTransaction(
                            USER_A_UUID,
                            created.id,
                            UpdateTransactionRequest(
                                expectedVersion = created.version,
                                amount = amount,
                                occurredAt = Instant.parse("2026-08-12T00:00:00Z")
                            )
                        )
                    }
                }
            }.also { gate.countDown() }.awaitAll()
        }

        assertEquals(1, outcomes.count { it.isSuccess })
        assertTrue(outcomes.single { it.isFailure }.exceptionOrNull() is StaleTransactionException)
        val winner = outcomes.single { it.isSuccess }.getOrThrow()
        assertEquals(1L, winner.version)
        assertNotEquals(oldOccurredAt, winner.occurredAt)
        assertEquals(
            winner.occurredAt,
            instant("SELECT transaction_occurred_at FROM anomaly_transaction_scores WHERE transaction_id = '${created.id}'")
        )
    }

    @Test
    fun `delete is idempotent and a stale delete cannot remove the winner`() = runBlocking {
        val created = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        val updated = transactionService.updateTransaction(
            USER_A_UUID,
            created.id,
            UpdateTransactionRequest(expectedVersion = created.version, description = "winner")
        )

        assertThrows(StaleTransactionException::class.java) {
            runBlocking { transactionService.deleteTransaction(USER_A_UUID, created.id, created.version) }
        }
        transactionService.deleteTransaction(USER_A_UUID, created.id, updated.version)
        transactionService.deleteTransaction(USER_A_UUID, created.id, updated.version)
        transactionService.deleteTransaction(USER_B_UUID, created.id, updated.version)
        assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE id = '${created.id}'"))
        assertEquals(0L, scalar("SELECT count(*) FROM anomaly_transaction_scores WHERE transaction_id = '${created.id}'"))
    }

    @Test
    fun `source provenance follows occurredAt and becomes terminal before transaction deletion`() = runBlocking {
        val receiptTx = idempotencyService.createTransaction(USER_A_UUID, "source-receipt", request())
        val statementTx = idempotencyService.createTransaction(USER_A_UUID, "source-statement", request())
        val gmailTx = idempotencyService.createTransaction(USER_A_UUID, "source-gmail", request())
        val receiptId = UUID.randomUUID()
        val uploadId = UUID.randomUUID()
        val rowId = UUID.randomUUID()
        val emailId = UUID.randomUUID()
        databaseClient.sql(
            """
            UPDATE transactions SET source = 'receipt' WHERE id = '${receiptTx.id}';
            UPDATE transactions SET source = 'statement' WHERE id = '${statementTx.id}';
            UPDATE transactions SET source = 'gmail' WHERE id = '${gmailTx.id}';
            INSERT INTO receipt_extractions(
              id,user_id,image_hash,transaction_id,transaction_occurred_at,
              raw_ocr_text,extracted_data,confidence,status
            ) VALUES (
              '$receiptId','$USER_A',repeat('f',64),'${receiptTx.id}','${receiptTx.occurredAt}',
              '','{}','high','confirmed'
            );
            INSERT INTO receipt_items(
              receipt_extraction_id,transaction_id,transaction_occurred_at,name,quantity,unit_price,line_total
            ) VALUES ('$receiptId','${receiptTx.id}','${receiptTx.occurredAt}','Item',1,10,10);
            INSERT INTO statement_uploads(id,user_id,file_name,file_hash)
            VALUES ('$uploadId','$USER_A','source.pdf',repeat('1',64));
            INSERT INTO statement_rows(
              id,upload_id,user_id,source_row_index,row_hash,occurred_at,description,merchant_name,
              amount,currency,direction,status,transaction_id,transaction_occurred_at
            ) VALUES (
              '$rowId','$uploadId','$USER_A',0,repeat('2',64),'${statementTx.occurredAt}',
              'row','merchant',12,'MYR','debit','imported','${statementTx.id}','${statementTx.occurredAt}'
            );
            INSERT INTO email_extractions(
              id,user_id,gmail_message_id,sender,subject,received_at,merchant_name,amount,currency,
              occurred_at,status,transaction_id,transaction_occurred_at
            ) VALUES (
              '$emailId','$USER_A','source-message','sender','subject','${gmailTx.occurredAt}',
              'merchant',12,'MYR','${gmailTx.occurredAt}','confirmed','${gmailTx.id}','${gmailTx.occurredAt}'
            );
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        val nextTime = Instant.parse("2026-08-13T00:00:00Z")

        val receiptUpdated = transactionService.updateTransaction(
            USER_A_UUID,
            receiptTx.id,
            UpdateTransactionRequest(expectedVersion = 0, occurredAt = nextTime)
        )
        val statementUpdated = transactionService.updateTransaction(
            USER_A_UUID,
            statementTx.id,
            UpdateTransactionRequest(expectedVersion = 0, occurredAt = nextTime)
        )
        val gmailUpdated = transactionService.updateTransaction(
            USER_A_UUID,
            gmailTx.id,
            UpdateTransactionRequest(expectedVersion = 0, occurredAt = nextTime)
        )
        assertEquals(nextTime, instant("SELECT transaction_occurred_at FROM receipt_extractions WHERE id = '$receiptId'"))
        assertEquals(nextTime, instant("SELECT transaction_occurred_at FROM receipt_items WHERE receipt_extraction_id = '$receiptId'"))
        assertEquals(nextTime, instant("SELECT transaction_occurred_at FROM statement_rows WHERE id = '$rowId'"))
        assertEquals(nextTime, instant("SELECT transaction_occurred_at FROM email_extractions WHERE id = '$emailId'"))

        transactionService.deleteTransaction(USER_A_UUID, receiptTx.id, receiptUpdated.version)
        transactionService.deleteTransaction(USER_A_UUID, statementTx.id, statementUpdated.version)
        transactionService.deleteTransaction(USER_A_UUID, gmailTx.id, gmailUpdated.version)
        assertEquals("transaction_deleted", text("SELECT status FROM receipt_extractions WHERE id = '$receiptId'"))
        assertEquals("transaction_deleted", text("SELECT status FROM statement_rows WHERE id = '$rowId'"))
        assertEquals("transaction_deleted", text("SELECT status FROM email_extractions WHERE id = '$emailId'"))
        assertEquals(0L, scalar("SELECT count(transaction_id) FROM receipt_extractions WHERE id = '$receiptId'"))
        assertEquals(0L, scalar("SELECT count(transaction_id) FROM statement_rows WHERE id = '$rowId'"))
        assertEquals(0L, scalar("SELECT count(transaction_id) FROM email_extractions WHERE id = '$emailId'"))
        assertEquals(1L, scalar("SELECT count(*) FROM gmail_source_tombstones WHERE gmail_message_id = 'source-message'"))
    }

    @Test
    fun `concurrent patch and delete have one serialized winner`() = runBlocking {
        val created = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        val gate = CountDownLatch(1)
        val patch = async(Dispatchers.Default) {
            gate.await()
            runCatching {
                transactionService.updateTransaction(
                    USER_A_UUID,
                    created.id,
                    UpdateTransactionRequest(expectedVersion = created.version, description = "patched")
                )
            }
        }
        val delete = async(Dispatchers.Default) {
            gate.await()
            runCatching {
                transactionService.deleteTransaction(USER_A_UUID, created.id, created.version)
            }
        }
        gate.countDown()
        val patchResult = patch.await()
        val deleteResult = delete.await()

        assertEquals(1, listOf(patchResult, deleteResult).count { it.isSuccess })
        assertTrue(listOf(patchResult, deleteResult).single { it.isFailure }.exceptionOrNull() is RuntimeException)
        assertTrue(scalar("SELECT count(*) FROM transactions WHERE id = '${created.id}'") in 0L..1L)
    }

    @Test
    fun `PostgreSQL rejects cross bill claims and cross owner payment profiles`() = runBlocking {
        seedTwoBills()
        val transaction = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())

        assertThrows(DataIntegrityViolationException::class.java) {
            databaseClient.sql(
                """
                INSERT INTO bill_item_claims(bill_id,participant_id,bill_item_id,allocated_amount)
                VALUES ('$BILL_A','$PARTICIPANT_A','$ITEM_B',1.0000)
                """.trimIndent()
            ).fetch().rowsUpdated().block()
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            databaseClient.sql(
                "UPDATE bills SET payment_qr_profile_id = '$PROFILE_B' WHERE id = '$BILL_A'"
            ).fetch().rowsUpdated().block()
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            databaseClient.sql(
                """
                INSERT INTO receipt_extractions(
                  user_id,transaction_id,transaction_occurred_at,raw_ocr_text,extracted_data,confidence,status
                ) VALUES (
                  '$USER_B','${transaction.id}','${transaction.occurredAt}','','{}','high','confirmed'
                )
                """.trimIndent()
            ).fetch().rowsUpdated().block()
        }
    }

    @Test
    fun `concurrent make default operations leave exactly one default profile`() = runBlocking {
        val gate = CountDownLatch(1)
        coroutineScope {
            listOf("First", "Second").map { displayName ->
                async(Dispatchers.Default) {
                    gate.await()
                    paymentQrProfileService.createProfile(
                        USER_A_UUID,
                        CreatePaymentQrProfileRequest(
                            provider = "bank",
                            displayName = displayName,
                            qrImageUrl = "https://example.test/$displayName.png",
                            qrPayload = null,
                            isDefault = true
                        )
                    )
                }
            }.also { gate.countDown() }.awaitAll()
        }

        assertEquals(2L, scalar("SELECT count(*) FROM payment_qr_profiles WHERE user_id = '$USER_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM payment_qr_profiles WHERE user_id = '$USER_A' AND is_default"))
    }

    @Test
    fun `concurrent same-key guest joins create one participant and replay the token`() = runBlocking {
        seedSplitBill("join-retry", listOf(ITEM_A to "10.0000"))
        val gate = CountDownLatch(1)
        val responses = coroutineScope {
            List(2) {
                async(Dispatchers.Default) {
                    gate.await()
                    billSplitService.joinGuestBill(
                        "join-retry",
                        JoinBillRequest("  Same Guest  "),
                        "guest-join-key"
                    )
                }
            }.also { gate.countDown() }.awaitAll()
        }

        assertEquals(responses.first().participantToken, responses.last().participantToken)
        assertEquals(1L, scalar("SELECT count(*) FROM bill_participants WHERE bill_id = '$BILL_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM bill_participants WHERE bill_id = '$BILL_A' AND join_key_hash IS NOT NULL"))
        assertEquals(64, text("SELECT join_key_hash FROM bill_participants WHERE bill_id = '$BILL_A'").length)
        assertNotEquals("guest-join-key", text("SELECT join_key_hash FROM bill_participants WHERE bill_id = '$BILL_A'"))
        assertEquals(1L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
    }

    @Test
    fun `join idempotency hashes require all-or-nothing valid hash pairs`() = runBlocking {
        seedSplitBill("join-hash-check", listOf(ITEM_A to "1.0000"))
        val validKey = "a".repeat(64)
        val validRequest = "b".repeat(64)
        val malformed = "g".repeat(64)

        insertParticipantWithJoinHashes(PARTICIPANT_A, "null-null", null, null)
        insertParticipantWithJoinHashes(PARTICIPANT_B, "valid-valid", validKey, validRequest)

        assertEquals(2L, scalar("SELECT count(*) FROM bill_participants WHERE bill_id = '$BILL_A'"))
        assertThrows(DataIntegrityViolationException::class.java) {
            runBlocking { insertParticipantWithJoinHashes(PARTICIPANT_C, "valid-null", validKey.replaceFirst('a', 'c'), null) }
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            runBlocking { insertParticipantWithJoinHashes(PARTICIPANT_D, "null-valid", null, validRequest.replaceFirst('b', 'c')) }
        }
        assertThrows(DataIntegrityViolationException::class.java) {
            runBlocking { insertParticipantWithJoinHashes(PARTICIPANT_E, "malformed", malformed, validRequest.replaceFirst('b', 'd')) }
        }
    }

    @Test
    fun `different guest join keys permit intentional duplicate display names`() = runBlocking {
        seedSplitBill("join-intentional", listOf(ITEM_A to "10.0000"))

        val first = billSplitService.joinGuestBill(
            "join-intentional",
            JoinBillRequest("Same Name"),
            "guest-join-key-1"
        )
        val second = billSplitService.joinGuestBill(
            "join-intentional",
            JoinBillRequest("Same Name"),
            "guest-join-key-2"
        )

        assertNotEquals(first.participantToken, second.participantToken)
        assertEquals(2L, scalar("SELECT count(*) FROM bill_participants WHERE bill_id = '$BILL_A'"))
        assertEquals(2L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
    }

    @Test
    fun `selection stale replay is accepted only for the same complete item set`() = runBlocking {
        seedSplitBill("selection-replay", listOf(ITEM_A to "10.0000"))
        val joined = billSplitService.joinGuestBill(
            "selection-replay",
            JoinBillRequest("Participant"),
            "selection-join-key"
        )

        val selected = billSplitService.selectGuestItems(
            "selection-replay",
            SelectBillItemsRequest(
                participantToken = joined.participantToken,
                itemIds = listOf(UUID.fromString(ITEM_A)),
                expectedAllocationVersion = joined.summary.allocationVersion
            )
        )
        assertEquals(2L, selected.allocationVersion)

        val replay = billSplitService.selectGuestItems(
            "selection-replay",
            SelectBillItemsRequest(
                participantToken = joined.participantToken,
                itemIds = listOf(UUID.fromString(ITEM_A)),
                expectedAllocationVersion = joined.summary.allocationVersion
            )
        )
        assertEquals(selected, replay)
        assertEquals(2L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))

        assertThrows(com.duit.bill.StaleBillException::class.java) {
            runBlocking {
                billSplitService.selectGuestItems(
                    "selection-replay",
                    SelectBillItemsRequest(
                        participantToken = joined.participantToken,
                        itemIds = emptyList(),
                        expectedAllocationVersion = joined.summary.allocationVersion
                    )
                )
            }
        }
    }

    @Test
    fun `paid participant allocation is frozen while unrelated unpaid allocation can proceed`() = runBlocking {
        seedSplitBill("paid-freeze", listOf(ITEM_A to "10.0000", ITEM_B to "10.0000"))
        val first = billSplitService.joinGuestBill(
            "paid-freeze",
            JoinBillRequest("Paid Participant"),
            "paid-join-key"
        )
        val firstSelection = billSplitService.selectGuestItems(
            "paid-freeze",
            SelectBillItemsRequest(
                participantToken = first.participantToken,
                itemIds = listOf(UUID.fromString(ITEM_A)),
                expectedAllocationVersion = first.summary.allocationVersion
            )
        )
        val firstId = uuid("SELECT id FROM bill_participants WHERE participant_token = '${first.participantToken}'")
        val paid = billSplitService.markPaid(
            USER_A_UUID,
            UUID.fromString(BILL_A),
            com.duit.bill.MarkPaidRequest(
                participantId = firstId,
                isPaid = true,
                expectedAllocationVersion = firstSelection.allocationVersion
            )
        )
        assertTrue(paid.isPaid)
        assertEquals("10.0000", paid.paidAmount)
        assertNotNull(paid.paidAt)
        assertEquals(paid.allocationVersion, paid.paidAllocationVersion)

        val second = billSplitService.joinGuestBill(
            "paid-freeze",
            JoinBillRequest("Unpaid Participant"),
            "unpaid-join-key"
        )
        val unaffected = billSplitService.selectGuestItems(
            "paid-freeze",
            SelectBillItemsRequest(
                participantToken = second.participantToken,
                itemIds = listOf(UUID.fromString(ITEM_B)),
                expectedAllocationVersion = second.summary.allocationVersion
            )
        )
        assertEquals("10.0000", unaffected.totalOwed)
        assertEquals(5L, unaffected.allocationVersion)

        assertThrows(BillPaidAllocationConflictException::class.java) {
            runBlocking {
                billSplitService.selectGuestItems(
                    "paid-freeze",
                    SelectBillItemsRequest(
                        participantToken = second.participantToken,
                        itemIds = listOf(UUID.fromString(ITEM_A), UUID.fromString(ITEM_B)),
                        expectedAllocationVersion = unaffected.allocationVersion
                    )
                )
            }
        }
        assertEquals(1L, scalar("SELECT count(*) FROM bill_item_claims WHERE bill_item_id = '$ITEM_A'"))
        assertEquals("10.0000", text("SELECT total_owed::text FROM bill_participants WHERE id = '$firstId'"))
    }

    @Test
    fun `legacy read projects authoritative allocation and mark paid upgrades before settlement`() = runBlocking {
        seedLegacyOldRoundedBill("legacy-paid")

        val read = billSplitService.getOwnerBill(USER_A_UUID, UUID.fromString(BILL_A))
        val participantTotals = read.participants.sortedBy { it.joinedAt }.map { it.totalOwed }
        assertEquals(listOf("3.3400", "3.3300", "3.3300"), participantTotals)
        assertEquals("0.0000", read.unallocatedTotal)
        assertEquals(BigDecimal("10.0000"), participantTotals.sumDecimal())
        assertEquals(0L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
        assertEquals(
            listOf("3.3300", "3.3300", "3.3300"),
            texts("SELECT total_owed::text FROM bill_participants WHERE bill_id = '$BILL_A' ORDER BY joined_at")
        )

        val paid = billSplitService.markPaid(
            USER_A_UUID,
            UUID.fromString(BILL_A),
            MarkPaidRequest(UUID.fromString(PARTICIPANT_A), true, 0)
        )

        assertEquals(1L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
        assertEquals(listOf("3.3400", "3.3300", "3.3300"), legacyClaimAllocations())
        assertEquals(
            listOf("3.3400", "3.3300", "3.3300"),
            texts("SELECT total_owed::text FROM bill_participants WHERE bill_id = '$BILL_A' ORDER BY joined_at")
        )
        assertTrue(paid.isPaid)
        assertEquals("3.3400", paid.paidAmount)
        assertEquals(1L, paid.paidAllocationVersion)
        assertEquals("3.3400", text("SELECT paid_amount::text FROM bill_participants WHERE id = '$PARTICIPANT_A'"))
        assertEquals(1L, scalar("SELECT paid_allocation_version FROM bill_participants WHERE id = '$PARTICIPANT_A'"))
    }

    @Test
    fun `legacy guest join upgrades existing unpaid allocations once`() = runBlocking {
        seedLegacyOldRoundedBill("legacy-join")

        val joined = billSplitService.joinGuestBill(
            "legacy-join",
            JoinBillRequest("New Guest"),
            "legacy-join-key"
        )

        assertEquals(1L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
        assertEquals(4L, scalar("SELECT count(*) FROM bill_participants WHERE bill_id = '$BILL_A'"))
        assertEquals(listOf("3.3400", "3.3300", "3.3300"), legacyClaimAllocations())
        assertEquals(
            listOf("3.3400", "3.3300", "3.3300", "0.0000"),
            texts("SELECT total_owed::text FROM bill_participants WHERE bill_id = '$BILL_A' ORDER BY joined_at")
        )
        assertEquals("0.0000", joined.summary.totalOwed)
    }

    @Test
    fun `legacy QR assignment upgrades allocations once while same-profile replay is a no-op`() = runBlocking {
        seedLegacyOldRoundedBill("legacy-qr")
        seedOwnerProfiles()
        databaseClient.sql("UPDATE bills SET payment_qr_profile_id = '$PROFILE_A' WHERE id = '$BILL_A'")
            .fetch().rowsUpdated().awaitSingle()

        val replay = billSplitService.setPaymentQrProfile(
            USER_A_UUID,
            UUID.fromString(BILL_A),
            BillPaymentQrProfileRequest(UUID.fromString(PROFILE_A), 0)
        )
        assertEquals(0L, replay.allocationVersion)
        assertEquals(0L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
        assertEquals(
            listOf("3.3300", "3.3300", "3.3300"),
            texts("SELECT total_owed::text FROM bill_participants WHERE bill_id = '$BILL_A' ORDER BY joined_at")
        )

        val changed = billSplitService.setPaymentQrProfile(
            USER_A_UUID,
            UUID.fromString(BILL_A),
            BillPaymentQrProfileRequest(UUID.fromString(PROFILE_B), 0)
        )
        assertEquals(1L, changed.allocationVersion)
        assertEquals(PROFILE_B, text("SELECT payment_qr_profile_id::text FROM bills WHERE id = '$BILL_A'"))
        assertEquals(listOf("3.3400", "3.3300", "3.3300"), legacyClaimAllocations())
        assertEquals(BigDecimal("10.0000"), changed.participants.map { it.totalOwed }.sumDecimal())
    }

    @Test
    fun `legacy same selection upgrades allocation and stale same-selection retry replays current state`() = runBlocking {
        seedLegacyOldRoundedBill("legacy-selection")

        val upgraded = billSplitService.selectGuestItems(
            "legacy-selection",
            SelectBillItemsRequest(
                participantToken = "legacy-token-a",
                itemIds = listOf(UUID.fromString(ITEM_A)),
                expectedAllocationVersion = 0
            )
        )

        assertEquals(1L, upgraded.allocationVersion)
        assertEquals("3.3400", upgraded.totalOwed)
        assertEquals(listOf("3.3400", "3.3300", "3.3300"), legacyClaimAllocations())
        assertEquals(1L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))

        val replay = billSplitService.selectGuestItems(
            "legacy-selection",
            SelectBillItemsRequest(
                participantToken = "legacy-token-a",
                itemIds = listOf(UUID.fromString(ITEM_A)),
                expectedAllocationVersion = 0
            )
        )

        assertEquals(1L, replay.allocationVersion)
        assertEquals(upgraded, replay)
        assertEquals(1L, scalar("SELECT allocation_version FROM bills WHERE id = '$BILL_A'"))
    }

    @Test
    fun `receipt confirmation is replayable and same image owns at most one financial event`() = runBlocking {
        val sameExtraction = UUID.randomUUID()
        insertReceiptExtraction(sameExtraction, "a".repeat(64))
        val request = confirmReceipt(sameExtraction)
        val gate = CountDownLatch(1)
        val responses = coroutineScope {
            List(2) {
                async(Dispatchers.Default) {
                    gate.await()
                    receiptService.confirmExtraction(USER_A_UUID, request)
                }
            }.also { gate.countDown() }.awaitAll()
        }
        assertEquals(responses.first().id, responses.last().id)
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE source = 'receipt'"))

        databaseClient.sql("TRUNCATE receipt_extractions, transactions CASCADE")
            .fetch().rowsUpdated().awaitSingle()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        insertReceiptExtraction(first, "b".repeat(64))
        insertReceiptExtraction(second, "b".repeat(64))
        val secondGate = CountDownLatch(1)
        val outcomes = coroutineScope {
            listOf(first, second).map { extractionId ->
                async(Dispatchers.Default) {
                    secondGate.await()
                    runCatching {
                        receiptService.confirmExtraction(USER_A_UUID, confirmReceipt(extractionId))
                    }
                }
            }.also { secondGate.countDown() }.awaitAll()
        }
        assertEquals(1, outcomes.count { it.isSuccess })
        assertTrue(outcomes.single { it.isFailure }.exceptionOrNull() is ReceiptConflictException)
        assertEquals(1L, scalar("SELECT count(*) FROM transactions WHERE source = 'receipt'"))
        assertEquals(1L, scalar("SELECT count(*) FROM receipt_extractions WHERE status = 'confirmed'"))
    }

    @Test
    fun `receipt confirmation transaction write failure leaves no terminal receipt state or item links`() = runBlocking {
        val extractionId = UUID.randomUUID()
        insertReceiptExtraction(extractionId, "f".repeat(64))
        databaseClient.sql(
            """
            CREATE FUNCTION fail_receipt_transaction_insert() RETURNS trigger LANGUAGE plpgsql AS
            'BEGIN IF NEW.source = ''receipt'' AND NEW.description = ''fail-receipt-ledger'' THEN RAISE EXCEPTION ''injected receipt ledger failure''; END IF; RETURN NEW; END';
            CREATE TRIGGER fail_receipt_transaction_insert
              BEFORE INSERT ON transactions
              FOR EACH ROW EXECUTE FUNCTION fail_receipt_transaction_insert()
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        try {
            assertThrows(RuntimeException::class.java) {
                runBlocking {
                    receiptService.confirmExtraction(
                        USER_A_UUID,
                        confirmReceipt(extractionId).copy(description = "fail-receipt-ledger")
                    )
                }
            }

            assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE source = 'receipt'"))
            assertEquals("pending", text("SELECT status FROM receipt_extractions WHERE id = '$extractionId'"))
            assertEquals(0L, scalar("SELECT count(*) FROM receipt_items WHERE receipt_extraction_id = '$extractionId'"))
            assertEquals(
                0L,
                scalar("SELECT count(*) FROM receipt_extractions WHERE id = '$extractionId' AND transaction_id IS NOT NULL")
            )
        } finally {
            databaseClient.sql("DROP TRIGGER IF EXISTS fail_receipt_transaction_insert ON transactions")
                .fetch().rowsUpdated().awaitSingle()
            databaseClient.sql("DROP FUNCTION IF EXISTS fail_receipt_transaction_insert()")
                .fetch().rowsUpdated().awaitSingle()
        }
    }

    @Test
    fun `receipt extraction and items roll back as one persistence unit`() = runBlocking {
        databaseClient.sql(
            """
            CREATE FUNCTION fail_integrity_receipt_item() RETURNS trigger LANGUAGE plpgsql AS
            'BEGIN RAISE EXCEPTION ''injected receipt item failure''; END';
            CREATE TRIGGER fail_integrity_receipt_item
              BEFORE INSERT ON receipt_items
              FOR EACH ROW EXECUTE FUNCTION fail_integrity_receipt_item()
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        try {
            assertThrows(RuntimeException::class.java) {
                runBlocking {
                    receiptPersistenceService.persist(
                        USER_A_UUID,
                        "c".repeat(64),
                        ExtractedReceiptData(
                            merchantName = null,
                            merchantCategoryHint = null,
                            date = null,
                            currency = "MYR",
                            lineItems = emptyList(),
                            subtotal = BigDecimal("1.0000"),
                            tax = null,
                            total = BigDecimal("1.0000"),
                            paymentMethod = "unknown",
                            confidence = "high"
                        ),
                        listOf(
                            ReceiptItemDraft(
                                "Item",
                                BigDecimal("1.0000"),
                                BigDecimal("1.0000"),
                                BigDecimal("1.0000")
                            )
                        )
                    )
                }
            }
            assertEquals(0L, scalar("SELECT count(*) FROM receipt_extractions"))
            assertEquals(0L, scalar("SELECT count(*) FROM receipt_items"))
        } finally {
            databaseClient.sql("DROP TRIGGER IF EXISTS fail_integrity_receipt_item ON receipt_items")
                .fetch().rowsUpdated().awaitSingle()
            databaseClient.sql("DROP FUNCTION IF EXISTS fail_integrity_receipt_item()")
                .fetch().rowsUpdated().awaitSingle()
        }
    }

    @Test
    fun `statement occurrence identity preserves identical rows and concurrent confirm is effectively once`() = runBlocking {
        val draft = StatementDraftRow(
            occurredAt = Instant.parse("2026-08-10T00:00:00Z"),
            description = "identical row",
            merchantName = "Same Merchant",
            amount = BigDecimal("10.0000"),
            currency = "MYR",
            direction = StatementDirection.debit
        )
        val rows = listOf(0, 1).map { index ->
            CategorisedStatementDraft(draft, "d".repeat(64), null, null, index)
        }
        val upload = statementPersistenceService.saveDraft(
            USER_A_UUID,
            "statement.pdf",
            "e".repeat(64),
            rows
        ).awaitSingle()
        val replay = statementPersistenceService.saveDraft(
            USER_A_UUID,
            "renamed.pdf",
            "e".repeat(64),
            rows
        ).awaitSingle()
        assertEquals(upload.id, replay.id)
        val persistedRows = statementRepository.findRows(upload.id).collectList().awaitSingle()
        assertEquals(listOf(0, 1), persistedRows.map { it.sourceRowIndex })
        assertEquals(2, persistedRows.size)

        val confirm = ConfirmStatementRequest(persistedRows.map { ConfirmStatementRow(it.id) })
        val gate = CountDownLatch(1)
        val responses = coroutineScope {
            List(2) {
                async(Dispatchers.Default) {
                    gate.await()
                    statementImportService.confirm(USER_A_UUID, upload.id, confirm).awaitSingle()
                }
            }.also { gate.countDown() }.awaitAll()
        }
        assertEquals(responses.first().transactionIds, responses.last().transactionIds)
        assertEquals(2L, scalar("SELECT count(*) FROM transactions WHERE source = 'statement'"))
        assertEquals(2L, scalar("SELECT count(*) FROM statement_rows WHERE status = 'imported'"))
    }

    @Test
    fun `statement failure on a later row rolls back the whole requested batch`() = runBlocking {
        val uploadId = UUID.randomUUID()
        databaseClient.sql(
            """
            INSERT INTO statement_uploads(id,user_id,file_name,file_hash)
            VALUES ('$uploadId','$USER_A','rollback.pdf',repeat('7',64));
            INSERT INTO statement_rows(
              upload_id,user_id,source_row_index,row_hash,occurred_at,description,merchant_name,
              amount,currency,direction,status
            ) VALUES
              ('$uploadId','$USER_A',0,repeat('8',64),'2026-08-10','first','Merchant A',1,'MYR','debit','pending'),
              ('$uploadId','$USER_A',1,repeat('9',64),'2026-08-10','fail-row','Merchant B',2,'MYR','debit','pending');
            CREATE FUNCTION fail_second_statement_transaction() RETURNS trigger LANGUAGE plpgsql AS
            'BEGIN IF NEW.source = ''statement'' AND NEW.description = ''fail-row'' THEN RAISE EXCEPTION ''injected row failure''; END IF; RETURN NEW; END';
            CREATE TRIGGER fail_second_statement_transaction
              BEFORE INSERT ON transactions
              FOR EACH ROW EXECUTE FUNCTION fail_second_statement_transaction();
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
        try {
            val rows = statementRepository.findRows(uploadId).collectList().awaitSingle()
            assertThrows(RuntimeException::class.java) {
                statementImportService.confirm(
                    USER_A_UUID,
                    uploadId,
                    ConfirmStatementRequest(rows.map { ConfirmStatementRow(it.id) })
                ).block()
            }
            assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE source = 'statement'"))
            assertEquals(2L, scalar("SELECT count(*) FROM statement_rows WHERE upload_id = '$uploadId' AND status = 'pending'"))
            assertEquals("pending", text("SELECT status FROM statement_uploads WHERE id = '$uploadId'"))
        } finally {
            databaseClient.sql("DROP TRIGGER IF EXISTS fail_second_statement_transaction ON transactions")
                .fetch().rowsUpdated().awaitSingle()
            databaseClient.sql("DROP FUNCTION IF EXISTS fail_second_statement_transaction()")
                .fetch().rowsUpdated().awaitSingle()
        }
    }

    @Test
    fun `Gmail persistence and disconnect linearize without post disconnect resurrection`() = runBlocking {
        gmailRepository.saveConnection(
            USER_A_UUID,
            "a@gmail.test",
            null,
            com.duit.gmail.GMAIL_READONLY_SCOPE
        ).awaitSingle()
        val message = GmailMessage(
            "message-1",
            "sender@example.test",
            "Receipt",
            Instant.parse("2026-08-11T00:00:00Z"),
            "transient body"
        )
        val parsed = ParsedEmailReceipt(
            "Merchant",
            BigDecimal("10.0000"),
            "MYR",
            Instant.parse("2026-08-11T00:00:00Z")
        )
        assertTrue(
            gmailPersistenceService.persistIfConnected(USER_A_UUID, message, parsed, null, null)
                .awaitSingle()
        )
        gmailConnectionService.disconnect(USER_A_UUID, GmailDisconnectRequest(true)).awaitSingle()
        assertEquals(0L, scalar("SELECT count(*) FROM email_extractions WHERE user_id = '$USER_A'"))
        assertEquals(1L, scalar("SELECT count(*) FROM gmail_source_tombstones WHERE user_id = '$USER_A'"))
        assertTrue(gmailRepository.messageExists(USER_A_UUID, "message-1").awaitSingle())

        gmailRepository.saveConnection(
            USER_A_UUID,
            "a@gmail.test",
            null,
            com.duit.gmail.GMAIL_READONLY_SCOPE
        ).awaitSingle()
        assertFalse(
            gmailPersistenceService.persistIfConnected(USER_A_UUID, message, parsed, null, null)
                .awaitSingle()
        )
        assertEquals(0L, scalar("SELECT count(*) FROM email_extractions WHERE user_id = '$USER_A'"))

        val racingMessage = message.copy(messageId = "message-2")
        val gate = CountDownLatch(1)
        val persistence = async(Dispatchers.Default) {
            gate.await()
            runCatching {
                gmailPersistenceService.persistIfConnected(USER_A_UUID, racingMessage, parsed, null, null)
                    .awaitSingle()
            }
        }
        val disconnect = async(Dispatchers.Default) {
            gate.await()
            gmailConnectionService.disconnect(USER_A_UUID, GmailDisconnectRequest(true)).awaitSingle()
        }
        gate.countDown()
        persistence.await()
        disconnect.await()

        assertEquals("disconnected", text("SELECT status FROM gmail_connections WHERE user_id = '$USER_A'"))
        assertEquals(0L, scalar("SELECT count(*) FROM email_extractions WHERE user_id = '$USER_A'"))
        assertTrue(gmailRepository.messageExists(USER_A_UUID, "message-1").awaitSingle())
        val racingTombstone = scalar(
            "SELECT count(*) FROM gmail_source_tombstones WHERE user_id = '$USER_A' AND gmail_message_id = 'message-2'"
        )
        assertTrue(racingTombstone in 0L..1L)
    }

    @Test
    fun `anomaly terminal CAS applies dismissal feedback once and rejects the opposite decision`() = runBlocking {
        val transaction = idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
        val alertId = UUID.randomUUID()
        databaseClient.sql(
            """
            INSERT INTO anomaly_alerts(
              id,user_id,transaction_id,transaction_occurred_at,anomaly_score,threshold,
              features,title,explanation,status
            ) VALUES (
              :alertId,:userId,:transactionId,:occurredAt,0.9,0.8,
              '{"feedbackSignature":"integrity-signature"}','Alert','Alert','pending'
            )
            """.trimIndent()
        )
            .bind("alertId", alertId)
            .bind("userId", USER_A_UUID)
            .bind("transactionId", transaction.id)
            .bind("occurredAt", transaction.occurredAt)
            .fetch().rowsUpdated().awaitSingle()
        val gate = CountDownLatch(1)
        val outcomes = coroutineScope {
            listOf(AnomalyStatus.dismissed, AnomalyStatus.confirmed).map { status ->
                async(Dispatchers.Default) {
                    gate.await()
                    runCatching {
                        anomalyDetectionService.resolve(USER_A_UUID, alertId, ResolveAnomalyRequest(status))
                    }
                }
            }.also { gate.countDown() }.awaitAll()
        }
        assertEquals(1, outcomes.count { it.isSuccess })
        assertTrue(outcomes.single { it.isFailure }.exceptionOrNull() is AnomalyConflictException)
        val status = text("SELECT status FROM anomaly_alerts WHERE id = '$alertId'")
        assertTrue(status == "dismissed" || status == "confirmed")
        if (status == "dismissed") {
            assertEquals(
                1L,
                scalar(
                    "SELECT COALESCE((state->'dismissedSignatures'->>'integrity-signature')::bigint, 0) FROM anomaly_models WHERE user_id = '$USER_A'"
                )
            )
            anomalyDetectionService.resolve(
                USER_A_UUID,
                alertId,
                ResolveAnomalyRequest(AnomalyStatus.dismissed)
            )
            assertEquals(
                1L,
                scalar(
                    "SELECT COALESCE((state->'dismissedSignatures'->>'integrity-signature')::bigint, 0) FROM anomaly_models WHERE user_id = '$USER_A'"
                )
            )
        }
    }

    @Test
    fun `account deletion serializes with child creation and cannot leave resurrected rows`() = runBlocking {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { childConnection ->
            childConnection.autoCommit = false
            childConnection.prepareStatement(
                """
                INSERT INTO transactions(
                  id,user_id,amount,currency,amount_myr,fx_rate,source,occurred_at
                ) VALUES (?::uuid,?::uuid,1.0000,'MYR',1.0000,1.000000,'manual','2026-08-11T00:00:00Z')
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, UUID.randomUUID().toString())
                statement.setString(2, USER_A)
                statement.executeUpdate()
            }
            val deletion = async(Dispatchers.Default) {
                transactionalOperator.transactional(accountDeletionRepository.deleteGraph(USER_A_UUID)).awaitSingle()
            }
            delay(200)
            assertTrue(!deletion.isCompleted)
            childConnection.commit()
            deletion.await()
        }
        assertEquals(0L, scalar("SELECT count(*) FROM users WHERE id = '$USER_A'"))
        assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))

        databaseClient.sql(
            "INSERT INTO users(id,email,password_hash,full_name) VALUES ('$USER_A','a2@example.test','hash','User A2')"
        ).fetch().rowsUpdated().awaitSingle()
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { deletionConnection ->
            deletionConnection.autoCommit = false
            deletionConnection.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM users WHERE id = '$USER_A' FOR UPDATE").use { it.next() }
                statement.executeUpdate("DELETE FROM users WHERE id = '$USER_A'")
            }
            val mutation = async(Dispatchers.Default) {
                runCatching {
                    idempotencyService.createTransaction(USER_A_UUID, OPERATION_KEY, request())
                }
            }
            delay(200)
            assertTrue(!mutation.isCompleted)
            deletionConnection.commit()
            assertTrue(mutation.await().isFailure)
        }
        assertEquals(0L, scalar("SELECT count(*) FROM users WHERE id = '$USER_A'"))
        assertEquals(0L, scalar("SELECT count(*) FROM transactions WHERE user_id = '$USER_A'"))
    }

    private suspend fun insertReceiptExtraction(id: UUID, imageHash: String) {
        databaseClient.sql(
            """
            INSERT INTO receipt_extractions(
              id,user_id,image_hash,raw_ocr_text,extracted_data,confidence,status
            ) VALUES (:id,:userId,:imageHash,'','{}','high','pending')
            """.trimIndent()
        )
            .bind("id", id)
            .bind("userId", USER_A_UUID)
            .bind("imageHash", imageHash)
            .fetch().rowsUpdated().awaitSingle()
    }

    private fun confirmReceipt(extractionId: UUID) = ConfirmExtractionRequest(
        extractionId = extractionId,
        amount = "10.0000",
        currency = "MYR",
        categoryId = null,
        description = "receipt",
        occurredAt = Instant.parse("2026-08-11T00:00:00Z"),
        fxRate = null,
        merchantName = null
    )

    private suspend fun scalar(sql: String): Long = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, java.lang.Long::class.java)).toLong() }
        .one().awaitSingle()

    private suspend fun text(sql: String): String = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, String::class.java)) }
        .one().awaitSingle()

    private suspend fun instant(sql: String): Instant = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, Instant::class.java)) }
        .one().awaitSingle()

    private suspend fun uuid(sql: String): UUID = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, UUID::class.java)) }
        .one().awaitSingle()

    private suspend fun texts(sql: String): List<String> = databaseClient.sql(sql)
        .map { row, _ -> requireNotNull(row.get(0, String::class.java)) }
        .all().collectList().awaitSingle()

    private fun request(amount: String = "12.0000") = CreateTransactionRequest(
        amount = amount,
        currency = "MYR",
        categoryId = null,
        description = "integrity fixture",
        occurredAt = Instant.parse("2026-08-11T00:00:00Z"),
        fxRate = null,
        merchantName = null
    )

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private suspend fun insertParticipantWithJoinHashes(
        participantId: String,
        token: String,
        joinKeyHash: String?,
        joinRequestHash: String?
    ) {
        databaseClient.sql(
            """
            INSERT INTO bill_participants(
              id,bill_id,display_name,participant_token,join_key_hash,join_request_hash
            ) VALUES (
              '$participantId','$BILL_A','Hash Check','$token',${joinKeyHash.sqlLiteral()},${joinRequestHash.sqlLiteral()}
            )
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun seedSplitBill(shareToken: String, items: List<Pair<String, String>>) {
        val subtotal = items.fold(BigDecimal.ZERO) { acc, (_, value) -> acc + BigDecimal(value) }
            .setScale(4)
            .toPlainString()
        databaseClient.sql(
            """
            INSERT INTO bills(
              id,owner_user_id,share_token,currency,subtotal,tax_amount,service_charge,total_amount,expires_at,allocation_version
            ) VALUES (
              '$BILL_A','$USER_A','$shareToken','MYR',$subtotal,0.0000,0.0000,$subtotal,'2027-01-01T00:00:00Z',0
            );
            INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total)
            VALUES ${billItemValues(items)}
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private fun billItemValues(items: List<Pair<String, String>>) =
        items.joinToString(",") { (id, value) ->
            "('$id','$BILL_A','Item $id',1.0000,$value,$value)"
        }

    private suspend fun seedLegacyOldRoundedBill(shareToken: String) {
        databaseClient.sql(
            """
            INSERT INTO bills(
              id,owner_user_id,share_token,currency,subtotal,tax_amount,service_charge,total_amount,expires_at,allocation_version
            ) VALUES (
              '$BILL_A','$USER_A','$shareToken','MYR',10.0000,0.0000,0.0000,10.0000,'2027-01-01T00:00:00Z',0
            );
            INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total)
            VALUES ('$ITEM_A','$BILL_A','Shared item',1.0000,10.0000,10.0000);
            INSERT INTO bill_participants(
              id,bill_id,display_name,participant_token,subtotal_share,tax_share,service_charge_share,total_owed,joined_at,updated_at
            ) VALUES
              ('$PARTICIPANT_A','$BILL_A','A','legacy-token-a',3.3300,0.0000,0.0000,3.3300,'2026-01-01T00:00:00Z','2026-01-01T00:00:00Z'),
              ('$PARTICIPANT_B','$BILL_A','B','legacy-token-b',3.3300,0.0000,0.0000,3.3300,'2026-01-01T00:00:01Z','2026-01-01T00:00:01Z'),
              ('$PARTICIPANT_C','$BILL_A','C','legacy-token-c',3.3300,0.0000,0.0000,3.3300,'2026-01-01T00:00:02Z','2026-01-01T00:00:02Z');
            INSERT INTO bill_item_claims(id,bill_id,participant_id,bill_item_id,allocated_amount,selected_at)
            VALUES
              ('$CLAIM_A','$BILL_A','$PARTICIPANT_A','$ITEM_A',3.3333,'2026-01-01T00:00:00Z'),
              ('$CLAIM_B','$BILL_A','$PARTICIPANT_B','$ITEM_A',3.3333,'2026-01-01T00:00:01Z'),
              ('$CLAIM_C','$BILL_A','$PARTICIPANT_C','$ITEM_A',3.3333,'2026-01-01T00:00:02Z')
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun seedOwnerProfiles() {
        databaseClient.sql(
            """
            INSERT INTO payment_qr_profiles(id,user_id,provider,display_name,qr_payload)
            VALUES
              ('$PROFILE_A','$USER_A','bank','A','a'),
              ('$PROFILE_B','$USER_A','bank','B','b')
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    private suspend fun legacyClaimAllocations(): List<String> =
        texts(
            """
            SELECT bic.allocated_amount::text
            FROM bill_item_claims bic
            JOIN bill_participants bp ON bp.id = bic.participant_id
            WHERE bic.bill_id = '$BILL_A'
            ORDER BY bp.joined_at
            """.trimIndent()
        )

    private suspend fun seedTwoBills() {
        databaseClient.sql(
            """
            INSERT INTO payment_qr_profiles(id,user_id,provider,display_name,qr_payload)
            VALUES ('$PROFILE_A','$USER_A','bank','A','a'),('$PROFILE_B','$USER_B','bank','B','b');
            INSERT INTO bills(id,owner_user_id,share_token,currency,subtotal,total_amount,expires_at,payment_qr_profile_id)
            VALUES
              ('$BILL_A','$USER_A','bill-a','MYR',1.0000,1.0000,'2027-01-01','$PROFILE_A'),
              ('$BILL_B','$USER_B','bill-b','MYR',1.0000,1.0000,'2027-01-01','$PROFILE_B');
            INSERT INTO bill_items(id,bill_id,name,quantity,unit_price,line_total)
            VALUES ('$ITEM_A','$BILL_A','A',1,1,1),('$ITEM_B','$BILL_B','B',1,1,1);
            INSERT INTO bill_participants(id,bill_id,display_name,participant_token)
            VALUES ('$PARTICIPANT_A','$BILL_A','A','participant-a');
            """.trimIndent()
        ).fetch().rowsUpdated().awaitSingle()
    }

    companion object {
        private const val USER_A = "10000000-0000-4000-8000-000000000001"
        private const val USER_B = "10000000-0000-4000-8000-000000000002"
        private val USER_A_UUID = UUID.fromString(USER_A)
        private val USER_B_UUID = UUID.fromString(USER_B)
        private const val OPERATION_KEY = "11111111-1111-4111-8111-111111111111"
        private const val PROFILE_A = "20000000-0000-4000-8000-000000000001"
        private const val PROFILE_B = "20000000-0000-4000-8000-000000000002"
        private const val BILL_A = "30000000-0000-4000-8000-000000000001"
        private const val BILL_B = "30000000-0000-4000-8000-000000000002"
        private const val ITEM_A = "40000000-0000-4000-8000-000000000001"
        private const val ITEM_B = "40000000-0000-4000-8000-000000000002"
        private const val PARTICIPANT_A = "50000000-0000-4000-8000-000000000001"
        private const val PARTICIPANT_B = "50000000-0000-4000-8000-000000000002"
        private const val PARTICIPANT_C = "50000000-0000-4000-8000-000000000003"
        private const val PARTICIPANT_D = "50000000-0000-4000-8000-000000000004"
        private const val PARTICIPANT_E = "50000000-0000-4000-8000-000000000005"
        private const val CLAIM_A = "60000000-0000-4000-8000-000000000001"
        private const val CLAIM_B = "60000000-0000-4000-8000-000000000002"
        private const val CLAIM_C = "60000000-0000-4000-8000-000000000003"

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4")
                .asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_integrity_concurrency_test")
            withUsername("duit")
            withPassword(UUID.randomUUID().toString())
        }

        @JvmStatic
        @DynamicPropertySource
        fun databaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.r2dbc.url") {
                "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/${postgres.databaseName}"
            }
            registry.add("spring.r2dbc.username", postgres::getUsername)
            registry.add("spring.r2dbc.password", postgres::getPassword)
            registry.add("spring.flyway.url", postgres::getJdbcUrl)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
        }
    }
}

private fun String?.sqlLiteral(): String = this?.let { "'$it'" } ?: "NULL"

private fun List<String>.sumDecimal(): BigDecimal =
    fold(BigDecimal.ZERO.setScale(4)) { sum, value -> sum + BigDecimal(value) }.setScale(4)
