package com.duit.category

import org.springframework.data.repository.kotlin.CoroutineCrudRepository
import java.util.UUID

interface CategoryRepository : CoroutineCrudRepository<Category, UUID> {
    suspend fun findByName(name: String): Category?
}
