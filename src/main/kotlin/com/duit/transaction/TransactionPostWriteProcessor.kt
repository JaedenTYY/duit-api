package com.duit.transaction

interface TransactionPostWriteProcessor {
    suspend fun process(transaction: Transaction)
}
