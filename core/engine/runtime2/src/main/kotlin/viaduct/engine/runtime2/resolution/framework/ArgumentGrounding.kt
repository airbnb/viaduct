package viaduct.engine.runtime2.resolution.framework

import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.groundWithVariables
import viaduct.graphql.schema.ViaductSchema

/** Grounds this argument tuple using the variable bindings currently completed in [operation]. */
internal fun Arguments.instantiateVariableBindings(
    operation: SharedOperationContext<*>,
    expectedField: ViaductSchema.Field,
): Arguments.Ground =
    groundWithVariables(expectedField) { variable ->
        operation.variableBindings.getBinding(requireNotNull(variable.instanceId))
    }
