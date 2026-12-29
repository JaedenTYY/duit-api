package com.duit.bill

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.springframework.http.HttpStatus
import org.springframework.http.codec.ServerSentEvent
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import java.util.UUID
import com.duit.ratelimit.RateLimitCoordinator
import com.duit.ratelimit.RateLimitPolicyNames
import com.duit.ratelimit.RateLimitSubject
import com.duit.ratelimit.RateLimitSubjectTypes
import com.duit.receipt.ReceiptUploadReader
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.MediaType
import org.springframework.validation.annotation.Validated
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/bills")
@Validated
class BillController(
    private val billSplitService: BillSplitService,
    private val splitGroupService: SplitGroupService,
    private val receiptUploadReader: ReceiptUploadReader,
    private val liveUpdates: BillLiveUpdates,
    private val rateLimitCoordinator: RateLimitCoordinator
) {

    @PostMapping("/from-receipt", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a split bill from a receipt image",
        requestBody = OpenApiRequestBody(
            required = true,
            content = [
                Content(
                    mediaType = MediaType.MULTIPART_FORM_DATA_VALUE,
                    schema = Schema(implementation = ReceiptImageUploadRequest::class)
                )
            ]
        )
    )
    suspend fun createFromReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val subject = RateLimitSubject(RateLimitSubjectTypes.USER, userId.toString())
        val permit = rateLimitCoordinator.requireConsumedPermit(
            exchange,
            RateLimitPolicyNames.RECEIPT_PROCESSING,
            subject
        )
        val upload = receiptUploadReader.read(file)
        billSplitService.validateReceiptUpload(upload)
        return rateLimitCoordinator.protectAfterRateCheckSuspend(permit) {
            billSplitService.createFromReceipt(userId, upload)
        }.toApiResponse(exchange)
    }

    @PostMapping("/from-transaction/{transactionId}")
    @ResponseStatus(HttpStatus.CREATED)
    fun createFromTransaction(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable transactionId: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<BillResponse>> =
        mono { billSplitService.createFromRecordedTransaction(userId, transactionId).toApiResponse(exchange) }

    @PostMapping("/from-reviewed-receipt")
    @ResponseStatus(HttpStatus.CREATED)
    fun createFromReviewedReceipt(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: ReviewedBillRequest,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<BillResponse>> =
        mono {
            val groupId = request.groupId
            val bill = if (groupId == null) billSplitService.createFromReviewedReceipt(userId, request)
            else splitGroupService.createBill(userId, groupId, request).also { liveUpdates.afterGroupMutation(groupId).awaitSingleOrNull() }
            bill.toApiResponse(exchange)
        }

    @GetMapping
    @Operation(summary = "List your split bills outside groups, newest first (at most 50)")
    suspend fun listBills(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<BillSummaryResponse>> =
        billSplitService.listOwnerBills(userId).toApiResponse(exchange)

    @GetMapping("/{id}")
    suspend fun getBill(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> =
        billSplitService.getOwnerBill(userId, id).toApiResponse(exchange)

    @GetMapping("/{id}/participants")
    suspend fun getParticipants(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<BillParticipantResponse>> =
        billSplitService.getParticipants(userId, id).toApiResponse(exchange)

    @GetMapping("/{id}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    @Operation(summary = "Subscribe to owner-only bill snapshot invalidation events")
    fun billEvents(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): Flux<ServerSentEvent<String>> {
        exchange.response.headers.cacheControl = "no-store"
        return liveUpdates.ownerEvents(userId, id)
    }

    @PostMapping("/{id}/renew-guest-link")
    @Operation(summary = "Replace an expired guest link or return the existing active link")
    fun renewGuestLink(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        exchange: ServerWebExchange
    ): Mono<ApiResponse<BillResponse>> =
        mono { billSplitService.renewGuestLink(userId, id).toApiResponse(exchange) }
            .flatMap { response -> liveUpdates.afterOwnerMutation(id).thenReturn(response) }

    @PostMapping("/{id}/mark-paid")
    suspend fun markPaid(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: MarkPaidRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillParticipantResponse> {
        val participant = billSplitService.markPaid(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return participant.toApiResponse(exchange)
    }

    @PatchMapping("/{id}/payment-qr-profile")
    suspend fun setPaymentQrProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: BillPaymentQrProfileRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.setPaymentQrProfile(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PatchMapping("/{id}/discount")
    @Operation(
        operationId = "setBillDiscount",
        summary = "Take a discount off the whole bill, such as Grab Dine Out",
        description = "Everyone's share drops in proportion. A recorded expense linked to the bill follows the new total."
    )
    suspend fun setDiscount(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: SetBillDiscountRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.setDiscount(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PatchMapping("/{id}/items")
    @Operation(
        operationId = "updateBillItems",
        summary = "Edit a split's items: names, prices, how many shares, and who had them",
        description = "Every edit is saved, or none. A new price moves the bill total and a recorded expense linked to it."
    )
    suspend fun updateItems(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdateBillItemsRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.updateItems(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PostMapping("/{id}/items")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        operationId = "addBillItem",
        summary = "Add an item the scan missed",
        description = "The total goes up by its price, unless the items did not add up to the printed total before."
    )
    suspend fun addItem(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: AddBillItemRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.addItem(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @DeleteMapping("/{id}/items/{itemId}")
    @Operation(operationId = "removeBillItem", summary = "Take an item off a split, along with everyone's picks of it")
    suspend fun removeItem(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @PathVariable itemId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.removeItem(userId, id, itemId)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PostMapping("/{id}/participants")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "addBillParticipant", summary = "Add someone by name, such as a friend without a phone")
    suspend fun addParticipant(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: AddBillParticipantRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.addNamedParticipant(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @DeleteMapping("/{id}/participants/{participantId}")
    @Operation(operationId = "removeBillParticipant", summary = "Remove someone you added by name")
    suspend fun removeParticipant(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @PathVariable participantId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.removeNamedParticipant(userId, id, participantId)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PatchMapping("/{id}/payer")
    @Operation(
        operationId = "setBillPayer",
        summary = "Say who paid the whole bill",
        description = "Everyone else then owes that person. Their saved payment QR is shown only after they agree."
    )
    suspend fun setPayer(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: SetBillPayerRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.setPayer(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PutMapping("/{id}/payer-qr")
    @Operation(
        operationId = "setPayerQr",
        summary = "Add the QR of a payer who has no Duit account, for this split only",
        description = "Shown to people who joined this split and deleted when its guest link ends or another payer is chosen."
    )
    suspend fun setPayerQr(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: SetPayerQrRequest,
        exchange: ServerWebExchange
    ): ApiResponse<BillResponse> {
        val bill = billSplitService.setPayerQr(userId, id, request)
        liveUpdates.afterOwnerMutation(id).awaitSingleOrNull()
        return bill.toApiResponse(exchange)
    }

    @PostMapping("/shared/{shareToken}/payer-qr")
    @Operation(
        operationId = "answerPayerQr",
        summary = "Show or hide the signed-in payer's saved payment QR on a shared bill",
        description = "Only the person marked as the payer can answer, and they can change their answer."
    )
    suspend fun answerPayerQr(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable shareToken: String,
        @Valid @RequestBody request: PayerQrRequest,
        exchange: ServerWebExchange
    ): ApiResponse<GuestBillSummaryResponse> {
        val summary = billSplitService.answerPayerQr(userId, shareToken, request)
        liveUpdates.afterGuestMutation(shareToken).awaitSingleOrNull()
        return summary.toApiResponse(exchange)
    }

    @PostMapping("/shared/{shareToken}/join")
    @Operation(
        operationId = "joinSharedBill",
        summary = "Join a shared bill as the signed-in user",
        description = "Uses the account name. Also how a bill's owner picks their own items. Repeating it returns the same participant."
    )
    suspend fun joinShared(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable shareToken: String,
        exchange: ServerWebExchange
    ): ApiResponse<JoinBillResponse> {
        val joined = billSplitService.joinAsUser(userId, shareToken)
        liveUpdates.afterGuestMutation(shareToken).awaitSingleOrNull()
        return joined.toApiResponse(exchange)
    }

    @PostMapping("/shared/{shareToken}/expense")
    @Operation(
        operationId = "recordSharedBillExpense",
        summary = "Add the signed-in user's part of a shared bill to their expenses",
        description = "Safe to repeat. A recorded share follows the split until the user edits that expense."
    )
    suspend fun recordShare(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable shareToken: String,
        @Valid @RequestBody request: RecordShareRequest,
        exchange: ServerWebExchange
    ): ApiResponse<GuestBillSummaryResponse> {
        val summary = billSplitService.recordShare(userId, shareToken, request)
        liveUpdates.afterGuestMutation(shareToken).awaitSingleOrNull()
        return summary.toApiResponse(exchange)
    }
}

@RestController
@RequestMapping("/guest/bills")
@Validated
@SecurityRequirements
class GuestBillController(
    private val billSplitService: BillSplitService,
    private val liveUpdates: BillLiveUpdates
) {

    @GetMapping("/{shareToken}")
    suspend fun getGuestBill(
        @PathVariable shareToken: String,
        exchange: ServerWebExchange
    ): ApiResponse<GuestBillResponse> =
        billSplitService.getGuestBill(shareToken).toApiResponse(exchange)

    @PostMapping("/{shareToken}/join")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun join(
        @PathVariable shareToken: String,
        @RequestHeader("Idempotency-Key")
        @Size(min = 1, max = 128)
        @Pattern(regexp = "[A-Za-z0-9._:-]+")
        @Parameter(
            `in` = ParameterIn.HEADER,
            description = "Required opaque join operation key. Same bill + same key + same canonical display name returns the same participant for the bill lifetime.",
            schema = Schema(minLength = 1, maxLength = 128, pattern = "[A-Za-z0-9._:-]+")
        )
        idempotencyKey: String,
        @Valid @RequestBody request: JoinBillRequest,
        exchange: ServerWebExchange
    ): ApiResponse<JoinBillResponse> {
        val joined = billSplitService.joinGuestBill(shareToken, request, idempotencyKey)
        liveUpdates.afterGuestMutation(shareToken).awaitSingleOrNull()
        return joined.toApiResponse(exchange)
    }

    @PatchMapping("/{shareToken}/picks")
    @Operation(
        operationId = "pickBillItem",
        summary = "Pick one item, change how many shares of it, or put it back",
        description = "Saved straight away. Only this person's part of this item changes, so people can tap at the same time."
    )
    suspend fun pickItem(
        @PathVariable shareToken: String,
        @Valid @RequestBody request: PickBillItemRequest,
        exchange: ServerWebExchange
    ): ApiResponse<GuestPicksResponse> {
        val picks = billSplitService.pickItem(shareToken, request)
        liveUpdates.afterGuestMutation(shareToken).awaitSingleOrNull()
        return picks.toApiResponse(exchange)
    }

    @GetMapping("/{shareToken}/picks")
    @Operation(operationId = "getGuestPicks", summary = "The items as they are now, and what this person has picked")
    suspend fun picks(
        @PathVariable shareToken: String,
        @RequestHeader("X-Participant-Token")
        @Size(min = 1, max = 128)
        @Parameter(
            `in` = ParameterIn.HEADER,
            description = "Required opaque guest participant capability token. Treat it as sensitive bearer material.",
            schema = Schema(minLength = 1, maxLength = 128)
        )
        participantToken: String,
        exchange: ServerWebExchange
    ): ApiResponse<GuestPicksResponse> =
        billSplitService.getGuestPicks(shareToken, participantToken).toApiResponse(exchange)

    @GetMapping("/{shareToken}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    @Operation(operationId = "guestBillEvents", summary = "Hear when something on a shared bill changes")
    fun guestBillEvents(@PathVariable shareToken: String, exchange: ServerWebExchange): Flux<ServerSentEvent<String>> {
        exchange.response.headers.cacheControl = "no-store"
        return liveUpdates.guestEvents(shareToken)
    }

    @GetMapping("/{shareToken}/summary")
    suspend fun summary(
        @PathVariable shareToken: String,
        @RequestHeader("X-Participant-Token")
        @Size(min = 1, max = 128)
        @Parameter(
            `in` = ParameterIn.HEADER,
            description = "Required opaque guest participant capability token. Treat it as sensitive bearer material.",
            schema = Schema(minLength = 1, maxLength = 128)
        )
        participantToken: String,
        exchange: ServerWebExchange
    ): ApiResponse<GuestBillSummaryResponse> =
        billSplitService.getGuestSummary(shareToken, participantToken).toApiResponse(exchange)
}

@RestController
@RequestMapping("/payment-qr-profiles")
class PaymentQrProfileController(private val paymentQrProfileService: PaymentQrProfileService) {

    @GetMapping
    suspend fun listProfiles(
        @AuthenticationPrincipal userId: UUID,
        exchange: ServerWebExchange
    ): ApiResponse<List<PaymentQrProfileResponse>> =
        paymentQrProfileService.listProfiles(userId).toList().toApiResponse(exchange)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createProfile(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: CreatePaymentQrProfileRequest,
        exchange: ServerWebExchange
    ): ApiResponse<PaymentQrProfileResponse> =
        paymentQrProfileService.createProfile(userId, request).toApiResponse(exchange)

    @PatchMapping("/{id}")
    suspend fun updateProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdatePaymentQrProfileRequest,
        exchange: ServerWebExchange
    ): ApiResponse<PaymentQrProfileResponse> =
        paymentQrProfileService.updateProfile(userId, id, request).toApiResponse(exchange)

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ) {
        paymentQrProfileService.deleteProfile(userId, id)
    }
}

data class ReceiptImageUploadRequest(
    @field:Schema(
        description = "Receipt image file. Supported content types: image/jpeg, image/png, image/webp. Maximum size: 10 MB.",
        type = "string",
        format = "binary",
        requiredMode = Schema.RequiredMode.REQUIRED
    )
    val file: String
)
