package com.duit.category

import kotlinx.coroutines.reactor.asFlux
import reactor.core.publisher.Flux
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

    fun findByIds(ids: Set<UUID>): Flux<Category> =
        if (ids.isEmpty()) Flux.empty() else categoryRepository.findAllById(ids).asFlux()

    suspend fun findById(id: UUID): Category? = categoryRepository.findById(id)
}
