package com.duit.bill

class BillNotFoundException(message: String = "Bill not found") : RuntimeException(message)
class GuestBillNotFoundException(message: String = "Bill not found or unavailable") : RuntimeException(message)
class BillExpiredException(message: String = "Bill split has expired") : RuntimeException(message)
class BillValidationException(message: String) : RuntimeException(message)
class ParticipantNotFoundException(message: String = "Participant not found") : RuntimeException(message)
class PaymentQrProfileNotFoundException(message: String = "Payment QR profile not found") : RuntimeException(message)
