package com.duit.user

import org.springframework.stereotype.Service
import java.util.UUID

/** Lets other features show a user's name without reaching into the users table. */
@Service
class UserDirectory(private val users: UserRepository) {
    suspend fun fullName(userId: UUID): String? = users.findById(userId)?.fullName?.trim()?.ifEmpty { null }
}
