package com.duit.integrity

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** Backups, the restore drill and the image check each name every migration, and refuse a database they don't know. */
class MigrationListTest {
    @Test
    fun `every script that lists the migrations knows the newest one`() {
        val versions = Path.of("src/main/resources/db/migration").listDirectoryEntries("V*.sql")
            .map { it.name.removePrefix("V").substringBefore("__").replace('_', '.') }
            .sortedBy { it.toBigDecimal() }
        val list = versions.joinToString(",")
        for (script in listOf(
            "scripts/lib/backup-common.sh", "scripts/tests/fixtures/restore-drill-assertions.sql", ".github/workflows/supply-chain.yml"
        )) {
            assertThat(Path.of(script).readText()).describedAs(script).containsPattern("[\"']${Regex.escape(list)}[\"']")
        }
        assertThat(Path.of("scripts/lib/backup-common.sh").readText()).contains("DUIT_FLYWAY_CURRENT_LEVEL=${versions.last()}\n")
    }
}
