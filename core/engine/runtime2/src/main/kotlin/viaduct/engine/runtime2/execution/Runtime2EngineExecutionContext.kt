package viaduct.engine.runtime2.execution

import graphql.language.FragmentDefinition
import graphql.schema.GraphQLObjectType
import viaduct.engine.api.BatchExecutionContext
import viaduct.engine.api.Caller
import viaduct.engine.api.CompleteSelectionSetOptions
import viaduct.engine.api.Engine
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ExecutionAttribution
import viaduct.engine.api.NodeEngineObjectData
import viaduct.engine.api.NodeReference
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.ResolveSelectionSetOptions
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.RootFieldReference
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.DispatcherExecutionContext
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.FieldLoader
import viaduct.engine.runtime.InternalEngineExecutionContext
import viaduct.engine.runtime.NodeDataLoader
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.RootFieldReferenceDataCarrier
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.nodeRootFieldReferenceOf
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.schema.SourceSchemaAdapter
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.mutationSelections
import viaduct.engine.runtime2.schema.subqueryFragmentFromDocument
import viaduct.errors.UnsetFieldException
import viaduct.graphql.schema.ViaductSchema

/** Engine API facade whose selection execution is owned by the active Resolution field task. */
internal class Runtime2EngineExecutionContext(
    private val delegate: EngineExecutionContext,
    private val schemas: ViaductAndGJSchema,
    private val resolutionContext: ResolutionExecutionContext,
    private val selectionForestFactory: SelectionForestFactory,
) : EngineExecutionContext by delegate,
    InternalEngineExecutionContext,
    DispatcherExecutionContext {
    override fun forBatch(invocationContexts: Map<Any, EngineExecutionContext>): EngineExecutionContext = Runtime2BatchExecutionContext(this, invocationContexts)

    override val executionHandle: EngineExecutionContext.ExecutionHandle by lazy {
        Runtime2ExecutionHandle(delegate.engine, schemas, resolutionContext, selectionForestFactory, delegate as? Runtime2NodeLoaderContext)
    }

    override fun fieldDataLoader(resolver: FieldResolverExecutor): FieldLoader =
        requireNotNull(delegate as? DispatcherExecutionContext) {
            "Dispatcher invocation requires a DispatcherExecutionContext"
        }.fieldDataLoader(resolver)

    override fun nodeDataLoader(resolver: NodeResolverExecutor): NodeDataLoader =
        requireNotNull(delegate as? Runtime2NodeLoaderContext) {
            "Node dispatch requires a Runtime2NodeLoaderContext"
        }.nodeDataLoader(resolver, resolutionContext)

    fun sharesNodeLookups(
        isBatching: Boolean,
        metadata: ResolverMetadata
    ): Boolean = (delegate as? Runtime2NodeLoaderContext)?.sharesNodeLookups(isBatching, metadata, resolutionContext) == true

    /** The nearest producer in [registry]. A producer it does not know is skipped, as in the `runtime` engine. */
    fun findCaller(registry: DispatcherRegistry): Caller? =
        resolutionContext.producingResolvers.firstNotNullOfOrNull { (typeName, fieldName) ->
            val metadata = if (fieldName == null) {
                registry.getNodeResolverDispatcher(typeName)?.resolverMetadata
            } else {
                registry.getFieldResolverDispatcher(typeName, fieldName)?.resolverMetadata
            }
            metadata?.let { Caller(it.tenantMetadata?.name, typeName, fieldName) }
        }

    override suspend fun resolveSelectionSet(
        selectionSet: EngineSelectionSet,
        options: ResolveSelectionSetOptions,
    ): EngineObjectData.Sync {
        return (executionHandle as Runtime2ExecutionHandle).resolveSelectionSet(selectionSet, options)
    }

    override fun createNodeReference(
        id: String,
        graphQLObjectType: GraphQLObjectType,
    ): NodeReference = runtime2NodeReferenceOf(schemas.loweredSchema, id, graphQLObjectType)

    override fun createRootFieldReference(
        rootFieldPath: List<String>,
        type: GraphQLObjectType,
        args: Map<String, Any?>,
    ): RootFieldReference = runtime2RootFieldReferenceOf(schemas.loweredSchema, rootFieldPath, type, args)
}

private class Runtime2BatchExecutionContext(
    private val delegate: Runtime2EngineExecutionContext,
    private val invocationContexts: Map<Any, EngineExecutionContext>,
) : InternalEngineExecutionContext by delegate,
    BatchExecutionContext,
    DispatcherExecutionContext {
    override val executionHandle: EngineExecutionContext.ExecutionHandle? = null
    override val fieldScope: EngineExecutionContext.FieldExecutionScope = EmptyFieldExecutionScope

    override fun fieldDataLoader(resolver: FieldResolverExecutor): FieldLoader = delegate.fieldDataLoader(resolver)

    override fun nodeDataLoader(resolver: NodeResolverExecutor): NodeDataLoader = delegate.nodeDataLoader(resolver)

    override fun invocationContextFor(selector: Any): EngineExecutionContext =
        checkNotNull(invocationContexts[selector]) {
            "No invocation context was captured for selector $selector"
        }

    override suspend fun resolveSelectionSet(
        selectionSet: EngineSelectionSet,
        options: ResolveSelectionSetOptions,
    ): EngineObjectData.Sync = error("Batch selection execution requires invocationContextFor(selector)")

    override suspend fun completeSelectionSet(
        selectionSet: RequiredSelectionSet,
        arguments: Map<String, Any?>,
        options: CompleteSelectionSetOptions,
    ): graphql.ExecutionResult = throw UnsupportedOperationException("Engine2 does not yet support completeSelectionSet")
}

internal object EmptyFieldExecutionScope : EngineExecutionContext.FieldExecutionScope {
    override val fragments = emptyMap<String, FragmentDefinition>()
    override val variables = emptyMap<String, Any?>()
    override val resolutionPolicy = ResolutionPolicy.STANDARD
    override val attribution = ExecutionAttribution.DEFAULT
}

internal fun runtime2NodeReferenceOf(
    schema: ViaductSchema,
    id: String,
    type: GraphQLObjectType,
): NodeReference =
    Runtime2NodeReference(
        id = id,
        type = type,
        referenceData = nodeRootFieldReferenceOf(
            queryNode = schema.requireObjectField("Query", "node"),
            type = schema.requireType(type.name) as ViaductSchema.Object,
            id = id,
        ),
    )

internal fun runtime2RootFieldReferenceOf(
    schema: ViaductSchema,
    rootFieldPath: List<String>,
    type: GraphQLObjectType,
    args: Map<String, Any?>,
): RootFieldReference =
    Runtime2RootFieldReference(
        rootFieldPath = rootFieldPath.toList(),
        type = type,
        args = args.toMap(),
        referenceData = SourceSchemaAdapter(schema).lowerRootFieldReference(rootFieldPath, type.name, args),
    )

private class Runtime2NodeReference(
    override val id: String,
    override val type: GraphQLObjectType,
    override val referenceData: RootFieldReferenceData,
) : NodeReference, NodeEngineObjectData, RootFieldReferenceDataCarrier {
    override suspend fun fetch(selection: String): Any? {
        if (selection == "id") return id
        throw UnsetFieldException(selection, type, "Only id can be read on an unresolved node reference")
    }

    override suspend fun fetchOrNull(selection: String): Any? = if (selection == "id") id else null

    override suspend fun fetchSelections(): Iterable<String> = listOf("id")
}

private class Runtime2RootFieldReference(
    override val rootFieldPath: List<String>,
    override val type: GraphQLObjectType,
    override val args: Map<String, Any?>,
    override val referenceData: RootFieldReferenceData,
) : RootFieldReference, EngineObjectData, RootFieldReferenceDataCarrier {
    override suspend fun fetch(selection: String): Any? = throw UnsetFieldException(selection, type, "Fields cannot be read on an unresolved root-field reference")

    override suspend fun fetchOrNull(selection: String): Any? = null

    override suspend fun fetchSelections(): Iterable<String> = emptyList()
}

/** Invocation-local capability used by [Engine] nested-execution methods. */
internal class Runtime2ExecutionHandle(
    val engine: Engine,
    private val schemas: ViaductAndGJSchema,
    private val resolutionContext: ResolutionExecutionContext,
    private val selectionForestFactory: SelectionForestFactory,
    private val nodeLoaderContext: Runtime2NodeLoaderContext?,
) : EngineExecutionContext.ExecutionHandle {
    suspend fun resolveSelectionSet(
        selectionSet: EngineSelectionSet,
        options: ResolveSelectionSetOptions,
    ): EngineObjectData.Sync {
        val rootType = when (options.operationType) {
            Engine.OperationType.QUERY -> schemas.loweredSchema.requireQueryTypeDef()
            Engine.OperationType.MUTATION -> requireNotNull(schemas.loweredSchema.mutationTypeDef) {
                "Cannot execute mutation selections without a Mutation root"
            }
        }
        require(selectionSet.type == rootType.name) {
            "Cannot execute selections with type ${selectionSet.type} on schema root type ${rootType.name}"
        }
        val fragment =
            schemas.subqueryFragmentFromDocument(
                document = selectionSet.toFragment().parsedDocument,
                variableBindings = selectionSet.variables,
                selectionForestFactory = selectionForestFactory,
            ).fragment
        val selections = fragment.materializeSelections
        return when (options.operationType) {
            Engine.OperationType.QUERY -> resolutionContext.resolveSelectionSet(selections)
            Engine.OperationType.MUTATION -> {
                try {
                    resolutionContext.resolveMutationSelectionSet(
                        selections,
                        selections.mutationSelections(schemas.loweredSchema, rootType, selectionForestFactory),
                    )
                } finally {
                    nodeLoaderContext?.discardNodeLoaders()
                }
            }
        }
    }
}
