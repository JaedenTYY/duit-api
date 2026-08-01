package com.duit.auth

import com.duit.user.UserRepository
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Service
class ExportService(
    private val userRepository: UserRepository,
    private val databaseClient: DatabaseClient,
    private val objectMapper: ObjectMapper
) {

    fun exportUserData(userId: UUID): Mono<Path> {
        return Mono.fromCallable { Files.createTempFile("duit-export-", ".zip") }
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap { tempFile ->
                writeZipData(userId, tempFile)
                    .thenReturn(tempFile)
                    .onErrorResume { ex ->
                        Mono.fromCallable { Files.deleteIfExists(tempFile) }
                            .subscribeOn(Schedulers.boundedElastic())
                            .then(Mono.error(ex))
                    }
            }
    }

    private fun writeZipData(userId: UUID, tempFile: Path): Mono<Void> {
        return Mono.defer {
            try {
                val os = Files.newOutputStream(tempFile)
                val zos = ZipOutputStream(os)
                
                // For simplicity, we wrap this whole blocking logic inside boundedElastic
                Mono.fromCallable {
                    runBlocking {
                        val user = userRepository.findById(userId)
                        writeJsonEntry(zos, "user_metadata.json", user)
                        
                        val transactions = databaseClient.sql("SELECT * FROM transactions WHERE user_id = :userId")
                            .bind("userId", userId).fetch().all().collectList().awaitSingleOrNull()
                        writeJsonEntry(zos, "transactions.json", transactions)

                        val categories = databaseClient.sql("SELECT * FROM categories")
                            .fetch().all().collectList().awaitSingleOrNull()
                        writeJsonEntry(zos, "categories.json", categories)

                        val anomalyState = databaseClient.sql("SELECT * FROM anomaly_models WHERE user_id = :userId")
                            .bind("userId", userId).fetch().all().collectList().awaitSingleOrNull()
                        writeJsonEntry(zos, "anomaly_state.json", anomalyState)
                        
                        zos.finish()
                        zos.close()
                    }
                }.subscribeOn(Schedulers.boundedElastic()).then()
            } catch (ex: Exception) {
                Mono.error(ex)
            }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun writeJsonEntry(zos: ZipOutputStream, name: String, data: Any?) {
        if (data == null) return
        zos.putNextEntry(ZipEntry(name))
        objectMapper.writeValue(zos, data)
        zos.closeEntry()
    }
}
