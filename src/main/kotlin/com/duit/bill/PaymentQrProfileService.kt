package com.duit.bill

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.duit.privacy.DeletionGuard

@Service
class PaymentQrProfileService(
    private val paymentQrProfileRepository: PaymentQrProfileRepository,
    private val integrityRepository: BillIntegrityRepository,
    private val deletionGuard: DeletionGuard
) {
    fun listProfiles(userId: UUID) =
        paymentQrProfileRepository.findByUserIdOrderByCreatedAtDesc(userId).map { it.toResponse() }

    @Transactional
    suspend fun createProfile(userId: UUID, request: CreatePaymentQrProfileRequest): PaymentQrProfileResponse {
        deletionGuard.ensureActiveSuspend(userId)
        integrityRepository.lockUser(userId)
        validateQrContent(request.qrImageUrl, request.qrPayload)
        if (request.isDefault) {
            paymentQrProfileRepository.clearDefaultForUser(userId)
        }

        return paymentQrProfileRepository.save(
            PaymentQrProfile(
                userId = userId,
                provider = request.provider.trim(),
                displayName = request.displayName.trim(),
                qrImageUrl = request.qrImageUrl?.trim(),
                qrPayload = request.qrPayload?.trim(),
                isDefault = request.isDefault
            )
        ).toResponse()
    }

    @Transactional
    suspend fun updateProfile(
        userId: UUID,
        profileId: UUID,
        request: UpdatePaymentQrProfileRequest
    ): PaymentQrProfileResponse {
        deletionGuard.ensureActiveSuspend(userId)
        integrityRepository.lockUser(userId)
        val existing = paymentQrProfileRepository.findByIdAndUserId(profileId, userId)
            ?: throw PaymentQrProfileNotFoundException()

        val nextQrImageUrl = request.qrImageUrl?.trim() ?: existing.qrImageUrl
        val nextQrPayload = request.qrPayload?.trim() ?: existing.qrPayload
        validateQrContent(nextQrImageUrl, nextQrPayload)

        if (request.isDefault == true) {
            paymentQrProfileRepository.clearDefaultForUser(userId)
        }

        return paymentQrProfileRepository.save(
            existing.copy(
                provider = request.provider?.trim() ?: existing.provider,
                displayName = request.displayName?.trim() ?: existing.displayName,
                qrImageUrl = nextQrImageUrl,
                qrPayload = nextQrPayload,
                isDefault = request.isDefault ?: existing.isDefault
            )
        ).toResponse()
    }

    @Transactional
    suspend fun deleteProfile(userId: UUID, profileId: UUID) {
        deletionGuard.ensureActiveSuspend(userId)
        integrityRepository.lockUser(userId)
        val existing = paymentQrProfileRepository.findByIdAndUserId(profileId, userId)
            ?: throw PaymentQrProfileNotFoundException()
        paymentQrProfileRepository.delete(existing)
    }

    suspend fun defaultOrSelectedProfile(userId: UUID, profileId: UUID?): PaymentQrProfile? {
        if (profileId != null) {
            return paymentQrProfileRepository.findByIdAndUserId(profileId, userId)
                ?: throw PaymentQrProfileNotFoundException()
        }
        return paymentQrProfileRepository.findFirstByUserIdAndIsDefaultTrue(userId)
    }

    private fun validateQrContent(qrImageUrl: String?, qrPayload: String?) {
        if (qrImageUrl.isNullOrBlank() && qrPayload.isNullOrBlank()) {
            throw BillValidationException("Either qrImageUrl or qrPayload is required")
        }
    }
}

fun PaymentQrProfile.toResponse() = PaymentQrProfileResponse(
    id = requireNotNull(id) { "Persisted payment QR profile must have an ID" },
    provider = provider,
    displayName = displayName,
    qrImageUrl = qrImageUrl,
    qrPayload = qrPayload,
    isDefault = isDefault,
    createdAt = createdAt
)

fun PaymentQrProfile.toGuestResponse() = GuestPaymentQrProfileResponse(
    provider = provider,
    displayName = displayName,
    qrImageUrl = qrImageUrl,
    qrPayload = qrPayload
)
