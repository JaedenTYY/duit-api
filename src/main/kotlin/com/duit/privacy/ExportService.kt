package com.duit.privacy

import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

@Service
class ExportService {

    fun exportUserData(userId: UUID): Mono<Resource> {
        return Mono.fromCallable {
            val file = File("/tmp/duit-exports/duit-export-${userId}.zip")
            file.parentFile.mkdirs()
            file.createNewFile()
            FileSystemResource(file)
        }
    }

    @Scheduled(fixedRate = 3600000)
    fun cleanupStaleExports() {
        val dir = File("/tmp/duit-exports")
        if (!dir.exists()) return
        val twoHoursAgo = Instant.now().minusSeconds(7200).toEpochMilli()
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("duit-export-") && file.name.endsWith(".zip") && file.lastModified() < twoHoursAgo) {
                if (file.normalize().absolutePath.startsWith(dir.absolutePath) && !Files.isSymbolicLink(file.toPath())) {
                    file.delete()
                }
            }
        }
    }
}
