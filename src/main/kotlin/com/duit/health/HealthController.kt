package com.duit.health

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@RequestMapping("/api")
class HealthController {

    @GetMapping("/ping")
    suspend fun ping(): ApiResponse<PingResponse> {
        return PingResponse(
            status = "ok",
            service = "duit-backend",
            timestamp = Instant.now()
        ).toApiResponse()
    }
}

data class PingResponse(
    val status: String,
    val service: String,
    val timestamp: Instant
)
