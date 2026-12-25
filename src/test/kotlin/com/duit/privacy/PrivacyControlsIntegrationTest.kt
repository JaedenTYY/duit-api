package com.duit.privacy

import com.duit.auth.AuthResponse
import com.duit.auth.JwtService
import com.duit.auth.RefreshSessionResult
import com.duit.auth.RefreshSessionService
import com.duit.auth.ValidatedAccessToken
import com.duit.auth.toAuthResponse
import com.duit.user.User
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.every
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.transaction.reactive.TransactionalOperator
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipFile

/** The PDPA controls over HTTP, against a real database with every migration applied. */
@Tag("database-integration")
@Testcontainers
@ActiveProfiles("test")
@AutoConfigureWebTestClient
@ExtendWith(OutputCaptureExtension::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["spring.flyway.enabled=true", "app.beta.approver-emails=boss@example.test"])
class PrivacyControlsIntegrationTest {
    @Autowired private lateinit var users: com.duit.user.UserRepository
    @Autowired private lateinit var web: WebTestClient
    @Autowired private lateinit var db: DatabaseClient
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var consents: ConsentService
    @Autowired private lateinit var systemLog: com.duit.system.SystemLog
    @Autowired private lateinit var deletion: AccountDeletionRepository
    @Autowired private lateinit var transactions: TransactionalOperator
    @Autowired private lateinit var exports: PrivacyExportService

    @MockkBean private lateinit var sessions: RefreshSessionService
    @MockkBean private lateinit var jwt: JwtService
    @MockkBean private lateinit var deletionMarkers: DeletionMarkerStore

    private data class Reply(val status: Int, val body: JsonNode) {
        val error: String get() = body.at("/error/code").asText()
        val data: JsonNode get() = body.path("data")
    }

    @BeforeEach
    fun reset() {
        run("TRUNCATE users CASCADE")
        every { deletionMarkers.isMarked(any()) } returns Mono.just(false)
        coEvery { sessions.start(any()) } answers {
            RefreshSessionResult(
                AuthResponse("token", firstArg<User>().toAuthResponse(), Instant.now().plusSeconds(900)),
                "v1.refresh", Instant.now().plusSeconds(3600)
            )
        }
        // A test token is simply the id of the user it belongs to.
        every { jwt.validateAccessToken(any()) } answers {
            val now = Instant.now()
            ValidatedAccessToken(UUID.fromString(firstArg()), "jti", now, now.plusSeconds(900), now.plusSeconds(930))
        }
        coEvery { jwt.isTokenBlocked(any()) } returns false
    }

    // Registration

    @Test
    fun `PDPA-01 and 02 an account cannot be made without both confirmations`() {
        val noTerms = register(terms = null)
        assertThat(noTerms.status).isEqualTo(400)
        assertThat(noTerms.body.toString()).contains("Agree to the Terms and Conditions")

        val noPrivacy = register(privacy = null)
        assertThat(noPrivacy.status).isEqualTo(400)
        assertThat(noPrivacy.body.toString()).contains("Confirm that you have read the Privacy Notice")

        assertThat(count("users")).isZero()
        assertThat(count("user_legal_acceptances")).isZero()
    }

    @Test
    fun `PDPA-03 registration stores each confirmation as its own record with a server time`() {
        val before = Instant.now().minusSeconds(60)
        assertThat(register(language = "ms").status).isEqualTo(201)

        val rows = rows(
            """
            SELECT d.document_type || ' ' || d.version || ' ' || d.language || ' ' || a.acceptance_type AS value
            FROM user_legal_acceptances a JOIN legal_documents d ON d.id = a.document_id ORDER BY 1
            """
        )
        assertThat(rows).containsExactly("privacy 1.3 ms acknowledged", "terms 1.0 ms accepted")
        assertThat(count("user_legal_acceptances WHERE accepted_at BETWEEN '$before' AND NOW()")).isEqualTo(2)
        // Agreeing to the Terms is not permission for AI or Google.
        assertThat(count("user_consent_events")).isZero()
    }

    @Test
    fun `PDPA-04 a version that is not the current one is refused and no account is made`() {
        for (version in listOf("0.9", "99.0")) {
            assertThat(register(terms = version).error).isEqualTo("ERR_LEGAL_VERSION_409")
            assertThat(register(privacy = version).error).isEqualTo("ERR_LEGAL_VERSION_409")
        }
        withNewerPrivacyNotice { assertThat(register().error).isEqualTo("ERR_LEGAL_VERSION_409") }
        assertThat(count("users")).isZero()
    }

    @Test
    fun `an account and its confirmations are saved together or not at all`() {
        // The second confirmation fails, after the account and the first one were written.
        run("CREATE FUNCTION refuse_privacy() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF NEW.acceptance_type = ''acknowledged'' THEN RAISE EXCEPTION ''down''; END IF; RETURN NEW; END'")
        run("CREATE TRIGGER refuse_privacy BEFORE INSERT ON user_legal_acceptances FOR EACH ROW EXECUTE FUNCTION refuse_privacy()")
        try {
            assertThat(register().status).isEqualTo(500)
        } finally {
            run("DROP TRIGGER refuse_privacy ON user_legal_acceptances")
            run("DROP FUNCTION refuse_privacy()")
        }
        assertThat(count("users")).isZero()
        assertThat(count("user_legal_acceptances")).isZero()
    }

    // Accounts made before this version

    @Test
    fun `PDPA-05 an existing account is asked, is not given a made-up history and keeps its rights`() {
        val user = existingUser("old@example.test")
        val status = call(HttpMethod.GET, "/legal/status", user)
        assertThat(status.data.path("actionRequired").asBoolean()).isTrue()
        assertThat(status.data.path("terms").hasNonNull("confirmedVersion")).isFalse()
        assertThat(status.data.path("terms").path("actionRequired").asBoolean()).isTrue()
        assertThat(count("user_legal_acceptances")).isZero()

        // Still open: reading, history, export, and saying no.
        assertThat(call(HttpMethod.GET, "/privacy/consents", user).status).isEqualTo(200)
        assertThat(call(HttpMethod.GET, "/privacy/activity", user).status).isEqualTo(200)
        assertThat(setConsent(user, "weekly_insight", false).status).isEqualTo(200)
        assertThat(exports.create(user).block()?.path).exists()
        // Not open: a new permission, because it would refer to a notice the person has not seen.
        assertThat(setConsent(user, "weekly_insight", true).error).isEqualTo("ERR_LEGAL_REQUIRED_403")

        assertThat(confirm(user).data.path("actionRequired").asBoolean()).isFalse()
        assertThat(confirm(user).status).isEqualTo(200)
        assertThat(count("user_legal_acceptances")).isEqualTo(2)
        assertThat(setConsent(user, "weekly_insight", true).status).isEqualTo(200)

        withNewerPrivacyNotice {
            val updated = call(HttpMethod.GET, "/legal/status", user).data
            assertThat(updated.at("/terms/actionRequired").asBoolean()).isFalse()
            assertThat(updated.at("/privacy/actionRequired").asBoolean()).isTrue()
            assertThat(updated.at("/privacy/confirmedVersion").asText()).isEqualTo("1.3")
        }
    }

    // Optional permissions

    @Test
    fun `PDPA-06 and 07 permissions start off and a manual expense needs none of them`() {
        val user = existingUser("manual@example.test")
        confirm(user)
        val permissions = call(HttpMethod.GET, "/privacy/consents", user).data
        assertThat(permissions.map { it.path("purpose").asText() }).containsExactlyInAnyOrder(*ConsentPurpose.entries.map { it.name }.toTypedArray())
        assertThat(permissions.none { it.path("granted").asBoolean() }).isTrue()

        val expense = call(
            HttpMethod.POST, "/transactions", user,
            mapOf("amount" to "12.50", "currency" to "MYR", "description" to "Lunch", "occurredAt" to Instant.now().minusSeconds(60).toString())
        )
        assertThat(expense.status).isEqualTo(201)
    }

    @Test
    fun `PDPA-08 and 09 the API itself refuses each optional service until allowed, and again after withdrawal`() {
        val user = existingUser("bypass@example.test")
        confirm(user)
        val calls = mapOf("gmail_import" to "/gmail/connect", "drive_storage" to "/drive/connect", "weekly_insight" to "/insights/generate")
        for ((purpose, path) in calls) {
            assertThat(call(HttpMethod.POST, path, user).error).describedAs(path).isEqualTo("ERR_CONSENT_REQUIRED_403")
            setConsent(user, purpose, true)
            // Allowed, so it gets past the check and stops at a service this test does not have. Drive would need Redis.
            if (purpose != "drive_storage") {
                assertThat(call(HttpMethod.POST, path, user).error).describedAs(path).isNotEmpty().isNotEqualTo("ERR_CONSENT_REQUIRED_403")
            }
            setConsent(user, purpose, false)
            assertThat(call(HttpMethod.POST, path, user).error).describedAs(path).isEqualTo("ERR_CONSENT_REQUIRED_403")
        }
    }

    @Test
    fun `PDPA-11 withdrawing Gmail or Drive also removes the stored connection`() {
        val user = existingUser("connected@example.test")
        confirm(user)
        setConsent(user, "gmail_import", true)
        setConsent(user, "drive_storage", true)
        run("INSERT INTO gmail_connections (user_id, provider_email, scopes, status) VALUES ('$user', 'mailbox@example.test', 'gmail.readonly', 'connected')")
        run("INSERT INTO drive_connections (user_id, encrypted_refresh_token) VALUES ('$user', 'not-a-real-token')")

        assertThat(setConsent(user, "gmail_import", false).status).isEqualTo(200)
        assertThat(setConsent(user, "drive_storage", false).status).isEqualTo(200)

        assertThat(count("gmail_connections WHERE user_id = '$user' AND status = 'connected'")).isZero()
        assertThat(count("drive_connections WHERE user_id = '$user'")).isZero()
        assertThat(consents.isGranted(user, ConsentPurpose.gmail_import).block()).isFalse()
        assertThat(consents.isGranted(user, ConsentPurpose.drive_storage).block()).isFalse()
    }

    @Test
    fun `PDPA-12 one account's permission does nothing for another`() {
        val alice = existingUser("alice@example.test").also(::confirm)
        val bob = existingUser("bob@example.test").also(::confirm)
        setConsent(alice, "receipt_scan", true)
        assertThat(consents.isGranted(alice, ConsentPurpose.receipt_scan).block()).isTrue()
        assertThat(consents.isGranted(bob, ConsentPurpose.receipt_scan).block()).isFalse()
        assertThat(call(HttpMethod.GET, "/privacy/activity", bob).data.map { it.path("type").asText() })
            .containsExactlyInAnyOrder("terms_accepted", "privacy_acknowledged")
    }

    @Test
    fun `PDPA-13 every change of mind is kept, repeats are not`() {
        val user = existingUser("history@example.test").also(::confirm)
        listOf(true, true, false, false, true).forEach { assertThat(setConsent(user, "receipt_scan", it).status).isEqualTo(200) }
        val activity = call(HttpMethod.GET, "/privacy/activity", user).data
        assertThat(activity.take(3).map { it.path("type").asText() })
            .containsExactly("consent_granted", "consent_withdrawn", "consent_granted")
        assertThat(activity.take(3).map { it.path("version").asText() }.distinct()).containsExactly("1.3")
    }

    @Test
    fun `requests at the same moment leave one record`() {
        val user = existingUser("fast@example.test").also(::confirm)
        Flux.range(0, 8).flatMap { consents.grant(user, ConsentPurpose.receipt_scan) }.blockLast()
        assertThat(count("user_consent_events")).isEqualTo(1)
    }

    @Test
    fun `history and published documents cannot be rewritten, and unknown purposes are refused`() {
        val user = existingUser("fixed@example.test").also(::confirm)
        setConsent(user, "receipt_scan", true)
        for (sql in listOf(
            "UPDATE user_consent_events SET action = 'withdrawn'", "DELETE FROM user_consent_events",
            "UPDATE user_legal_acceptances SET accepted_at = NOW()", "DELETE FROM user_legal_acceptances",
            "UPDATE legal_documents SET content_hash = repeat('0', 64)"
        )) assertThatThrownBy { run(sql) }.describedAs(sql).hasStackTraceContaining("append-only")
        assertThat(setConsent(user, "embedding", true).status).isEqualTo(400)
    }

    // Rights

    @Test
    fun `PDPA-14 an export holds the owner's privacy history and nothing about anyone else`() {
        val alice = existingUser("alice@example.test").also(::confirm)
        val bob = existingUser("bob@example.test").also(::confirm)
        setConsent(alice, "receipt_scan", true)
        setConsent(bob, "weekly_insight", true)

        val archive = requireNotNull(exports.create(alice).block())
        ZipFile(archive.path.toFile()).use { zip ->
            val files = zip.entries().asSequence().associate { it.name to zip.getInputStream(it).bufferedReader().readText() }
            assertThat(files.getValue("privacy-activity.json")).contains("consent_granted", "receipt_scan", "terms_accepted")
            assertThat(files.values.joinToString()).contains("alice@example.test")
                .doesNotContain("bob@example.test", bob.toString(), "weekly_insight\"", "hash-only-in-tests")
        }
    }

    @Test
    fun `PDPA-15 deleting an account removes its history and leaves other accounts alone`() {
        val alice = existingUser("alice@example.test").also(::confirm)
        val bob = existingUser("bob@example.test").also(::confirm)
        setConsent(alice, "receipt_scan", true)
        setConsent(bob, "receipt_scan", true)

        transactions.transactional(deletion.deleteGraph(alice)).block()

        for (table in listOf("user_legal_acceptances", "user_consent_events")) {
            assertThat(count("$table WHERE user_id = '$alice'")).describedAs(table).isZero()
            assertThat(count("$table WHERE user_id = '$bob'")).describedAs(table).isPositive()
        }
    }

    @Test
    fun `PDPA-17 a guest reaches only the bill they joined`() {
        val owner = existingUser("owner@example.test")
        for (name in listOf("dinner", "karaoke")) {
            run(
                "WITH bill AS (INSERT INTO bills (owner_user_id, share_token, currency, subtotal, total_amount, expires_at) " +
                    "VALUES ('$owner', '$name', 'MYR', 10, 10, NOW() + INTERVAL '1 day') RETURNING id) " +
                    "INSERT INTO bill_items (bill_id, name, quantity, unit_price, line_total) SELECT id, '$name set', 1, 10, 10 FROM bill"
            )
        }
        val joined = web.post().uri("/guest/bills/dinner/join").header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("displayName" to "Guest")).exchange()
            .expectStatus().isCreated.expectBody().returnResult().responseBody!!
        val token = mapper.readTree(joined).path("data").path("participantToken").asText()
        fun summary(bill: String) = web.get().uri("/guest/bills/$bill/summary").header("X-Participant-Token", token)
            .exchange().returnResult(ByteArray::class.java).status.value()
        val otherItem = rows("SELECT i.id::text AS value FROM bill_items i JOIN bills b ON b.id = i.bill_id WHERE b.share_token = 'karaoke'").single()

        assertThat(summary("dinner")).isEqualTo(200)
        assertThat(summary("karaoke")).isEqualTo(404)
        for ((bill, refusal) in mapOf("dinner" to 422, "karaoke" to 404)) {
            val pick = mapOf("participantToken" to token, "itemId" to otherItem, "shares" to 1)
            assertThat(call(HttpMethod.PATCH, "/guest/bills/$bill/picks", null, pick).status).describedAs(bill).isEqualTo(refusal)
        }
        assertThat(count("bill_item_claims")).isZero()
        assertThat(call(HttpMethod.GET, "/transactions", null).status).isEqualTo(401)
    }

    @Test
    fun `PDPA-18 both documents can be read in both languages without an account`() {
        for (type in LegalDocumentType.entries) for (language in LegalLanguage.entries) {
            val document = call(HttpMethod.GET, "/legal/documents/$type?language=$language", user = null)
            assertThat(document.status).isEqualTo(200)
            assertThat(document.data.path("version").asText()).isEqualTo(if (type == LegalDocumentType.privacy) "1.3" else "1.0")
            assertThat(document.data.path("content").asText()).startsWith("# ")
            // Not invented when the operator has not set it.
            assertThat(document.data.hasNonNull("operatorName")).isFalse()
        }
        assertThat(call(HttpMethod.GET, "/legal/status", user = null).status).isEqualTo(401)
    }

    // Joining

    @Test
    fun `nobody gets in until an approver says so`() {
        val boss = existingUser("boss@example.test").also { run("UPDATE users SET approved_at = NOW() WHERE id = '$it'") }
        val reply = register(email = "mei@example.test")
        assertThat(reply.data.path("status").asText()).isEqualTo("waiting")
        assertThat(reply.data.hasNonNull("session")).isFalse()
        assertThat(login("mei@example.test").error).isEqualTo("ERR_AUTH_WAITING_403")
        assertThat(login("mei@example.test", "wrong-password").error).isEqualTo("ERR_AUTH_001")

        val requests = call(HttpMethod.GET, "/access-requests", boss).data
        assertThat(requests.map { it.path("email").asText() }).containsExactly("mei@example.test")
        val mei = requests[0].path("id").asText()
        assertThat(call(HttpMethod.POST, "/access-requests/$mei/approve", boss).status).isEqualTo(204)
        assertThat(login("mei@example.test").status).isEqualTo(200)

        // Someone who is in can't be turned down, or approved twice.
        assertThat(call(HttpMethod.DELETE, "/access-requests/$mei", boss).status).isEqualTo(404)
        assertThat(call(HttpMethod.POST, "/access-requests/$mei/approve", boss).status).isEqualTo(404)
        assertThat(count("users")).isEqualTo(2)
    }

    @Test
    fun `turning someone down deletes their request`() {
        val boss = existingUser("boss@example.test").also { run("UPDATE users SET approved_at = NOW() WHERE id = '$it'") }
        register(email = "stranger@example.test")
        val id = call(HttpMethod.GET, "/access-requests", boss).data[0].path("id").asText()
        assertThat(call(HttpMethod.DELETE, "/access-requests/$id", boss).status).isEqualTo(204)
        assertThat(count("users WHERE email = 'stranger@example.test'")).isZero()
        assertThat(count("user_legal_acceptances")).isZero()
    }

    @Test
    fun `only an approver who was let in can see or answer requests`() {
        val member = existingUser("member@example.test").also { run("UPDATE users SET approved_at = NOW() WHERE id = '$it'") }
        // Signing up with the approver's address is not enough.
        val impostor = existingUser("boss@example.test")
        for (user in listOf(member, impostor)) {
            assertThat(call(HttpMethod.GET, "/access-requests", user).status).isEqualTo(404)
            assertThat(call(HttpMethod.POST, "/access-requests/$impostor/approve", user).status).isEqualTo(404)
            assertThat(call(HttpMethod.DELETE, "/access-requests/$impostor", user).status).isEqualTo(404)
        }
        assertThat(count("users WHERE approved_at IS NULL")).isEqualTo(1)
        assertThat(call(HttpMethod.GET, "/access-requests", null).status).isEqualTo(401)
    }

    // The owner's dashboard

    @Test
    fun `the dashboard counts requests and errors without saying whose they are`() {
        val boss = existingUser("boss@example.test").also { run("UPDATE users SET approved_at = NOW() WHERE id = '$it'") }
        register(email = "mei@example.test")
        systemLog.saveOnce().block()
        run("TRUNCATE system_request_counts, system_errors")

        repeat(2) { call(HttpMethod.GET, "/bills/$boss", boss) }
        call(HttpMethod.GET, "/no-such-page/mei@example.test?name=Mei", boss)
        repeat(2) { org.slf4j.LoggerFactory.getLogger("com.duit.email.AzureEmailClient").warn("Could not send {}: {}", "mei$it@example.test", "down") }
        // Saving twice adds up instead of replacing.
        systemLog.saveOnce().block()
        call(HttpMethod.GET, "/bills/$boss", boss)
        systemLog.saveOnce().block()

        val reply = call(HttpMethod.GET, "/system/overview", boss)
        assertThat(reply.status).isEqualTo(200)
        assertThat(reply.data.at("/accounts/approved").asLong()).isEqualTo(1)
        assertThat(reply.data.at("/accounts/waiting").asLong()).isEqualTo(1)
        assertThat(reply.data.path("days").size()).isEqualTo(14)
        assertThat(reply.data.path("days").last().path("requests").asLong()).isEqualTo(4)
        assertThat(reply.data.path("days").last().path("refused").asLong()).isEqualTo(4)
        val bills = reply.data.path("routes").first { it.path("route").asText() == "/bills/{id}" }
        assertThat(bills.path("requests").asLong()).isEqualTo(3)
        assertThat(reply.data.path("errors").map { it.path("message").asText() to it.path("times").asInt() }).containsExactly("Could not send …" to 2)
        assertThat(reply.body.toString()).doesNotContain("mei", "Mei", "boss", boss.toString(), "Person")
    }

    @Test
    fun `old counts and errors are deleted`() {
        run("TRUNCATE system_request_counts, system_errors")
        for ((age, kept) in listOf(89 to true, 92 to false)) {
            run("INSERT INTO system_request_counts VALUES (CURRENT_DATE - $age, 'GET', '/$kept', 200, 1, 1)")
        }
        for ((age, kept) in listOf(29 to true, 31 to false)) {
            run("INSERT INTO system_errors (occurred_at, source) VALUES (NOW() - INTERVAL '$age days', '$kept')")
        }
        systemLog.saveOnce().block()
        assertThat(rows("SELECT route AS value FROM system_request_counts WHERE day < CURRENT_DATE - 1")).containsExactly("/true")
        assertThat(rows("SELECT source AS value FROM system_errors WHERE occurred_at < NOW() - INTERVAL '1 day'")).containsExactly("true")
    }

    @Test
    fun `counts that could not be saved are kept for the next minute`() {
        systemLog.saveOnce().block()
        run("TRUNCATE system_request_counts, system_errors")
        run("ALTER TABLE system_errors RENAME TO system_errors_away")
        try {
            org.slf4j.LoggerFactory.getLogger("com.duit.test.Job").warn("Did not finish")
            call(HttpMethod.GET, "/categories", null)
            systemLog.saveOnce().block()
            assertThat(count("system_request_counts")).isZero()
        } finally {
            run("ALTER TABLE system_errors_away RENAME TO system_errors")
        }
        systemLog.saveOnce().block()
        assertThat(count("system_request_counts")).isEqualTo(1)
        assertThat(rows("SELECT message AS value FROM system_errors ORDER BY id")).contains("Did not finish")
    }

    @Test
    fun `only an approver who was let in can open the dashboard`() {
        val member = existingUser("member@example.test").also { run("UPDATE users SET approved_at = NOW() WHERE id = '$it'") }
        val impostor = existingUser("boss@example.test")
        for (user in listOf(member, impostor)) assertThat(call(HttpMethod.GET, "/system/overview", user).status).isEqualTo(404)
        assertThat(call(HttpMethod.GET, "/system/overview", null).status).isEqualTo(401)
    }

    @Test
    fun `an address is confirmed once, and only an open Duit lets the person in for it`() = runBlocking<Unit> {
        val first = existingUser("first@example.test")
        assertThat(users.confirmEmail(first, approve = false)).isEqualTo(1L)
        assertThat(users.confirmEmail(first, approve = false)).isZero()
        assertThat(users.findById(first)!!.approvedAt).isNull()
        val second = existingUser("second@example.test")
        users.confirmEmail(second, approve = true)
        assertThat(users.findById(second)!!.approvedAt).isNotNull()
    }

    @Test
    fun `PDPA-20 sign-up and permission changes write no personal details to the log`(output: CapturedOutput) {
        assertThat(register(email = "quiet.person@example.test").status).isEqualTo(201)
        val user = existingUser("quiet.other@example.test").also(::confirm)
        setConsent(user, "receipt_scan", true)
        call(HttpMethod.POST, "/gmail/connect", user)
        assertThat(output.all).doesNotContain("quiet.person", "quiet.other", PASSWORD, "Integration Person")
    }

    private fun register(
        email: String = "new@example.test", terms: String? = "1.0", privacy: String? = "1.3", language: String = "en"
    ) = call(
        HttpMethod.POST, "/auth/register", null,
        mapOf(
            "email" to email, "password" to PASSWORD, "fullName" to "Integration Person",
            "acceptedTermsVersion" to terms, "acknowledgedPrivacyVersion" to privacy, "legalLanguage" to language
        )
    )

    private fun login(email: String, password: String = PASSWORD) =
        call(HttpMethod.POST, "/auth/login", null, mapOf("email" to email, "password" to password))

    private fun confirm(user: UUID) =
        call(HttpMethod.POST, "/legal/acceptances", user, mapOf("acceptedTermsVersion" to "1.0", "acknowledgedPrivacyVersion" to "1.3"))

    private fun setConsent(user: UUID, purpose: String, granted: Boolean) =
        call(HttpMethod.PUT, "/privacy/consents/$purpose", user, mapOf("granted" to granted))

    private fun call(method: HttpMethod, path: String, user: UUID?, body: Any? = null): Reply {
        val request = web.method(method).uri(path)
        user?.let { request.header("Authorization", "Bearer $it") }
        if (path == "/transactions") request.header("Idempotency-Key", UUID.randomUUID().toString())
        body?.let { request.contentType(MediaType.APPLICATION_JSON).bodyValue(it) }
        val result = request.exchange().expectBody().returnResult()
        return Reply(result.status.value(), result.responseBody?.let(mapper::readTree) ?: mapper.nullNode())
    }

    /** An account from before legal versions existed: a user row and nothing else. */
    private fun existingUser(email: String): UUID = UUID.randomUUID().also {
        run("INSERT INTO users (id, email, password_hash, full_name) VALUES ('$it', '$email', 'hash-only-in-tests', 'Existing Person')")
    }

    private fun withNewerPrivacyNotice(check: () -> Unit) {
        run(
            "INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) " +
                "SELECT 'privacy', '1.4', language, repeat('0', 64), NOW() FROM (VALUES ('en'), ('ms')) AS l(language)"
        )
        try {
            check()
        } finally {
            run("ALTER TABLE legal_documents DISABLE TRIGGER legal_documents_immutable")
            run("DELETE FROM legal_documents WHERE version = '1.4'")
            run("ALTER TABLE legal_documents ENABLE TRIGGER legal_documents_immutable")
        }
    }

    private fun run(sql: String) { db.sql(sql).fetch().rowsUpdated().block() }

    private fun count(from: String): Long =
        requireNotNull(db.sql("SELECT COUNT(*) FROM $from").map { row, _ -> row.get(0, java.lang.Long::class.java)!!.toLong() }.one().block())

    private fun rows(sql: String): List<String> =
        requireNotNull(db.sql(sql.trimIndent()).map { row, _ -> row.get("value", String::class.java)!! }.all().collectList().block())

    companion object {
        private val PASSWORD = listOf("integration", "test", "value").joinToString("-")

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer<Nothing>(
            DockerImageName.parse("timescale/timescaledb-ha:pg16.13-ts2.26.4").asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName("duit_privacy_controls_test")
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
