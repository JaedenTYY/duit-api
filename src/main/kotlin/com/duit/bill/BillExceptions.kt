package com.duit.bill

class BillUploadException(message: String) : RuntimeException(message)

class BillOcrException(message: String, cause: Throwable) : RuntimeException(message, cause)

class InvalidBillReceiptException(message: String, cause: Throwable) : RuntimeException(message, cause)
