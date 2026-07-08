package com.duit.bill

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import jakarta.validation.Valid
import kotlinx.coroutines.flow.toList
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.FilePart
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/bills")
class BillController(private val billSplitService: BillSplitService) {

    @PostMapping("/from-receipt")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createFromReceipt(
        @AuthenticationPrincipal userId: UUID,
        @RequestPart("file") file: FilePart
    ): ApiResponse<BillResponse> =
        billSplitService.createFromReceipt(userId, file).toApiResponse()

    @GetMapping("/{id}")
    suspend fun getBill(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ): ApiResponse<BillResponse> =
        billSplitService.getOwnerBill(userId, id).toApiResponse()

    @GetMapping("/{id}/participants")
    suspend fun getParticipants(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ): ApiResponse<List<BillParticipantResponse>> =
        billSplitService.getParticipants(userId, id).toApiResponse()

    @PostMapping("/{id}/mark-paid")
    suspend fun markPaid(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @RequestBody request: MarkPaidRequest
    ): ApiResponse<BillParticipantResponse> =
        billSplitService.markPaid(userId, id, request).toApiResponse()

    @PatchMapping("/{id}/payment-qr-profile")
    suspend fun setPaymentQrProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @RequestBody request: BillPaymentQrProfileRequest
    ): ApiResponse<BillResponse> =
        billSplitService.setPaymentQrProfile(userId, id, request).toApiResponse()
}

@RestController
@RequestMapping("/guest/bills")
class GuestBillController(private val billSplitService: BillSplitService) {

    @GetMapping("/{shareToken}")
    suspend fun getGuestBill(
        @PathVariable shareToken: String
    ): ApiResponse<GuestBillResponse> =
        billSplitService.getGuestBill(shareToken).toApiResponse()

    @PostMapping("/{shareToken}/join")
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun join(
        @PathVariable shareToken: String,
        @Valid @RequestBody request: JoinBillRequest
    ): ApiResponse<JoinBillResponse> =
        billSplitService.joinGuestBill(shareToken, request).toApiResponse()

    @PostMapping("/{shareToken}/items")
    suspend fun selectItems(
        @PathVariable shareToken: String,
        @Valid @RequestBody request: SelectBillItemsRequest
    ): ApiResponse<GuestBillSummaryResponse> =
        billSplitService.selectGuestItems(shareToken, request).toApiResponse()

    @GetMapping("/{shareToken}/summary")
    suspend fun summary(
        @PathVariable shareToken: String,
        @RequestHeader("X-Participant-Token") participantToken: String
    ): ApiResponse<GuestBillSummaryResponse> =
        billSplitService.getGuestSummary(shareToken, participantToken).toApiResponse()
}

@RestController
@RequestMapping("/payment-qr-profiles")
class PaymentQrProfileController(private val paymentQrProfileService: PaymentQrProfileService) {

    @GetMapping
    suspend fun listProfiles(
        @AuthenticationPrincipal userId: UUID
    ): ApiResponse<List<PaymentQrProfileResponse>> =
        paymentQrProfileService.listProfiles(userId).toList().toApiResponse()

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    suspend fun createProfile(
        @AuthenticationPrincipal userId: UUID,
        @Valid @RequestBody request: CreatePaymentQrProfileRequest
    ): ApiResponse<PaymentQrProfileResponse> =
        paymentQrProfileService.createProfile(userId, request).toApiResponse()

    @PatchMapping("/{id}")
    suspend fun updateProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID,
        @Valid @RequestBody request: UpdatePaymentQrProfileRequest
    ): ApiResponse<PaymentQrProfileResponse> =
        paymentQrProfileService.updateProfile(userId, id, request).toApiResponse()

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteProfile(
        @AuthenticationPrincipal userId: UUID,
        @PathVariable id: UUID
    ) {
        paymentQrProfileService.deleteProfile(userId, id)
    }
}
