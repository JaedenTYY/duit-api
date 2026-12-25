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
        validateQrImage(request.qrImageUrl)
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

        validateQrImage(request.qrImageUrl)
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

    // Owners upload their own bank QR as a small data URL; Duit only stores and shows it.
    // shortcut: the image lives in payment_qr_profiles.qr_image_url (TEXT), move to blob storage if images grow.
    internal fun validateQrImage(qrImageUrl: String?) {
        val value = qrImageUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (value.length > MAX_QR_IMAGE_LENGTH) throw BillValidationException("The QR image is too large")
        if (!value.startsWith("https://") && !Regex(QR_DATA_URL).matches(value)) {
            throw BillValidationException("The QR image must be a PNG, JPEG or WebP picture")
        }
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

internal const val MAX_QR_IMAGE_LENGTH = 200_000
internal const val QR_DATA_URL = "^data:image/(png|jpeg|webp);base64,[A-Za-z0-9+/]+={0,2}$"
