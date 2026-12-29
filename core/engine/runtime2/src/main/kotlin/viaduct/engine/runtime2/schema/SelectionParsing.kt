package viaduct.engine.runtime2.schema

import graphql.GraphQLContext
import graphql.execution.CoercedVariables
import graphql.execution.RawVariables
import graphql.execution.ValuesResolver
import graphql.language.Document
import graphql.language.FragmentDefinition
import graphql.language.OperationDefinition
import graphql.parser.Parser
import graphql.schema.GraphQLSchema
import graphql.validation.Validator
import java.util.Locale
import viaduct.engine.runtime2.model.EngineInputData
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.OperationSelections
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.graphql.schema.ViaductSchema

/**
 * A fragment-variable binding value before conversion to canonical [EngineInputData] for the expected schema type.
 * It may contain external input forms, previously coerced values, or values already in canonical engine form.
 */
typealias BoundInputData = Any

fun ViaductAndGJSchema.selectionsFrom(fragment: String): Pair<ViaductSchema.CompositeTypeDef, SelectionForest> = selectionParser().selectionsFrom(fragment)

/**
 * Decodes one post-validation query or mutation operation with already-coerced operation variables.
 *
 * Delivery-only `@defer` directives are transparent to runtime2 so deferred selections remain part of
 * full-operation demand. Named fragment spreads are inlined while decoding.
 */
fun Assumptions.selectionsFrom(
    sourceSchema: GraphQLSchema,
    operation: OperationDefinition,
    variables: CoercedVariables,
    graphQLContext: GraphQLContext = GraphQLContext.getDefault(),
    locale: Locale = Locale.getDefault(),
    fragmentsByName: Map<String, FragmentDefinition> = emptyMap(),
): OperationSelections =
    GJSelectionParser(sourceSchema, schema, emptyMap(), selectionForestFactory)
        .selectionsFrom(operation, variables, graphQLContext, locale, fragmentsByName)

/** Parses and decodes one validated query or mutation operation with raw request variables. */
fun ViaductAndGJSchema.operationSelectionsFrom(
    documentSource: String,
    variables: Map<String, Any?> = emptyMap(),
    operationName: String? = null,
    graphQLContext: GraphQLContext = GraphQLContext.getDefault(),
    locale: Locale = Locale.getDefault(),
): OperationSelections {
    val document = Parser.parse(documentSource)
    val errors = Validator().validateDocument(graphQLSchema, document, locale)
    require(errors.isEmpty()) {
        errors.joinToString(
            prefix = "Invalid GraphQL document: ",
            separator = "; ",
        ) { it.message }
    }
    val operations = document.getDefinitionsOfType(OperationDefinition::class.java)
    val fragmentsByName =
        document
            .getDefinitionsOfType(FragmentDefinition::class.java)
            .associateBy { fragment -> fragment.name }
    val operation =
        if (operationName == null) {
            require(operations.size == 1) {
                "An operation name is required for a document containing multiple operations"
            }
            operations.single()
        } else {
            operations.singleOrNull { it.name == operationName }
                ?: throw IllegalArgumentException("Unknown operation: $operationName")
        }
    @Suppress("UNCHECKED_CAST")
    val rawVariables = RawVariables.of(variables as Map<String, Any>)
    val coercedVariables =
        ValuesResolver.coerceVariableValues(
            graphQLSchema,
            operation.variableDefinitions,
            rawVariables,
            graphQLContext,
            locale,
        )
    return selectionParser().selectionsFrom(
        operation,
        coercedVariables,
        graphQLContext,
        locale,
        fragmentsByName,
    )
}

/** Decodes an operation like [operationSelectionsFrom] for a caller that needs ordinary query demand; rejects mutations. */
fun ViaductAndGJSchema.querySelectionsFrom(
    documentSource: String,
    variables: Map<String, Any?> = emptyMap(),
    operationName: String? = null,
    graphQLContext: GraphQLContext = GraphQLContext.getDefault(),
    locale: Locale = Locale.getDefault(),
): SelectionForest =
    when (val selections = operationSelectionsFrom(documentSource, variables, operationName, graphQLContext, locale)) {
        is SelectionForest -> selections
        is MutationSelectionForest -> throw IllegalArgumentException("Expected a query, but the operation is a mutation")
    }

/** Variable bindings accept external or canonical scalar inputs; unbound fragment variables require an explicit owner. */
fun ViaductAndGJSchema.materializeSelectionsFrom(
    source: String,
    variableBindings: Map<String, BoundInputData?> = emptyMap(),
    variableField: ViaductSchema.ObjectField? = null,
    variableTarget: ResolverTarget? = null,
    preserveSourceResponseKeys: Boolean = false,
): Pair<ViaductSchema.CompositeTypeDef, MaterializeSelectionForest> =
    GJSelectionParser(
        sourceSchema = graphQLSchema,
        schema = loweredSchema,
        variableBindings = variableBindings,
        selectionForestFactory = SelectionForestFactory(),
        unboundVariables =
            UnboundVariables.of(variableTarget ?: variableField?.let(ResolverTarget::FieldValueResolverTarget)),
        preserveSourceResponseKeys = preserveSourceResponseKeys,
    ).materializeSelectionsFrom(source)

internal fun ViaductAndGJSchema.specFragmentFromDocument(
    document: Document,
    selectionForestFactory: SelectionForestFactory,
    variableBindings: Map<String, BoundInputData?> = emptyMap(),
    variableField: ViaductSchema.ObjectField? = null,
    variableTarget: ResolverTarget? = null,
): ParsedSpecFragment =
    GJSelectionParser(
        sourceSchema = graphQLSchema,
        schema = loweredSchema,
        variableBindings = variableBindings,
        selectionForestFactory = selectionForestFactory,
        unboundVariables = UnboundVariables.of(variableTarget ?: variableField?.let(ResolverTarget::FieldValueResolverTarget)),
        preserveSourceResponseKeys = true,
    ).specSelectionsFrom(document)

/** Decodes a `ctx.query` or `ctx.mutation` selection; a variable missing from [variableBindings] is one the caller left out. */
internal fun ViaductAndGJSchema.subqueryFragmentFromDocument(
    document: Document,
    variableBindings: Map<String, BoundInputData?>,
    selectionForestFactory: SelectionForestFactory,
): ParsedSpecFragment =
    GJSelectionParser(
        sourceSchema = graphQLSchema,
        schema = loweredSchema,
        variableBindings = variableBindings,
        selectionForestFactory = selectionForestFactory,
        unboundVariables = UnboundVariables.LeftOut,
        preserveSourceResponseKeys = true,
    ).specSelectionsFrom(document)

/** Schema-only decoding has no reasoning world, so each call uses an isolated factory. */
private fun ViaductAndGJSchema.selectionParser(): GJSelectionParser =
    GJSelectionParser(
        sourceSchema = graphQLSchema,
        schema = loweredSchema,
        variableBindings = emptyMap(),
        selectionForestFactory = SelectionForestFactory(),
    )
