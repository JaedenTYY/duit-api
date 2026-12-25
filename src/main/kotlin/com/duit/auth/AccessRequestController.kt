package com.duit.auth

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.swagger.v3.oas.annotations.Operation
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.util.UUID

@RestController
@RequestMapping("/access-requests")
class AccessRequestController(private val access: AccountAccessService) {
    @GetMapping
    @Operation(operationId = "listAccessRequests", summary = "People waiting to join", description = "Approvers only; 404 for anyone else.")
    suspend fun list(@AuthenticationPrincipal userId: UUID, exchange: ServerWebExchange): ApiResponse<List<AccessRequestResponse>> =
        access.waiting(userId).toApiResponse(exchange)

    @PostMapping("/{id}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "approveAccessRequest", summary = "Let someone in", description = "They get an email saying they can sign in.")
    suspend fun approve(@AuthenticationPrincipal userId: UUID, @PathVariable id: UUID) = access.approve(userId, id)

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "declineAccessRequest", summary = "Turn a request down", description = "Deletes the request. Nothing is sent to the person.")
    suspend fun decline(@AuthenticationPrincipal userId: UUID, @PathVariable id: UUID) = access.decline(userId, id)
}
