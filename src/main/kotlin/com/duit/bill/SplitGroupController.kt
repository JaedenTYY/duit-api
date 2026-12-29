package com.duit.bill

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import java.util.UUID

@RestController
@RequestMapping("/split-groups")
@Validated
class SplitGroupController(
    private val service: SplitGroupService,
    private val liveUpdates: BillLiveUpdates
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createSplitGroup(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: CreateSplitGroupRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.create(userId, request).toApiResponse(exchange)

    @GetMapping
    suspend fun listSplitGroups(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<SplitGroupSummaryResponse>> = service.list(userId).toApiResponse(exchange)

    @GetMapping("/{id}")
    suspend fun getSplitGroup(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.get(userId, id).toApiResponse(exchange)

    @PatchMapping("/{id}")
    @Operation(
        operationId = "updateSplitGroup",
        summary = "Change a group's currency and exchange rate",
        description = "The currency can change only while the group has no receipts. The rate can always change."
    )
    suspend fun update(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdateSplitGroupRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.update(userId, id, request).announced().toApiResponse(exchange)

    @PostMapping("/{id}/members")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "addSplitGroupMember", summary = "Add someone by name, such as a friend without a phone")
    suspend fun addMember(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: AddSplitGroupMemberRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.addNamedMember(userId, id, request).announced().toApiResponse(exchange)

    @DeleteMapping("/{id}/members/{memberId}")
    @Operation(operationId = "removeSplitGroupMember", summary = "Remove someone you added by name")
    suspend fun removeMember(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @PathVariable memberId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.removeNamedMember(userId, id, memberId).announced().toApiResponse(exchange)

    @PostMapping("/{id}/bills")
    suspend fun addSplitGroupBill(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: AddGroupBillRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.addBill(userId, id, request).announced().toApiResponse(exchange)

    @PatchMapping("/{id}/bills/{billId}")
    suspend fun setSplitGroupBillPayer(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @PathVariable billId: UUID,
        @Valid @RequestBody request: SetGroupBillPayerRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.setPayer(userId, id, billId, request).announced().toApiResponse(exchange)

    @PostMapping("/{id}/payments")
    @Operation(
        operationId = "recordSplitGroupPayment",
        summary = "Record that one member paid another",
        description = "Takes one of the group's current transfers. Works on a closed group too."
    )
    suspend fun recordPayment(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: RecordGroupPaymentRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.recordPayment(userId, id, request).announced().toApiResponse(exchange)

    @DeleteMapping("/{id}/payments/{paymentId}")
    @Operation(operationId = "undoSplitGroupPayment", summary = "Undo a recorded payment")
    suspend fun undoPayment(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @PathVariable paymentId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.undoPayment(userId, id, paymentId).announced().toApiResponse(exchange)

    @GetMapping("/{id}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    @Operation(operationId = "splitGroupEvents", summary = "Hear when something in your group changes")
    fun groupEvents(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): Flux<ServerSentEvent<String>> {
        exchange.response.headers.cacheControl = "no-store"
        return liveUpdates.groupOwnerEvents(userId, id)
    }

    @PostMapping("/{id}/close")
    suspend fun closeSplitGroup(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.setOpen(userId, id, open = false).announced().toApiResponse(exchange)

    @PostMapping("/{id}/reopen")
    suspend fun reopenSplitGroup(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.setOpen(userId, id, open = true).announced().toApiResponse(exchange)

    @PostMapping("/shared/{shareToken}/expenses")
    @Operation(
        operationId = "recordSplitGroupShares",
        summary = "Add the signed-in member's shares to their expenses",
        description = "Every receipt whose share is not there yet, in one step. Safe to repeat, and works on a closed group."
    )
    suspend fun recordShares(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable shareToken: String,
        @Valid @RequestBody request: RecordGroupSharesRequest,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.recordShares(userId, shareToken, request).toApiResponse(exchange)

    @PostMapping("/shared/{shareToken}/join")
    @Operation(
        operationId = "joinSharedSplitGroup",
        summary = "Join a group as the signed-in user",
        description = "Uses the account name. Someone already in the group gets the same member back."
    )
    suspend fun joinShared(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable shareToken: String,
        exchange: ServerWebExchange
    ): ApiResponse<JoinSplitGroupResponse> =
        service.joinAsUser(userId, shareToken).also { liveUpdates.afterGroupMutation(it.group.id).awaitSingleOrNull() }.toApiResponse(exchange)

    private suspend fun SplitGroupResponse.announced() = also { liveUpdates.afterGroupMutation(it.id).awaitSingleOrNull() }
}

@RestController
@RequestMapping("/guest/split-groups")
@Validated
@SecurityRequirements
class GuestSplitGroupController(
    private val service: SplitGroupService,
    private val liveUpdates: BillLiveUpdates
) {

    @GetMapping("/{shareToken}")
    suspend fun getGuestSplitGroup(
        @PathVariable shareToken: String,
        @RequestHeader("X-Member-Token", required = false)
        @Size(min = 1, max = 128)
        @Parameter(
            `in` = ParameterIn.HEADER,
            description = "Optional guest member capability token. Treat it as sensitive bearer material.",
            schema = Schema(minLength = 1, maxLength = 128)
        )
        memberToken: String?,
        exchange: ServerWebExchange
    ): ApiResponse<SplitGroupResponse> = service.getGuest(shareToken, memberToken).toApiResponse(exchange)

    @GetMapping("/{shareToken}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    @Operation(operationId = "guestSplitGroupEvents", summary = "Hear when something in a shared group changes")
    fun guestGroupEvents(@PathVariable shareToken: String, exchange: ServerWebExchange): Flux<ServerSentEvent<String>> {
        exchange.response.headers.cacheControl = "no-store"
        return liveUpdates.groupGuestEvents(shareToken)
    }

    @PostMapping("/{shareToken}/join")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun joinSplitGroup(
        @PathVariable shareToken: String,
        @RequestHeader("Idempotency-Key")
        @Size(min = 1, max = 128)
        @Pattern(regexp = "[A-Za-z0-9._:-]+")
        @Parameter(
            `in` = ParameterIn.HEADER,
            description = "Required opaque join operation key. Same group + same key + same display name returns the same member.",
            schema = Schema(minLength = 1, maxLength = 128, pattern = "[A-Za-z0-9._:-]+")
        )
        idempotencyKey: String,
        @Valid @RequestBody request: JoinBillRequest,
        exchange: ServerWebExchange
    ): ApiResponse<JoinSplitGroupResponse> =
        service.joinGuest(shareToken, request, idempotencyKey).also { liveUpdates.afterGroupMutation(it.group.id).awaitSingleOrNull() }.toApiResponse(exchange)
}
