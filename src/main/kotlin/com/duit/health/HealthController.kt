package com.duit.health

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.time.Clock
import java.time.Instant
import io.swagger.v3.oas.annotations.security.SecurityRequirements

@RestController
@RequestMapping("/api")
@SecurityRequirements
class HealthController(
    private val clock: Clock
) {

    @GetMapping("/ping")
    suspend fun ping(exchange: ServerWebExchange): ApiResponse<PingResponse> {
        return PingResponse(
            status = "ok",
            service = "duit-backend",
            timestamp = clock.instant()
        ).toApiResponse(exchange)
    }
}

data class PingResponse(
    val status: String,
    val service: String,
    val timestamp: Instant
)
