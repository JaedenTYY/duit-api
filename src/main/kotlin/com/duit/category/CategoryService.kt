package com.duit.category

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class CategoryService(
    private val categoryRepository: CategoryRepository
) {
    suspend fun list(): List<CategoryResponse> =
        categoryRepository.findAll()
            .map { it.toResponse() }
            .toList()

    suspend fun findById(id: UUID): Category? = categoryRepository.findById(id)
}
