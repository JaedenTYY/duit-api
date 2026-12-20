package com.duit.bill

class BillNotFoundException(message: String = "Bill not found") : RuntimeException(message)
class GuestBillNotFoundException(message: String = "Bill not found or unavailable") : RuntimeException(message)
class BillExpiredException(message: String = "Bill split has expired") : RuntimeException(message)
class BillClosedException(message: String = "Bill split is closed") : RuntimeException(message)
class BillValidationException(message: String) : RuntimeException(message)
class StaleBillException(message: String = "Bill changed; refresh and review the latest split") : RuntimeException(message)
// Claims on a line would add up to more than it has, usually because someone else just took some.
class BillItemOverClaimedException(message: String = "More of this item is claimed than the receipt has") : RuntimeException(message)
class BillPaidAllocationConflictException(
    message: String = "A settled participant would be changed; mark them unpaid before changing the split"
) : RuntimeException(message)
class BillJoinIdempotencyConflictException(
    message: String = "Join Idempotency-Key was used for a different request"
) : RuntimeException(message)
class BillReconciliationRequiredException(
    message: String = "Legacy paid bill requires owner reconciliation before allocation changes"
) : RuntimeException(message)
class ParticipantNotFoundException(message: String = "Participant not found") : RuntimeException(message)
class PaymentQrProfileNotFoundException(message: String = "Payment QR profile not found") : RuntimeException(message)
