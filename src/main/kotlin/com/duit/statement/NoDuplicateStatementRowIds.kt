package com.duit.statement

import jakarta.validation.Constraint
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.Payload
import kotlin.reflect.KClass

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@Constraint(validatedBy = [NoDuplicateStatementRowIdsValidator::class])
annotation class NoDuplicateStatementRowIds(
    val message: String = "must not contain duplicate statement row IDs",
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = []
)

class NoDuplicateStatementRowIdsValidator :
    ConstraintValidator<NoDuplicateStatementRowIds, Collection<ConfirmStatementRow>?> {
    override fun isValid(value: Collection<ConfirmStatementRow>?, context: ConstraintValidatorContext): Boolean {
        if (value == null) return true
        val rowIds = value.map { it.rowId }
        return rowIds.size == rowIds.toSet().size
    }
}
