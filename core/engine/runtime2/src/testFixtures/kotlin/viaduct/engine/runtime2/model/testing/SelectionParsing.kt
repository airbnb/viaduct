package viaduct.engine.runtime2.model.testing

import graphql.language.FragmentDefinition
import graphql.language.Node
import graphql.language.VariableReference
import graphql.parser.Parser
import viaduct.engine.runtime2.model.EngineInputData
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.schema.GJSelectionParser
import viaduct.engine.runtime2.schema.UnboundVariables
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.graphql.schema.ViaductSchema

fun ViaductAndGJSchema.fragmentFrom(
    source: String,
    variableBindings: Map<String, EngineInputData?> = emptyMap(),
    variableField: ViaductSchema.ObjectField? = null,
    variableTarget: ResolverTarget? = null,
    preserveSourceResponseKeys: Boolean = false,
): Fragment =
    GJSelectionParser(
        sourceSchema = graphQLSchema,
        schema = loweredSchema,
        variableBindings = variableBindings,
        unboundVariables =
            UnboundVariables.of(
                variableTarget ?: variableField?.let(ResolverTarget::FieldValueResolverTarget) ?: fixtureVariableTarget(source, variableBindings),
            ),
        preserveSourceResponseKeys = preserveSourceResponseKeys,
        selectionForestFactory = SelectionForestFactory(),
    ).specSelectionsFrom(Parser.parse(source)).fragment

private fun ViaductAndGJSchema.fixtureVariableTarget(
    source: String,
    variableBindings: Map<String, EngineInputData?>,
): ResolverTarget? {
    val document = Parser.parse(source)
    if (!document.hasUnboundVariable(variableBindings)) return null
    val definition = document.definitions.singleOrNull() as? FragmentDefinition
        ?: throw IllegalArgumentException("Expected exactly one named fragment definition")
    val type = loweredSchema.requireType(definition.typeCondition.name) as ViaductSchema.CompositeTypeDef
    return ResolverTarget.FieldValueResolverTarget(type.possibleObjectTypes.first().fields.first())
}

private fun Node<*>.hasUnboundVariable(variableBindings: Map<String, EngineInputData?>): Boolean =
    (this is VariableReference && name !in variableBindings) || children.any {
        it.hasUnboundVariable(variableBindings)
    }

/** Constructs the model-only empty fragment that GraphQL text cannot express. */
fun Assumptions.emptyFragmentOf(typeName: String): Fragment = schema.emptyFragmentOf(typeName)
