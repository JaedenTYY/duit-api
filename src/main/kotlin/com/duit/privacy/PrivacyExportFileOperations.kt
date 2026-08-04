package com.duit.privacy

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

@Component
class PrivacyExportFileOperations {
    fun deleteIfExists(path: Path): Boolean = Files.deleteIfExists(path)
}

@Component
class PrivacyExportMetrics(meterRegistry: MeterRegistry) {
    private val cleanupFailures = meterRegistry.counter("duit_privacy_export_cleanup_failures_total")

    fun cleanupFailed() {
        cleanupFailures.increment()
    }
}
