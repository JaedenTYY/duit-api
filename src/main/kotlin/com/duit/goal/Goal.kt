package com.duit.goal

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class GoalType {
    BUDGET, SAVING
}

@Table("goals")
data class Goal(
    @Id
    val id: UUID? = null,
    
    @Column("user_id")
    val userId: UUID,
    
    val type: GoalType,
    
    val name: String,
    
    @Column("target_amount")
    val targetAmount: BigDecimal,
    
    @Column("current_amount")
    val currentAmount: BigDecimal = BigDecimal.ZERO,
    
    val currency: String = "MYR",
    
    @Column("category_id")
    val categoryId: UUID? = null,
    
    @Column("start_date")
    val startDate: LocalDate,
    
    @Column("end_date")
    val endDate: LocalDate? = null,
    
    @Column("created_at")
    val createdAt: Instant = Instant.now(),
    
    @Column("updated_at")
    val updatedAt: Instant = Instant.now()
)
