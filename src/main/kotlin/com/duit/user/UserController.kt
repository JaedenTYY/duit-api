package com.duit.user

import com.duit.auth.UserResponse
import com.duit.auth.toUserResponse
import com.duit.common.ApiResponse
import com.duit.common.AssetStorageService
import com.duit.common.toApiResponse
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

@RestController
@RequestMapping("/users/me")
class UserController(
    private val userRepository: UserRepository,
    private val assetStorageService: AssetStorageService
) {
    @PostMapping("/avatar")
    suspend fun uploadAvatar(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart,
        exchange: org.springframework.web.server.ServerWebExchange
    ): ApiResponse<UserResponse> {
        val asset = assetStorageService.storeUserImage(userId, "avatars", file)
        val existing = userRepository.findById(userId)
            ?: throw IllegalArgumentException("User not found")
        val saved = userRepository.save(
            existing.copy(
                updatedAt = Instant.now()
            )
        )
        return saved.toUserResponse().toApiResponse(exchange)
    }
}
