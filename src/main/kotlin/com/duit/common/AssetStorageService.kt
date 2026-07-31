package com.duit.common

import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.http.codec.multipart.FilePart
import org.springframework.stereotype.Service
import org.springframework.web.reactive.config.ResourceHandlerRegistry
import org.springframework.web.reactive.config.WebFluxConfigurer
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

data class AssetUploadResponse(
    val assetUrl: String
)

@Service
class AssetStorageService(
    @Value("\${app.assets.upload-dir:uploads/assets}") uploadDir: String,
    @Value("\${app.assets.public-path:/assets}") private val publicPath: String
) {
    private val root: Path = Paths.get(uploadDir).toAbsolutePath().normalize()
    private val allowedContentTypes = setOf("image/jpeg", "image/png", "image/webp")
    private val allowedExtensions = setOf("jpg", "jpeg", "png", "webp")
    private val maxImageBytes = 10L * 1024 * 1024

    suspend fun storeUserImage(userId: UUID, kind: String, file: FilePart): AssetUploadResponse {
        validateImage(file)

        val extension = extension(file.filename())
        val directory = root.resolve(kind).resolve(userId.toString()).normalize()
        require(directory.startsWith(root)) { "Invalid upload path" }

        blocking { Files.createDirectories(directory) }

        val filename = "${UUID.randomUUID()}.$extension"
        val target = directory.resolve(filename).normalize()
        require(target.startsWith(directory)) { "Invalid upload target" }

        file.transferTo(target).awaitSingleOrNull()

        val size = blocking { Files.size(target) }
        if (size <= 0 || size > maxImageBytes) {
            blocking { Files.deleteIfExists(target) }
            throw IllegalArgumentException("Image must be a JPEG, PNG, or WebP file under 10 MB")
        }

        return AssetUploadResponse("$publicPath/$kind/$userId/$filename")
    }

    private fun validateImage(file: FilePart) {
        val contentType = file.headers().contentType?.toString()?.lowercase()
        val extension = extension(file.filename())
        if (contentType !in allowedContentTypes && extension !in allowedExtensions) {
            throw IllegalArgumentException("Image must be JPEG, PNG, or WebP")
        }
    }

    private fun extension(filename: String): String =
        filename.substringAfterLast('.', "jpg").lowercase()

    private suspend fun <T> blocking(block: () -> T): T =
        Mono.fromCallable(block)
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()
}

@Configuration
class AssetResourceConfig(
    @Value("\${app.assets.upload-dir:uploads/assets}") uploadDir: String,
    @Value("\${app.assets.public-path:/assets}") private val publicPath: String
) : WebFluxConfigurer {
    private val rootLocation = Paths.get(uploadDir).toAbsolutePath().normalize().toUri().toString().let {
        if (it.endsWith("/")) it else "$it/"
    }

    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        registry.addResourceHandler("$publicPath/**")
            .addResourceLocations(rootLocation)
    }
}
