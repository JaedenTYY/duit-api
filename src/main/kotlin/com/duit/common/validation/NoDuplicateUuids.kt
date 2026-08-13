package com.duit.common.validation

import jakarta.validation.Constraint
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.Payload
import kotlin.reflect.KClass
import java.util.UUID

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@Constraint(validatedBy = [NoDuplicateUuidsValidator::class])
annotation class NoDuplicateUuids(
    val message: String = "must not contain duplicate IDs",
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = []
)

class NoDuplicateUuidsValidator : ConstraintValidator<NoDuplicateUuids, Collection<UUID>?> {
    override fun isValid(value: Collection<UUID>?, context: ConstraintValidatorContext): Boolean {
        if (value == null) return true
        return value.size == value.toSet().size
    }
}
