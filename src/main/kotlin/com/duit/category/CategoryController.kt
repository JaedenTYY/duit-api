package com.duit.category

import com.duit.common.ApiResponse
import com.duit.common.toApiResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import java.util.UUID

@RestController
@RequestMapping("/categories")
class CategoryController(private val categoryRepository: CategoryRepository) {

    @GetMapping
    suspend fun listCategories(exchange: ServerWebExchange): ApiResponse<List<CategoryResponse>> =
        categoryRepository.findAll()
            .map { it.toResponse() }
            .toList()
            .toApiResponse(exchange)
}

data class CategoryResponse(
    val id: UUID,
    val name: String,
    val icon: String?,
    val color: String?
)

fun Category.toResponse() = CategoryResponse(
    id = id ?: error("Category ID must not be null"),
    name = name,
    icon = icon,
    color = color
)
