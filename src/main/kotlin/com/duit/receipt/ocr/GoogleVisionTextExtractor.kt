package com.duit.receipt.ocr

import com.google.cloud.vision.v1.AnnotateImageRequest
import com.google.cloud.vision.v1.Feature
import com.google.cloud.vision.v1.Image
import com.google.cloud.vision.v1.ImageAnnotatorClient
import com.google.protobuf.ByteString
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

@Service
class GoogleVisionTextExtractor {

    suspend fun extractText(imageBytes: ByteArray): String =
        Mono.fromCallable {
            val imgBytes = ByteString.copyFrom(imageBytes)
            val img = Image.newBuilder().setContent(imgBytes).build()
            val feat = Feature.newBuilder().setType(Feature.Type.TEXT_DETECTION).build()

            val request = AnnotateImageRequest.newBuilder()
                .addFeatures(feat)
                .setImage(img)
                .build()

            // ImageAnnotatorClient is synchronous and must not run on a Netty event-loop thread.
            ImageAnnotatorClient.create().use { client ->
                val response = client.batchAnnotateImages(listOf(request))

                if (response.responsesList.isEmpty() || response.responsesList[0].hasError()) {
                    val error = response.responsesList.firstOrNull()?.error?.message ?: "Unknown error"
                    throw RuntimeException("Google Vision API error: $error")
                }

                response.responsesList[0].textAnnotationsList.firstOrNull()?.description ?: ""
            }
        }
            .subscribeOn(Schedulers.boundedElastic())
            .awaitSingle()
}
