package com.duit.architecture

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readText

class ModularMonolithArchitectureTest {
    private val sourceRoot = Path.of("src/main/kotlin")
    private val repositoryImport = Regex("^import com\\.duit\\.([^.]+)\\.([A-Za-z0-9_]*Repository)\\b", RegexOption.MULTILINE)
    private val duitFeatureImport = Regex("^import com\\.duit\\.([^.]+)\\.", RegexOption.MULTILINE)
    private val businessPackages = setOf(
        "anomaly",
        "auth",
        "bill",
        "category",
        "gmail",
        "insight",
        "integrity",
        "merchant",
        "privacy",
        "receipt",
        "statement",
        "transaction",
        "user"
    )

    @Test
    fun `controllers do not depend directly on repositories`() {
        val violations = productionSources()
            .filter { "@RestController" in it.text }
            .flatMap { source ->
                repositoryImport.findAll(source.text)
                    .map { "${source.relativePath} imports ${it.value.removePrefix("import ")}" }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Controllers should depend on services, not repositories.\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `business feature packages do not import another feature repository without an explicit reason`() {
        val allowlist = setOf(
            RepositoryImportAllowance(
                importer = "privacy",
                imported = "profile",
                repository = "FinancialHabitsRepository",
                reason = "the authenticated personal data export includes the owner's current financial habits"
            ),
            RepositoryImportAllowance(
                importer = "auth",
                imported = "user",
                repository = "UserRepository",
                reason = "authentication owns account bootstrap/session workflows around user credentials"
            ),
            RepositoryImportAllowance(
                importer = "privacy",
                imported = "user",
                repository = "UserRepository",
                reason = "privacy reauthentication must verify the current user before export/deletion"
            )
        )

        val violations = productionSources()
            .filterNot { it.rootPackage == "demo" }
            .flatMap { source ->
                repositoryImport.findAll(source.text).mapNotNull { match ->
                    val importedPackage = match.groupValues[1]
                    val repository = match.groupValues[2]
                    val importer = source.rootPackage ?: return@mapNotNull null
                    if (importer == importedPackage) return@mapNotNull null
                    if (importer !in businessPackages || importedPackage !in businessPackages) return@mapNotNull null
                    val allowed = RepositoryImportAllowance(importer, importedPackage, repository, reason = "") in
                        allowlist.map { it.copy(reason = "") }.toSet()
                    if (allowed) null else "${source.relativePath} imports com.duit.$importedPackage.$repository"
                }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Feature packages should cross feature boundaries through services/ports, not repositories.\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `transaction does not depend on anomaly or integrity implementation packages`() {
        val violations = productionSources()
            .filter { it.rootPackage == "transaction" }
            .flatMap { source ->
                duitFeatureImport.findAll(source.text)
                    .map { it.groupValues[1] }
                    .filter { it in setOf("anomaly", "integrity") }
                    .map { "${source.relativePath} imports com.duit.$it" }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Transaction owns the ledger boundary. Anomaly and integrity may depend on transaction contracts, not the reverse.\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `financial remains a feature-independent shared kernel`() {
        val violations = productionSources()
            .filter { it.rootPackage == "financial" }
            .flatMap { source ->
                duitFeatureImport.findAll(source.text)
                    .map { it.groupValues[1] }
                    .filter { it in businessPackages }
                    .map { "${source.relativePath} imports com.duit.$it" }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Financial policy is a shared kernel and must not depend on business feature packages.\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `common contains only documented HTTP translation references to feature packages`() {
        val violations = productionSources()
            .filter { it.rootPackage == "common" }
            .filterNot { it.relativePath == "src/main/kotlin/com/duit/common/ApiResponse.kt" }
            .flatMap { source ->
                duitFeatureImport.findAll(source.text)
                    .map { it.groupValues[1] }
                    .filter { it in businessPackages }
                    .map { "${source.relativePath} imports com.duit.$it" }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Common may reference feature exceptions only in ApiResponse.kt for central HTTP translation.\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `critical test suites are not disabled`() {
        val disablingAnnotations = listOf("@" + "Disabled", "@" + "Ignore")
        val violations = testSources()
            .flatMap { source ->
                disablingAnnotations
                    .filter { it in source.text }
                    .map { "${source.relativePath} contains $it" }
            }
            .toList()

        assertTrue(
            violations.isEmpty(),
            "Critical regression suites must fail loudly in CI instead of being disabled.\n" +
                violations.joinToString("\n")
        )
    }

    private fun productionSources(): List<SourceFile> =
        Files.walk(sourceRoot)
            .filter { it.toString().endsWith(".kt") }
            .map { path ->
                val text = path.readText()
                SourceFile(
                    path = path,
                    relativePath = path.invariantSeparatorsPathString,
                    rootPackage = Regex("^package com\\.duit\\.([^.\\n]+)", RegexOption.MULTILINE)
                        .find(text)
                        ?.groupValues
                        ?.get(1),
                    text = text
                )
            }
            .toList()

    private fun testSources(): List<SourceFile> =
        Files.walk(Path.of("src/test/kotlin"))
            .filter { it.toString().endsWith(".kt") }
            .map { path ->
                val text = path.readText()
                SourceFile(
                    path = path,
                    relativePath = path.invariantSeparatorsPathString,
                    rootPackage = Regex("^package com\\.duit\\.([^.\\n]+)", RegexOption.MULTILINE)
                        .find(text)
                        ?.groupValues
                        ?.get(1),
                    text = text
                )
            }
            .toList()

    private data class SourceFile(
        val path: Path,
        val relativePath: String,
        val rootPackage: String?,
        val text: String
    )

    private data class RepositoryImportAllowance(
        val importer: String,
        val imported: String,
        val repository: String,
        val reason: String
    )
}
