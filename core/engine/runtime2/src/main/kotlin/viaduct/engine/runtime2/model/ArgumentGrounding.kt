package viaduct.engine.runtime2.model

import viaduct.graphql.schema.ViaductSchema

/** Grounds this argument tuple using [variableBindingFor] for each variable instance. */
fun Arguments.groundWithVariables(
    expectedField: ViaductSchema.Field,
    variableBindingFor: (Arguments.Variable) -> VariableBinding,
): Arguments.Ground {
    if (this == Arguments.Error) return Arguments.Error
    return groundedArguments(expectedField) { value, typeExpr ->
        value.groundWithVariables(typeExpr, variableBindingFor)
    }
}

/** Suspends while [variableBindingFor] supplies each variable instance, then grounds this argument tuple. */
suspend fun Arguments.fetchGroundWithVariables(
    expectedField: ViaductSchema.Field,
    variableBindingFor: suspend (Arguments.Variable) -> VariableBinding,
): Arguments.Ground {
    if (this == Arguments.Error) return Arguments.Error
    return groundedArguments(expectedField) { value, typeExpr ->
        value.fetchGroundWithVariables(typeExpr, variableBindingFor)
    }
}

private inline fun Arguments.groundedArguments(
    expectedField: ViaductSchema.Field,
    ground: (ArgumentExpression?, ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>) -> VariableBinding,
): Arguments.Ground {
    val fields = linkedMapOf<String, EngineInputData?>()
    fieldExpressions().forEach { (name, value) ->
        val typeExpr = expectedField.requireArg(name).inputType
        when (val variableBinding = ground(value, typeExpr)) {
            VariableBinding.Error -> return Arguments.Error
            is VariableBinding.Input -> fields[name] = variableBinding.value
        }
    }
    return argumentsOfGround(fields)
}

private fun ArgumentExpression?.groundWithVariables(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    variableBindingFor: (Arguments.Variable) -> VariableBinding,
): VariableBinding {
    if (this == null) return VariableBinding.of(null)
    if (this == ArgumentResolutionError) return VariableBinding.Error
    if (this is Arguments.Variable) {
        check(isInstantiated) {
            "Variable template $this must be instantiated before it can be grounded"
        }
        return variableBindingFor(this).coerceTo(expectedType)
    }

    val elementType = expectedType.unwrapList()
    if (elementType != null) {
        val grounded = mutableListOf<EngineInputData?>()
        for (value in this as List<*>) {
            when (val variableBinding = value.groundWithVariables(elementType, variableBindingFor)) {
                VariableBinding.Error -> return VariableBinding.Error
                is VariableBinding.Input -> grounded += variableBinding.value
            }
        }
        return VariableBinding.of(grounded.toList())
    }
    return when (val type = expectedType.baseTypeDef) {
        is ViaductSchema.Input -> {
            val grounded = linkedMapOf<String, EngineInputData?>()
            toStringKeyedArgumentMap().forEach { (name, value) ->
                val fieldType = type.requireField(name).inputType
                when (val variableBinding = value.groundWithVariables(fieldType, variableBindingFor)) {
                    VariableBinding.Error -> return VariableBinding.Error
                    is VariableBinding.Input -> grounded[name] = variableBinding.value
                }
            }
            VariableBinding.of(grounded.toMap())
        }
        else -> groundScalar(expectedType, variableBindingFor)
    }
}

private suspend fun ArgumentExpression?.fetchGroundWithVariables(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    variableBindingFor: suspend (Arguments.Variable) -> VariableBinding,
): VariableBinding {
    if (this == null) return VariableBinding.of(null)
    if (this == ArgumentResolutionError) return VariableBinding.Error
    if (this is Arguments.Variable) {
        check(isInstantiated) {
            "Variable template $this must be instantiated before it can be grounded"
        }
        return variableBindingFor(this).coerceTo(expectedType)
    }

    val elementType = expectedType.unwrapList()
    if (elementType != null) {
        val grounded = mutableListOf<EngineInputData?>()
        for (value in this as List<*>) {
            when (val variableBinding = value.fetchGroundWithVariables(elementType, variableBindingFor)) {
                VariableBinding.Error -> return VariableBinding.Error
                is VariableBinding.Input -> grounded += variableBinding.value
            }
        }
        return VariableBinding.of(grounded.toList())
    }
    return when (val type = expectedType.baseTypeDef) {
        is ViaductSchema.Input -> {
            val grounded = linkedMapOf<String, EngineInputData?>()
            for ((name, value) in toStringKeyedArgumentMap()) {
                val fieldType = type.requireField(name).inputType
                when (val variableBinding = value.fetchGroundWithVariables(fieldType, variableBindingFor)) {
                    VariableBinding.Error -> return VariableBinding.Error
                    is VariableBinding.Input -> grounded[name] = variableBinding.value
                }
            }
            VariableBinding.of(grounded.toMap())
        }
        else -> groundScalar(expectedType) { variable -> variableBindingFor(variable) }
    }
}

private inline fun ArgumentExpression.groundScalar(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    variableBindingFor: (Arguments.Variable) -> VariableBinding,
): VariableBinding {
    if (!containsVariable()) return VariableBinding.of(toEngineInputData(expectedType, this))
    val variableBindings = linkedMapOf<Arguments.Variable, EngineInputData?>()
    for (variable in containedVariables()) {
        check(variable.isInstantiated) {
            "Variable template $variable must be instantiated before it can be grounded"
        }
        when (val variableBinding = variableBindingFor(variable)) {
            VariableBinding.Error -> return VariableBinding.Error
            is VariableBinding.Input -> variableBindings[variable] = variableBinding.value
        }
    }
    return VariableBinding.of(toEngineInputData(expectedType, substituteJsonVariables(variableBindings)))
}

private fun VariableBinding.coerceTo(expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>): VariableBinding =
    when (this) {
        VariableBinding.Error -> this
        is VariableBinding.Input ->
            VariableBinding.of(coerceVariableInput(expectedType, value))
    }

private fun coerceVariableInput(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    value: EngineInputData?,
): EngineInputData? {
    if (value == null) return toEngineInputData(expectedType, null)

    val elementType = expectedType.unwrapList()
        ?: return toEngineInputData(expectedType, value)
    return if (value is List<*>) {
        value.map { element -> coerceVariableInput(elementType, element) }
    } else {
        listOf(coerceVariableInput(elementType, value))
    }
}
