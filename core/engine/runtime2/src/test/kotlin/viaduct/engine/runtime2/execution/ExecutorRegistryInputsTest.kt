@file:Suppress("DEPRECATION")

package viaduct.engine.runtime2.execution

import graphql.ExceptionWhileDataFetching
import graphql.ExecutionInput
import graphql.ExecutionResult
import graphql.GraphQL
import graphql.language.FragmentDefinition
import graphql.parser.Parser
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLOutputType
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.await
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import viaduct.engine.api.Caller
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ExecutionAttribution
import viaduct.engine.api.FromArgument
import viaduct.engine.api.FromFieldVariablesResolver
import viaduct.engine.api.NodeEngineObjectData
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.ResolverType
import viaduct.engine.api.TenantModuleMetadata
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.instrumentation.resolver.ViaductResolverInstrumentation
import viaduct.engine.api.invocationContextFor
import viaduct.engine.api.mocks.MockCheckerErrorResult
import viaduct.engine.api.mocks.MockCheckerExecutor
import viaduct.engine.api.mocks.MockFieldBatchResolverExecutor
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockNodeBatchResolverExecutor
import viaduct.engine.api.mocks.MockNodeUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockVariablesResolver
import viaduct.engine.api.mocks.createRSS
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.CheckerDispatcherImpl
import viaduct.engine.runtime.DispatcherExecutionContext
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.EngineExecutionContextImpl
import viaduct.engine.runtime.FieldDataLoader
import viaduct.engine.runtime.FieldLoader
import viaduct.engine.runtime.FieldResolverDispatcherImpl
import viaduct.engine.runtime.NodeDataLoader
import viaduct.engine.runtime.QueryPlanExecutionCondition
import viaduct.engine.runtime.SelectiveNodeReuse
import viaduct.engine.runtime.execution.mutation
import viaduct.engine.runtime.instrumentation.resolver.InstrumentedFieldResolverDispatcher
import viaduct.engine.runtime.mocks.ContextMocks
import viaduct.engine.runtime.withInvocationContexts
import viaduct.engine.runtime2.airbnb.node.NodeResolverContext
import viaduct.engine.runtime2.bootstrap.ExecutorRegistryInputs
import viaduct.engine.runtime2.bootstrap.ResolverOutputAdapter
import viaduct.engine.runtime2.bootstrap.dispatcherRegistryInputs
import viaduct.engine.runtime2.bootstrap.executorRegistryInputs
import viaduct.engine.runtime2.bootstrap.resolverRegistryOf
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineErrorDataReadException
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.NodeReferenceIdentity
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.RootFieldReferenceDataCarrier
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.additionalContextForResolver
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.nodeReferenceIdentityOrNull
import viaduct.engine.runtime2.model.nodeRootFieldReferenceOf
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.CheckerInput
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.InteropAncestor
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.ResolverRegistry
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.registry.nodeResolverOf
import viaduct.engine.runtime2.model.registry.selectiveFieldResolverOf
import viaduct.engine.runtime2.model.registry.selectiveNodeResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.selectionsFrom
import viaduct.errors.TenantResolverException
import viaduct.errors.UnsetFieldException
import viaduct.graphql.schema.ViaductSchema
import viaduct.tenant.runtime.jvm.OverlayEngineObjectData

class ExecutorRegistryInputsTest {
    @Test
    fun `resolvers and checkers receive ordered occurrence ancestry including list indices and producing demand`() =
        runTest {
            val fixture = Fixture("type Query { items(seed: Int!): [Item] } type Item { children: [Leaf] } type Leaf { value: String }")
            val schema = fixture.schemas.loweredSchema
            val itemType = schema.requireType("Item") as ViaductSchema.Object
            val leafType = schema.requireType("Leaf") as ViaductSchema.Object
            val itemsField = schema.requireObjectField("Query", "items")
            val childrenField = schema.requireObjectField("Item", "children")
            val valueField = schema.requireObjectField("Leaf", "value")
            val itemContexts = listOf(Any(), Any())
            val leafContexts = listOf(Any(), Any())
            val observations = mutableListOf<Pair<String, List<InteropAncestor>>>()
            val inputs = ExecutorRegistryInputs(
                fieldResolvers = mapOf(
                    itemsField to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, context ->
                        assertTrue(context.interopAncestors().isEmpty())
                        itemContexts.mapIndexed { index, retained ->
                            engineObjectDataOf(
                                itemType,
                                mapOf("children" to listOf(engineObjectDataOf(leafType, additionalContextForResolver = leafContexts[index]))),
                                additionalContextForResolver = retained,
                            )
                        }
                    },
                    valueField to fieldResolverOf(schema.emptyFragmentOf("Leaf")) { _, _, context ->
                        val ancestors = context.interopAncestors()
                        observations.add("resolver" to ancestors)
                        if (ancestors.last().additionalContextForResolver === leafContexts[0]) "first" else "second"
                    },
                ),
                nodeResolvers = emptyMap(),
                variableProviders = emptyMap(),
                fieldCheckers = mapOf(
                    valueField to FieldCheckerResolver.of(valueField, schema.requireQueryTypeDef()) { _, _, context ->
                        observations.add("field checker" to context.interopAncestors())
                        CheckerResult.Success
                    }
                ),
                typeCheckers = mapOf(
                    leafType to TypeCheckerResolver.of(leafType, schema.requireQueryTypeDef()) { _, context ->
                        observations.add("type checker" to context.interopAncestors())
                        CheckerResult.Success
                    }
                ),
            )

            val result = fixture.execute(inputs, "{ aliased: items(seed: 7) { children { value } } }")

            assertEquals(emptyList<Any>(), result.errors)
            assertEquals(mapOf("aliased" to listOf(mapOf("children" to listOf(mapOf("value" to "first"))), mapOf("children" to listOf(mapOf("value" to "second"))))), result.getData())
            assertEquals(mapOf("resolver" to 2, "field checker" to 2, "type checker" to 2), observations.groupingBy { it.first }.eachCount())
            for ((_, ancestors) in observations) {
                assertEquals(2, ancestors.size)
                val index = itemContexts.indexOfFirst { it === ancestors[0].additionalContextForResolver }
                assertTrue(index >= 0)
                val itemPath = listOf(ObjectEngineResult.GroundKey.of(itemsField, mapOf("seed" to 7)), ListEngineResult.Index.of(index))
                assertEquals(itemPath, ancestors[0].path)
                assertEquals(itemPath + ObjectEngineResult.GroundKey.of(childrenField, emptyMap()) + ListEngineResult.Index.of(0), ancestors[1].path)
                assertEquals(mapOf("seed" to 7), ancestors[0].arguments.fieldValues)
                assertTrue(ancestors[1].arguments.fieldValues.isEmpty())
                assertEquals(setOf("children"), ancestors[0].demand.merge(itemType).keys().map { it.field.name }.toSet())
                assertEquals(setOf("value"), ancestors[1].demand.merge(leafType).keys().map { it.field.name }.toSet())
                assertSame(leafContexts[index], ancestors[1].additionalContextForResolver)
            }
            assertTrue(ResolutionExecutionContext.Unsupported.interopAncestors().isEmpty())
        }

    @Test
    fun `selective node adaptation preserves complete output context and stored errors`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val type = fixture.schemas.loweredSchema.requireType("User") as ViaductSchema.Object
            val context = Any()
            val error = EngineErrorData.of(IllegalStateException("name failed"))
            val source = engineObjectDataOf(type, mapOf("id" to "id", "name" to error), additionalContextForResolver = context)
            val executor = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = true) { _, _, _ -> source }
            val inputs = fixture.adapt(nodes = listOf("User" to executor))
            val demand = fixture.schemas.selectionsFrom("fragment Demand on User { name }").second

            val projected = inputs.nodeResolvers.getValue(type)("id", demand, fixture.resolutionContext) as EngineObjectData.Sync

            assertSame(context, projected.additionalContextForResolver)
            assertSame(error, projected.outputValue("name"))
            assertSame(source, projected)
        }

    @Test
    fun `child resolvers receive the original parent context for each list occurrence`() =
        runTest {
            val fixture = Fixture("type Query { items: [Item] } type Item { value: String }")
            val schema = fixture.schemas.loweredSchema
            val itemType = schema.requireType("Item") as ViaductSchema.Object
            val contexts = listOf(Any(), Any())
            val observed = mutableListOf<Any?>()
            val inputs = ExecutorRegistryInputs(
                fieldResolvers = mapOf(
                    schema.requireObjectField("Query", "items") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                        contexts.map { engineObjectDataOf(itemType, additionalContextForResolver = it) }
                    },
                    schema.requireObjectField("Item", "value") to fieldResolverOf(
                        schema.emptyFragmentOf("Item"),
                        schema.emptyFragmentOf("Query"),
                    ) { input, _, _, context, _ ->
                        assertTrue(input.getSelections().none())
                        observed.add(context)
                        if (context === contexts[0]) "first" else "second"
                    },
                ),
                nodeResolvers = emptyMap(),
                variableProviders = emptyMap(),
            )

            val result = fixture.execute(inputs, "{ items { value } }")

            assertEquals(emptyList<Any>(), result.errors)
            assertEquals(mapOf("items" to listOf(mapOf("value" to "first"), mapOf("value" to "second"))), result.getData())
            assertEquals(2, observed.size)
            contexts.forEach { expected -> assertEquals(1, observed.count { it === expected }) }
        }

    @Test
    fun `executor and dispatcher adapters preserve canonical extended scalar outputs`() =
        runTest {
            val fixture = Fixture(
                "scalar Long scalar DateTime scalar JSON scalar BackingData type Query { long: Long dateTime: DateTime json: JSON backing: BackingData }",
            )
            val outputs = mapOf(
                "long" to Long.MAX_VALUE,
                "dateTime" to Instant.parse("2024-10-29T14:30:00.123456789Z"),
                "json" to listOf(mapOf("value" to 1), null),
                "backing" to Any(),
            )
            val executors = outputs.map { (name, value) ->
                ("Query" to name) to MockFieldUnbatchedResolverExecutor(resolverId = "Query.$name", isSelective = true) { _, _, _, _, _ -> value }
            }
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = executors.associate { (coordinate, executor) -> coordinate to FieldResolverDispatcherImpl(executor) },
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = emptyMap(),
                typeCheckerDispatchers = emptyMap(),
            )
            val inputs = listOf(
                fixture.adapt(executors),
                dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory),
            )

            inputs.forEach { adapted ->
                val registry = fixture.registry(adapted)
                outputs.forEach { (name, value) ->
                    assertSame(value, fixture.invoke(registry, name))
                }
            }
        }

    @Test
    fun `Runtime2 batch contexts retain request state loaders and each invocation`() {
        val fixture = Fixture("type Query { value: Int }")
        val first = Runtime2EngineExecutionContext(fixture.dispatcherContext, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)
        val second = Runtime2EngineExecutionContext(fixture.dispatcherContext, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)

        val batch = first.withInvocationContexts(mapOf("a" to first, "b" to second))

        assertSame(first.requestContext, batch.requestContext)
        assertSame(first.fullSchema, batch.fullSchema)
        assertSame(first.scopedSchema, batch.scopedSchema)
        assertSame(first.activeSchema, batch.activeSchema)
        assertSame(first.engine, batch.engine)
        assertSame(first.engineSelectionSetFactory, batch.engineSelectionSetFactory)
        assertSame(first.globalIDCodec, batch.globalIDCodec)
        val dispatchers = assertInstanceOf(DispatcherExecutionContext::class.java, batch)
        val field = MockFieldBatchResolverExecutor(resolverId = "Query.value")
        val node = MockNodeBatchResolverExecutor(typeName = "User")
        assertSame(first.fieldDataLoader(field), dispatchers.fieldDataLoader(field))
        assertSame(first.nodeDataLoader(node), dispatchers.nodeDataLoader(node))
        assertSame(first, batch.invocationContextFor("a"))
        assertSame(second, batch.invocationContextFor("b"))
        assertThrows<IllegalStateException> { batch.invocationContextFor("missing") }
    }

    @Test
    fun `Runtime2 shared batches clear field state and reject execution without a selector`() =
        runTest {
            val fixture = Fixture("type Query { value: Int }")
            val fragment = Parser().parseDocument("fragment F on Query { value }").definitions.single() as FragmentDefinition
            val fieldScope = EngineExecutionContextImpl.FieldExecutionScopeImpl(
                fragments = mapOf("F" to fragment),
                variables = mapOf("key" to 1),
                resolutionPolicy = ResolutionPolicy.PARENT_MANAGED,
                attribution = ExecutionAttribution.fromResolver("Query.value"),
                caller = Caller("tenant", "Query", "value"),
            )
            val delegate = object : Runtime2NodeLoaderContext by fixture.dispatcherContext {
                override val fieldScope = fieldScope
            }
            val first = Runtime2EngineExecutionContext(delegate, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)

            val batch = first.withInvocationContexts(mapOf("a" to first))

            assertNull(batch.executionHandle)
            assertTrue(batch.fieldScope.fragments.isEmpty())
            assertTrue(batch.fieldScope.variables.isEmpty())
            assertEquals(ResolutionPolicy.STANDARD, batch.fieldScope.resolutionPolicy)
            assertEquals(ExecutionAttribution.DEFAULT, batch.fieldScope.attribution)
            assertNull(batch.fieldScope.caller)
            assertSame(fieldScope, batch.invocationContextFor("a").fieldScope)
            assertInstanceOf(Runtime2ExecutionHandle::class.java, batch.invocationContextFor("a").executionHandle)
            val selections = first.engineSelectionSetFactory.engineSelectionSet("Query", "value", emptyMap())
            assertThrows<IllegalStateException> { batch.resolveSelectionSet(selections) }
            assertThrows<UnsupportedOperationException> { batch.completeSelectionSet(createRSS("Query", "value")) }
        }

    @Test
    fun `caller is the nearest registered producer and later producers are not visited`() {
        val fixture = Fixture("type Query { value: Int }")
        val metadata = ResolverMetadata.forModern("Item.child", tenantMetadata = TenantModuleMetadata("tenant"))
        val executor = object : FieldResolverExecutor by MockFieldUnbatchedResolverExecutor(resolverId = "Item.child") {
            override val metadata = metadata
        }
        val registry = DispatcherRegistry.Impl(
            fieldResolverDispatchers = mapOf(("Item" to "child") to FieldResolverDispatcherImpl(executor)),
            nodeResolverDispatchers = emptyMap(),
            fieldCheckerDispatchers = emptyMap(),
            typeCheckerDispatchers = emptyMap(),
        )

        fun callerWith(producers: Sequence<Pair<String, String?>>) =
            Runtime2EngineExecutionContext(
                fixture.dispatcherContext,
                fixture.schemas,
                object : ResolutionExecutionContext by fixture.resolutionContext {
                    override val producingResolvers = producers
                },
                selectionForestFactory = fixture.selectionForestFactory,
            ).findCaller(registry)

        val producers = sequence {
            yield("Other" to "unregistered")
            yield("Unregistered" to null)
            yield("Item" to "child")
            error("A caller was already found")
        }
        assertEquals(Caller("tenant", "Item", "child"), callerWith(producers))
        assertNull(callerWith(sequenceOf("Other" to "unregistered")))
        assertNull(callerWith(emptySequence()))
    }

    @Test
    fun `node references carry canonical identity at creation and expose only their id`() =
        runTest {
            val fixture = Fixture(NODE_SCHEMA)
            val context = Runtime2EngineExecutionContext(fixture.context, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)
            val userType = fixture.engineSchema.schema.getObjectType("User")

            val reference = context.createNodeReference("original-id", userType)

            assertSame(userType, reference.type)
            assertEquals("original-id", reference.id)
            assertFalse(reference is EngineObjectData.Sync)
            val data = assertInstanceOf(RootFieldReferenceDataCarrier::class.java, reference).referenceData
            assertSame(fixture.schemas.loweredSchema.requireObjectField("Query", "node"), data.targetField)
            val identity = requireNotNull(data.nodeReferenceIdentityOrNull())
            assertSame(fixture.schemas.loweredSchema.requireType("User"), identity.type)
            assertEquals("original-id", identity.id)
            val handle = assertInstanceOf(NodeEngineObjectData::class.java, reference)
            assertEquals("original-id", handle.fetch("id"))
            assertEquals("original-id", handle.fetchOrNull("id"))
            assertEquals(null, handle.fetchOrNull("name"))
            assertEquals(listOf("id"), handle.fetchSelections().toList())
            assertThrows<UnsetFieldException> { handle.fetch("name") }
        }

    @Test
    fun `root references snapshot their path and canonical arguments at creation`() =
        runTest {
            val fixture = Fixture(
                "type Query { factory: Factory } type Factory { get(id: ID!, limit: Int = 3, ids: [ID!]): Product } type Product { name: String }",
            )
            val context = Runtime2EngineExecutionContext(fixture.context, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)
            val type = fixture.engineSchema.schema.getObjectType("Product")
            val path = mutableListOf("factory", "get")
            val ids = mutableListOf("first")
            val args = mutableMapOf<String, Any?>("id" to "p1", "ids" to ids)

            val reference = context.createRootFieldReference(path, type, args)
            val data = assertInstanceOf(RootFieldReferenceDataCarrier::class.java, reference).referenceData
            path.clear()
            args["id"] = "changed"
            ids += "second"

            assertSame(type, reference.type)
            assertEquals(listOf("factory", "get"), reference.rootFieldPath)
            assertEquals("p1", reference.args["id"])
            assertEquals(listOf("factory", "get"), data.path.map { it.name })
            assertSame(fixture.schemas.loweredSchema.requireObjectField("Factory", "get"), data.targetField)
            assertEquals(mapOf("id" to "p1", "limit" to 3, "ids" to listOf("first")), data.arguments.fieldValues)
            assertFalse(reference is EngineObjectData.Sync)
            val handle = assertInstanceOf(EngineObjectData::class.java, reference)
            assertEquals(emptyList<String>(), handle.fetchSelections().toList())
            assertEquals(null, handle.fetchOrNull("name"))
            assertThrows<UnsetFieldException> { handle.fetch("name") }
        }

    @Test
    fun `invalid references fail during creation`() {
        val fixture = Fixture(
            "type Query { node(id: ID!): Node factory: Factory } interface Node { id: ID! } type Product implements Node { id: ID! } type Factory { get(id: ID!): Product list: [Product] }",
        )
        val context = Runtime2EngineExecutionContext(fixture.context, fixture.schemas, fixture.resolutionContext, fixture.selectionForestFactory)
        val product = fixture.engineSchema.schema.getObjectType("Product")
        assertThrows<IllegalArgumentException> { context.createNodeReference("id", fixture.engineSchema.schema.queryType) }
        assertThrows<IllegalArgumentException> { context.createRootFieldReference(listOf("missing"), product, emptyMap()) }
        assertThrows<IllegalArgumentException> { context.createRootFieldReference(listOf("factory", "list"), product, emptyMap()) }
        assertThrows<IllegalArgumentException> {
            context.createRootFieldReference(listOf("factory", "get"), fixture.engineSchema.schema.getObjectType("Factory"), mapOf("id" to "p1"))
        }
        assertThrows<ClassCastException> { context.createRootFieldReference(listOf("factory", "get"), product, emptyMap()) }
    }

    @Test
    fun `executor outputs retain reference handles in nested object lists`() =
        runTest {
            val fixture = Fixture(
                "type Query { node(id: ID!): Node factory: Factory shelves: [Shelf] } interface Node { id: ID! } type User implements Node { id: ID! } type Factory { get: User } type Shelf { user: User }",
            )
            val userType = fixture.engineSchema.schema.getObjectType("User")
            val shelfType = fixture.engineSchema.schema.getObjectType("Shelf")
            lateinit var nodeData: RootFieldReferenceData
            lateinit var rootData: RootFieldReferenceData
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.shelves") { _, _, _, _, context ->
                val node = context.createNodeReference("u1", userType)
                val root = context.createRootFieldReference(listOf("factory", "get"), userType, emptyMap())
                nodeData = (node as RootFieldReferenceDataCarrier).referenceData
                rootData = (root as RootFieldReferenceDataCarrier).referenceData
                listOf(
                    ResolvedEngineObjectData(shelfType, mapOf("user" to node)),
                    ResolvedEngineObjectData(shelfType, mapOf("user" to root)),
                )
            }
            val factory = MockFieldUnbatchedResolverExecutor(resolverId = "Query.factory")
            val node = MockNodeUnbatchedResolverExecutor(typeName = "User")
            val registry = fixture.registry(
                fixture.adapt(listOf(("Query" to "shelves") to executor, ("Query" to "factory") to factory), listOf("User" to node)),
            )

            val field = fixture.schemas.loweredSchema.requireObjectField("Query", "shelves")
            val query = registry.createRootQueryInput()
            val output = registry.resolver(field)(
                input = query,
                queryValue = query,
                arguments = Arguments.Resolved.of(field, emptyMap()),
                selections = fixture.schemas.selectionsFrom("fragment Demand on Shelf { user { id } }").second,
                executionContext = fixture.resolutionContext,
            ) as List<*>

            assertSame(nodeData, (output[0] as EngineObjectData.Sync).outputValue("user").rootFieldReferenceDataOrNull())
            assertSame(rootData, (output[1] as EngineObjectData.Sync).outputValue("user").rootFieldReferenceDataOrNull())
        }

    @Test
    fun `field executor and dispatcher outputs preserve compliant object and list identities`() =
        runTest {
            val fixture = Fixture("type Query { boxes: [Box] } type Box { children: [Child] missing: String } type Child { value: Int }")
            val child = fixture.resolved("Child", mapOf("value" to 7))
            val children = listOf(child, null)
            val resolved = fixture.resolved("Box", mapOf("children" to children))
            val owned = engineObjectDataOf(fixture.schemas.loweredSchema.requireType("Box") as ViaductSchema.Object, mapOf("children" to children))
            val output = listOf(resolved, owned, null)
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.boxes", isSelective = true) { _, _, _, _, _ -> output }
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = mapOf(("Query" to "boxes") to FieldResolverDispatcherImpl(executor)),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = emptyMap(),
                typeCheckerDispatchers = emptyMap(),
            )
            val inputs = listOf(
                fixture.adapt(listOf(("Query" to "boxes") to executor)),
                dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory),
            )

            inputs.forEach { adapted ->
                val value = fixture.invoke(
                    fixture.registry(adapted),
                    "boxes",
                    fixture.schemas.selectionsFrom("fragment Demand on Box { children { value } }").second,
                )
                assertSame(output, value)
                assertSame(children, resolved.outputValue("children"))
                assertSame(children, owned.outputValue("children"))
                assertEquals(7, child.outputValue("value"))
                assertFalse(resolved.isPresent("missing"))
            }
        }

    @Test
    fun `resolution consumes tenant overlays from executors and dispatchers`() =
        runTest {
            val fixture = Fixture("type Query { box: Box } type Box { name: String nickname: String age: Int scores: [Int] }")
            val scores = listOf(1, null)
            val base = fixture.resolved("Box", mapOf("name" to "Ada", "nickname" to "Countess", "age" to 36, "scores" to scores))
            val overlay = fixture.resolved("Box", mapOf("name" to "Grace", "nickname" to null, "age" to 42))
            val output = OverlayEngineObjectData(overlay, base)
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.box", isSelective = true) { _, _, _, _, _ -> output }
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = mapOf(("Query" to "box") to FieldResolverDispatcherImpl(executor)),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = emptyMap(),
                typeCheckerDispatchers = emptyMap(),
            )
            val inputs = listOf(
                fixture.adapt(listOf(("Query" to "box") to executor)),
                dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory),
            )

            inputs.forEach { adapted ->
                assertSame(output, fixture.invoke(fixture.registry(adapted), "box"))
                val result = fixture.execute(adapted, "{ box { name nickname age scores } }")

                assertEquals(
                    mapOf("box" to mapOf("name" to "Grace", "nickname" to null, "age" to 42, "scores" to listOf(1, null))),
                    result.getData(),
                )
                assertTrue(result.errors.isEmpty(), result.errors.toString())
                assertSame(scores, output.outputValue("scores"))
                assertEquals(42, output.outputValue("age"))
            }
        }

    @Test
    fun `resolution rejects legacy object maps and noncompliant nested scalar representations`() =
        runTest {
            val fixture = Fixture("type Query { box: Box } type Box { value: Int }")

            suspend fun execute(output: Any): ExecutionResult {
                val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.box") { _, _, _, _, _ -> output }
                val inputs = fixture.adapt(listOf(("Query" to "box") to executor))
                return fixture.execute(inputs, "{ box { value } }")
            }

            val invalidBox = execute(mapOf("value" to 7))
            assertEquals(listOf("box"), invalidBox.errors.single().path)
            assertEquals(mapOf("box" to null), invalidBox.getData())

            val invalidValue = execute(fixture.resolved("Box", mapOf("value" to 7L)))
            assertEquals(listOf("box", "value"), invalidValue.errors.single().path)
            assertEquals(mapOf("box" to mapOf("value" to null)), invalidValue.getData())
        }

    @Test
    fun `production field dispatchers receive the runtime2 invocation context`() =
        runTest {
            val fixture = Fixture("type Query { value: Int! }")
            val executor =
                MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, context ->
                    assertInstanceOf(Runtime2EngineExecutionContext::class.java, context)
                    assertSame(fixture.context.requestContext, context.requestContext)
                    7
                }
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers = mapOf(("Query" to "value") to FieldResolverDispatcherImpl(executor)),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers = emptyMap(),
                    typeCheckerDispatchers = emptyMap(),
                )
            val inputs =
                dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry = dispatcherRegistry,
                    selectionForestFactory = fixture.selectionForestFactory,
                )

            assertEquals(7, fixture.invoke(fixture.registry(inputs), "value"))
        }

    @Test
    fun `custom output conversion preserves opaque resolver context through native dispatcher execution`() =
        runTest {
            val fixture = Fixture("type Query { item: Item } type Item { value: String }")
            val tenantValue = Any()
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.item") { _, _, _, _, _ -> tenantValue }
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    mapOf(("Query" to "item") to FieldResolverDispatcherImpl(executor)),
                    emptyMap(),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { value, type, _, _ ->
                    assertSame(tenantValue, value)
                    assertEquals("Item", (type as GraphQLObjectType).name)
                    engineObjectDataOf(
                        fixture.schemas.loweredSchema.requireType("Item") as ViaductSchema.Object,
                        mapOf("value" to "provided"),
                        additionalContextForResolver = tenantValue,
                    )
                },
                selectionForestFactory = fixture.selectionForestFactory,
            )

            val result = assertInstanceOf(EngineObjectData.Sync::class.java, fixture.invoke(fixture.registry(inputs), "item"))
            assertSame(tenantValue, result.additionalContextForResolver)
        }

    @Test
    fun `production field dispatchers use immediate data loaders for batching executors`() =
        runTest {
            val fixture = Fixture("type Query { value: Int! }")
            val batchingExecutor =
                MockFieldBatchResolverExecutor(
                    resolverId = "Query.value",
                    batchResolveFn = { selectors, _ ->
                        assertEquals(1, selectors.size)
                        mapOf(selectors.single() to Result.success(7))
                    },
                )
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers =
                        mapOf(
                            ("Query" to "value") to
                                FieldResolverDispatcherImpl(batchingExecutor),
                        ),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers = emptyMap(),
                    typeCheckerDispatchers = emptyMap(),
                )

            val inputs =
                dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry = dispatcherRegistry,
                    selectionForestFactory = fixture.selectionForestFactory,
                )

            assertEquals(7, fixture.invoke(fixture.registry(inputs), "value"))
        }

    @Test
    fun `production field and type checker dispatchers receive runtime2 invocation context`() =
        runTest {
            val fixture = Fixture("type Query { value: Int } type Item { value: Int }")
            val fieldCalls = AtomicInteger()
            val typeCalls = AtomicInteger()

            fun checker(
                expectedType: CheckerExecutor.CheckerType,
                calls: AtomicInteger,
            ) = CheckerDispatcherImpl(
                object : CheckerExecutor {
                    override suspend fun execute(
                        arguments: Map<String, Any?>,
                        objectDataMap: Map<String, EngineObjectData.Sync>,
                        context: EngineExecutionContext,
                        checkerType: CheckerExecutor.CheckerType,
                    ): CheckerResult {
                        assertEquals(expectedType, checkerType)
                        assertInstanceOf(Runtime2EngineExecutionContext::class.java, context)
                        assertSame(fixture.context.requestContext, context.requestContext)
                        calls.incrementAndGet()
                        return CheckerResult.Success
                    }
                },
            )
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers = emptyMap(),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers =
                        mapOf(("Query" to "value") to checker(CheckerExecutor.CheckerType.FIELD, fieldCalls)),
                    typeCheckerDispatchers =
                        mapOf("Item" to checker(CheckerExecutor.CheckerType.TYPE, typeCalls)),
                )
            val inputs =
                dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry = dispatcherRegistry,
                    selectionForestFactory = fixture.selectionForestFactory,
                )
            val field = fixture.schemas.loweredSchema.requireObjectField("Query", "value")
            val type = fixture.schemas.loweredSchema.requireType("Item") as ViaductSchema.Object

            assertEquals(
                CheckerResult.Success,
                inputs.fieldCheckers.getValue(field)(
                    Arguments.Resolved.of(field, emptyMap()),
                    emptyMap(),
                    fixture.resolutionContext,
                ),
            )
            assertEquals(
                CheckerResult.Success,
                inputs.typeCheckers.getValue(type)(emptyMap(), fixture.resolutionContext),
            )
            assertEquals(1, fieldCalls.get())
            assertEquals(1, typeCalls.get())
        }

    @Test
    fun `production checker inputs preserve object and Query roots`() =
        runTest {
            val fixture =
                Fixture(
                    "type Query { item: Item policy: String } " +
                        "type Item { checked: Int owner: String }",
                )
            val objectRss = createRSS("Item", "owner", forChecker = true)
            val queryRss = createRSS("Query", "policy", forChecker = true)
            val dispatcher =
                CheckerDispatcherImpl(
                    MockCheckerExecutor(
                        requiredSelectionSets =
                            linkedMapOf(
                                "object" to objectRss,
                                "query" to queryRss,
                                "empty" to null,
                            ),
                        executeFn = { _, values ->
                            assertEquals("object", values.getValue("object").get("marker"))
                            assertEquals("query", values.getValue("query").get("marker"))
                            assertEquals("empty-object", values.getValue("empty").get("marker"))
                        },
                    ),
                )
            val inputs =
                dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry =
                        DispatcherRegistry.Impl(
                            fieldResolverDispatchers = emptyMap(),
                            nodeResolverDispatchers = emptyMap(),
                            fieldCheckerDispatchers = mapOf(("Item" to "checked") to dispatcher),
                            typeCheckerDispatchers = emptyMap(),
                        ),
                    selectionForestFactory = fixture.selectionForestFactory,
                )
            val field = fixture.schemas.loweredSchema.requireObjectField("Item", "checked")
            val checker = inputs.fieldCheckers.getValue(field)
            assertEquals(1, checker.fragmentTemplates.getValue("object").objectFragmentTemplate.size)
            assertEquals(0, checker.fragmentTemplates.getValue("object").queryFragmentTemplate.size)
            assertEquals(0, checker.fragmentTemplates.getValue("query").objectFragmentTemplate.size)
            assertEquals(1, checker.fragmentTemplates.getValue("query").queryFragmentTemplate.size)

            val itemType = fixture.engineSchema.schema.getObjectType("Item")
            val queryType = fixture.engineSchema.schema.queryType

            fun value(
                type: GraphQLObjectType,
                marker: String
            ) = ResolvedEngineObjectData(type, mapOf("marker" to marker))
            checker(
                Arguments.Resolved.of(field, emptyMap()),
                mapOf(
                    "object" to CheckerInput(value(itemType, "object"), value(queryType, "wrong")),
                    "query" to CheckerInput(value(itemType, "wrong"), value(queryType, "query")),
                    "empty" to CheckerInput(value(itemType, "empty-object"), value(queryType, "wrong")),
                ),
                fixture.resolutionContext,
            )
        }

    @Test
    fun `production checker inputs lower canonical argument and field variables`() {
        val fixture =
            Fixture(
                "type Query { item: Item } " +
                    "type Item { checked(arg: Int!): Int owner: String policy(arg: Int, owner: String): Boolean }",
            )
        val dependency = createRSS("Item", "owner", forChecker = true)
        val required =
            createRSS(
                typeName = "Item",
                selectionString = "policy(arg: \$argument, owner: \$owner)",
                variableProviders =
                    listOf(
                        FromArgument("argument", listOf("arg")),
                        FromFieldVariablesResolver("owner", listOf("owner"), dependency),
                    ),
                forChecker = true,
            )
        val dispatcherRegistry =
            DispatcherRegistry.Impl(
                fieldResolverDispatchers = emptyMap(),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers =
                    mapOf(
                        ("Item" to "checked") to
                            CheckerDispatcherImpl(
                                MockCheckerExecutor(requiredSelectionSets = mapOf("input" to required)),
                            ),
                    ),
                typeCheckerDispatchers = emptyMap(),
            )

        val inputs =
            dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = dispatcherRegistry,
                selectionForestFactory = fixture.selectionForestFactory,
            )
        val checked = fixture.schemas.loweredSchema.requireObjectField("Item", "checked")
        val templates = inputs.fieldCheckers.getValue(checked).fragmentTemplates.getValue("input")
        assertEquals(2, templates.objectFragmentTemplate.size)
        assertEquals(2, templates.variables.size)
        assertInstanceOf(
            VariableDefinition.FromArgument::class.java,
            templates.variables.entries.single { it.key.variableName == "argument" }.value,
        )
        val fromField =
            assertInstanceOf(
                VariableDefinition.FromField::class.java,
                templates.variables.entries.single { it.key.variableName == "owner" }.value,
            )
        assertEquals(ProviderFragment.OBJECT, fromField.providerFragment)
        assertEquals(listOf("owner"), fromField.responsePath)
    }

    @Test
    fun `production checker inputs discard pruned field paths and execution guards`() {
        val fixture = Fixture(
            "interface Named { name: String } type Query { item: Item } " +
                "type Item implements Named { name: String checked: Int } " +
                "type Other implements Named { name: String flag: Boolean other: String }",
        )
        val dependency = createRSS("Item", "... on Named { ... on Other { flag } }", forChecker = true)
        val required = createRSS(
            "Item",
            "... on Named { ... on Other { other @include(if: \$onlyOther) } }",
            variableProviders = listOf(FromFieldVariablesResolver("onlyOther", listOf("flag"), dependency)),
            forChecker = true,
            executionCondition = QueryPlanExecutionCondition { error("A pruned requirement must not evaluate its guard") },
        )
        val dispatchers = DispatcherRegistry.Impl(
            fieldResolverDispatchers = emptyMap(),
            nodeResolverDispatchers = emptyMap(),
            fieldCheckerDispatchers = mapOf(
                ("Item" to "checked") to CheckerDispatcherImpl(MockCheckerExecutor(mapOf("input" to required))),
            ),
            typeCheckerDispatchers = emptyMap(),
        )

        val inputs = dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory)
        val checked = fixture.schemas.loweredSchema.requireObjectField("Item", "checked")
        val templates = inputs.fieldCheckers.getValue(checked).fragmentTemplates.getValue("input")

        assertTrue(templates.objectFragmentTemplate.isEmpty())
        assertTrue(templates.queryFragmentTemplate.isEmpty())
        assertTrue(templates.variables.isEmpty())
        assertNull(templates.variablesProvider)
    }

    @Test
    fun `production checker inputs keep statically excluded selections without running their variable definitions`() =
        runTest {
            val fixture = Fixture(
                "type Query { item: Item } " +
                    "type Item { checked: Int kept: String owner: String policy(owner: String, prefix: String): Boolean }",
            )
            val dependency = createRSS("Item", "owner", forChecker = true)
            val required = createRSS(
                "Item",
                "kept policy(owner: \$owner, prefix: \$prefix) @skip(if: true)",
                variableProviders = listOf(
                    FromFieldVariablesResolver("owner", listOf("owner"), dependency),
                    MockVariablesResolver("prefix") { _, _ -> error("Statically excluded callback must not run") },
                ),
                forChecker = true,
            )
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = emptyMap(),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = mapOf(
                    ("Item" to "checked") to CheckerDispatcherImpl(MockCheckerExecutor(mapOf("input" to required))),
                ),
                typeCheckerDispatchers = emptyMap(),
            )

            val inputs = dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory)
            val checked = fixture.schemas.loweredSchema.requireObjectField("Item", "checked")
            val templates = inputs.fieldCheckers.getValue(checked).fragmentTemplates.getValue("input")

            val conditions = buildMap { templates.objectFragmentTemplate.forEach { put(it.responseKey, it.inclusionCondition) } }
            assertEquals(mapOf("kept" to InclusionCondition.Always, "policy" to InclusionCondition.Never), conditions)
            assertEquals(
                mapOf("owner" to VariableDefinition.FromProvider, "prefix" to VariableDefinition.FromProvider),
                templates.variables.mapKeys { it.key.variableName },
            )
            assertEquals(
                mapOf("owner" to null, "prefix" to null),
                checkNotNull(templates.variablesProvider)(Arguments.Resolved.of(checked, emptyMap())),
            )
        }

    @Test
    fun `production checker inputs reject a statically excluded parent field on both input roots`() {
        val fixture = Fixture(
            "directive @parent on FIELD_DEFINITION " +
                "type Query { root: Root } " +
                "type Root { id: Int checked: Int child: Child } " +
                "type Child { parent: Root @parent }",
        )
        val inputsByRoot = mapOf(
            "object" to createRSS("Root", "child { parent @skip(if: true) { id } }", forChecker = true),
            "query" to createRSS("Query", "root { child { parent @skip(if: true) { id } } }", forChecker = true),
        )
        for ((root, required) in inputsByRoot) {
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = emptyMap(),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = mapOf(
                    ("Root" to "checked") to CheckerDispatcherImpl(MockCheckerExecutor(mapOf("input" to required))),
                ),
                typeCheckerDispatchers = emptyMap(),
            )

            val failure = assertThrows<IllegalArgumentException> {
                dispatcherRegistryInputs(fixture.engineSchema, fixture.schemas, dispatchers, fixture.selectionForestFactory)
            }

            assertEquals("Checker input for Root/checked must not select @parent field Child/parent", failure.message, "root=$root")
        }
    }

    @Test
    fun `production checker inputs execute supported variable sources`() =
        runTest {
            val fixture =
                Fixture(
                    "type Query { item: Item viewer: String } " +
                        "type Item { " +
                        "checked(arg: Int!): String owner: String " +
                        "policy(argument: Int, owner: String, root: String, provided: String): String " +
                        "}",
                )
            val providerCalls = AtomicInteger()
            val checkerCalls = AtomicInteger()
            val objectOwner = createRSS("Item", "owner", forChecker = true)
            val queryViewer = createRSS("Query", "viewer", forChecker = true)
            val provider =
                MockVariablesResolver("provided") { invocation, context ->
                    assertEquals(7, invocation.arguments.getValue("arg"))
                    assertSame(fixture.context.requestContext, context.requestContext)
                    providerCalls.incrementAndGet()
                    mapOf("provided" to "provider-7")
                }
            val checkerInput =
                createRSS(
                    typeName = "Item",
                    selectionString =
                        "policy(" +
                            "argument: \$argument, " +
                            "owner: \$owner, " +
                            "root: \$root, " +
                            "provided: \$provided" +
                            ")",
                    variableProviders =
                        listOf(
                            FromArgument("argument", listOf("arg")),
                            FromFieldVariablesResolver("owner", listOf("owner"), objectOwner),
                            FromFieldVariablesResolver("root", listOf("viewer"), queryViewer),
                            provider,
                        ),
                    forChecker = true,
                )
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers =
                        mapOf(
                            ("Query" to "item") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.item") { _, _, _, _, _ ->
                                        fixture.resolved("Item", mapOf("owner" to "object-owner"))
                                    },
                                ),
                            ("Query" to "viewer") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.viewer") { _, _, _, _, _ ->
                                        "query-viewer"
                                    },
                                ),
                            ("Item" to "checked") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Item.checked") { _, _, _, _, _ ->
                                        "checked"
                                    },
                                ),
                            ("Item" to "policy") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Item.policy") { arguments, _, _, _, _ ->
                                        listOf("argument", "owner", "root", "provided")
                                            .joinToString("|") { arguments.getValue(it).toString() }
                                    },
                                ),
                        ),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers =
                        mapOf(
                            ("Item" to "checked") to
                                CheckerDispatcherImpl(
                                    MockCheckerExecutor(
                                        requiredSelectionSets = mapOf("policy" to checkerInput),
                                    ) { arguments, inputs ->
                                        assertEquals(mapOf("arg" to 7), arguments)
                                        assertEquals(
                                            "7|object-owner|query-viewer|provider-7",
                                            inputs.getValue("policy").get("policy"),
                                        )
                                        checkerCalls.incrementAndGet()
                                    },
                                ),
                        ),
                    typeCheckerDispatchers = emptyMap(),
                )

            val result =
                fixture.execute(
                    dispatcherRegistryInputs(
                        fullSchema = fixture.engineSchema,
                        schemas = fixture.schemas,
                        dispatcherRegistry = dispatcherRegistry,
                        selectionForestFactory = fixture.selectionForestFactory,
                    ),
                    "{ item { checked(arg: 7) } }",
                )

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("item" to mapOf("checked" to "checked")), result.getData())
            assertEquals(1, providerCalls.get())
            assertEquals(1, checkerCalls.get())
        }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `planning prunes only the checker inputs its request condition excludes`(precomputedClosure: Boolean) =
        runTest {
            val fixture = Fixture(
                "type Query { item: Item } type Item { checked(first: Int): Int alsoChecked: Int china: String privacy: String shared: String }",
            )
            var includeChina = false
            var failChinaCondition = false
            var chinaCalls = 0
            var privacyCalls = 0
            var checkerCalls = 0
            var otherCheckerCalls = 0
            val fetched = mutableListOf<Set<String>>()
            val available = mapOf("china" to "china", "privacy" to "privacy", "shared" to "shared")
            val chinaCondition = QueryPlanExecutionCondition {
                chinaCalls++
                check(!failChinaCondition) { "China context unavailable" }
                includeChina
            }
            val china = createRSS(
                typeName = "Item",
                selectionString = "china shared",
                forChecker = true,
                executionCondition = chinaCondition,
            )
            val privacy = createRSS(
                typeName = "Item",
                selectionString = "privacy shared",
                forChecker = true,
                executionCondition = QueryPlanExecutionCondition {
                    privacyCalls++
                    true
                },
            )
            val producer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.item", isSelective = true) { _, _, _, selections, _ ->
                val names = available.keys.filterTo(linkedSetOf()) { requireNotNull(selections).containsField("Item", it) }
                fetched += names
                fixture.resolved("Item", available.filterKeys(names::contains))
            }
            val checker = MockCheckerExecutor(requiredSelectionSets = mapOf("china" to china, "privacy" to privacy)) { _, inputs ->
                val chinaInput = inputs.getValue("china")
                val privacyInput = inputs.getValue("privacy")
                if (includeChina) {
                    assertEquals("china", chinaInput.get("china"))
                    assertEquals("shared", chinaInput.get("shared"))
                } else {
                    assertNull(chinaInput.getOrNull("china"))
                    assertNull(chinaInput.getOrNull("shared"))
                }
                assertEquals("privacy", privacyInput.get("privacy"))
                assertEquals("shared", privacyInput.get("shared"))
                checkerCalls++
            }
            val checked = MockFieldUnbatchedResolverExecutor(resolverId = "Item.checked") { _, _, _, _, _ -> 7 }
            val alsoChecked = MockFieldUnbatchedResolverExecutor(resolverId = "Item.alsoChecked") { _, _, _, _, _ -> 8 }
            val otherChina = createRSS("Item", "china", forChecker = true, executionCondition = chinaCondition)
            val otherChecker = MockCheckerExecutor(requiredSelectionSets = mapOf("china" to otherChina)) { _, inputs ->
                assertEquals("china".takeIf { includeChina }, inputs.getValue("china").getOrNull("china"))
                otherCheckerCalls++
            }
            val dispatchers = DispatcherRegistry.Impl(
                fieldResolverDispatchers = mapOf(
                    ("Query" to "item") to FieldResolverDispatcherImpl(producer),
                    ("Item" to "checked") to FieldResolverDispatcherImpl(checked),
                    ("Item" to "alsoChecked") to FieldResolverDispatcherImpl(alsoChecked),
                ),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = mapOf(
                    ("Item" to "checked") to CheckerDispatcherImpl(checker),
                    ("Item" to "alsoChecked") to CheckerDispatcherImpl(otherChecker),
                ),
                typeCheckerDispatchers = emptyMap(),
            )
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = dispatchers,
                canEvaluateCheckerConditionEarly = { it.executionCondition === chinaCondition },
                selectionForestFactory = fixture.selectionForestFactory,
            )
            val registry = fixture.registry(inputs)
            assertEquals(0, chinaCalls)
            for (requiresChina in listOf(false, true, false)) {
                includeChina = requiresChina
                val result = fixture.execute(inputs, "{ item { checked(first: 2) alsoChecked } }", registry, precomputedClosure)
                assertEquals(emptyList<Any>(), result.errors)
                assertEquals(mapOf("item" to mapOf("checked" to 7, "alsoChecked" to 8)), result.getData<Any>())
                assertEquals(if (requiresChina) available.keys else available.keys - "china", fetched.last())
            }
            assertEquals(3, privacyCalls)
            assertEquals(3, checkerCalls)
            assertEquals(3, otherCheckerCalls)

            val independent = fixture.execute(inputs, "{ item { checked(first: 2) china } }", registry, precomputedClosure)
            assertEquals(emptyList<Any>(), independent.errors)
            assertEquals(mapOf("item" to mapOf("checked" to 7, "china" to "china")), independent.getData<Any>())
            assertTrue("china" in fetched.last())

            failChinaCondition = true
            val fetchesBeforeFailure = fetched.size
            val failure = fixture.execute(inputs, "{ item { checked(first: 2) } }", registry, precomputedClosure)
            val error = failure.errors.single()
            assertInstanceOf(TenantResolverException::class.java, assertInstanceOf(ExceptionWhileDataFetching::class.java, error).exception)
            assertEquals(listOf("item"), error.path)
            assertEquals(mapOf("item" to null), failure.getData<Any>())
            assertEquals(fetchesBeforeFailure, fetched.size)
        }

    @Test
    fun `production checker input conditions control selection work but not the checker`() =
        runTest {
            val fixture = Fixture("type Query { value: Int skippedPolicy: String includedPolicy: String }")
            val conditionCalls = AtomicInteger()
            val skippedPolicyCalls = AtomicInteger()
            val includedPolicyCalls = AtomicInteger()
            val checkerCalls = AtomicInteger()
            val skippedInput =
                createRSS(
                    typeName = "Query",
                    selectionString = "skippedPolicy",
                    forChecker = true,
                    executionCondition =
                        QueryPlanExecutionCondition {
                            conditionCalls.incrementAndGet()
                            false
                        },
                )
            val includedInput =
                createRSS(
                    typeName = "Query",
                    selectionString = "includedPolicy",
                    forChecker = true,
                    executionCondition =
                        QueryPlanExecutionCondition {
                            conditionCalls.incrementAndGet()
                            true
                        },
                )
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers =
                        mapOf(
                            ("Query" to "value") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, _ -> 7 },
                                ),
                            ("Query" to "skippedPolicy") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.skippedPolicy") { _, _, _, _, _ ->
                                        skippedPolicyCalls.incrementAndGet()
                                        "must not execute"
                                    },
                                ),
                            ("Query" to "includedPolicy") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.includedPolicy") { _, _, _, _, _ ->
                                        includedPolicyCalls.incrementAndGet()
                                        "did execute"
                                    },
                                ),
                        ),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers =
                        mapOf(
                            ("Query" to "value") to
                                CheckerDispatcherImpl(
                                    MockCheckerExecutor(
                                        requiredSelectionSets =
                                            mapOf(
                                                "skipped" to skippedInput,
                                                "included" to includedInput,
                                            ),
                                    ) { _, inputs ->
                                        assertTrue(inputs.getValue("skipped").getSelections().none())
                                        assertEquals("did execute", inputs.getValue("included").get("includedPolicy"))
                                        checkerCalls.incrementAndGet()
                                    },
                                ),
                        ),
                    typeCheckerDispatchers = emptyMap(),
                )

            val result =
                fixture.execute(
                    dispatcherRegistryInputs(
                        fullSchema = fixture.engineSchema,
                        schemas = fixture.schemas,
                        dispatcherRegistry = dispatcherRegistry,
                        selectionForestFactory = fixture.selectionForestFactory,
                    ),
                    "{ value }",
                )

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("value" to 7), result.getData())
            assertEquals(2, conditionCalls.get())
            assertEquals(0, skippedPolicyCalls.get())
            assertEquals(1, includedPolicyCalls.get())
            assertEquals(1, checkerCalls.get())
        }

    @Test
    fun `production checker inputs reject opaque providers with required selections`() {
        val fixture =
            Fixture(
                "type Query { item: Item } " +
                    "type Item { checked: Int owner: String policy(value: String): Boolean }",
            )
        val provider =
            MockVariablesResolver(
                "provided",
                requiredSelectionSet = createRSS("Item", "owner", forChecker = true),
            ) { _, _ -> mapOf("provided" to "value") }
        val required =
            createRSS(
                typeName = "Item",
                selectionString = "policy(value: \$provided)",
                variableProviders = listOf(provider),
                forChecker = true,
            )
        val dispatcherRegistry =
            DispatcherRegistry.Impl(
                fieldResolverDispatchers = emptyMap(),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers =
                    mapOf(
                        ("Item" to "checked") to
                            CheckerDispatcherImpl(
                                MockCheckerExecutor(requiredSelectionSets = mapOf("input" to required)),
                            ),
                    ),
                typeCheckerDispatchers = emptyMap(),
            )

        val failure =
            assertThrows<IllegalArgumentException> {
                dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry = dispatcherRegistry,
                    selectionForestFactory = fixture.selectionForestFactory,
                )
            }

        assertTrue(failure.message.orEmpty().contains("opaque variables resolver with its own required selection set"))
    }

    @Test
    fun `production field checker denials are enforced by runtime2 execution`() =
        runTest {
            val fixture = Fixture("type Query { value: Int }")
            val checkerCalls = AtomicInteger()
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers =
                        mapOf(
                            ("Query" to "value") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, _ -> 7 },
                                ),
                        ),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers =
                        mapOf(
                            ("Query" to "value") to
                                CheckerDispatcherImpl(
                                    MockCheckerExecutor { _, _ ->
                                        checkerCalls.incrementAndGet()
                                        throw IllegalAccessException("denied")
                                    },
                                ),
                        ),
                    typeCheckerDispatchers = emptyMap(),
                )
            val result =
                fixture.execute(
                    dispatcherRegistryInputs(
                        fullSchema = fixture.engineSchema,
                        schemas = fixture.schemas,
                        dispatcherRegistry = dispatcherRegistry,
                        selectionForestFactory = fixture.selectionForestFactory,
                    ),
                    "{ value }",
                )

            assertEquals(1, checkerCalls.get(), result.toSpecification().toString())
            assertEquals(mapOf("value" to null), result.getData())
            assertEquals(1, result.errors.size)
        }

    @Test
    fun `production type checker error results are enforced by runtime2 execution`() =
        runTest {
            val fixture = Fixture("type Query { item: Item } type Item { value: Int }")
            val checkerCalls = AtomicInteger()
            val dispatcherRegistry =
                DispatcherRegistry.Impl(
                    fieldResolverDispatchers =
                        mapOf(
                            ("Query" to "item") to
                                FieldResolverDispatcherImpl(
                                    MockFieldUnbatchedResolverExecutor(resolverId = "Query.item") { _, _, _, _, _ ->
                                        fixture.resolved("Item", mapOf("value" to 7))
                                    },
                                ),
                        ),
                    nodeResolverDispatchers = emptyMap(),
                    fieldCheckerDispatchers = emptyMap(),
                    typeCheckerDispatchers =
                        mapOf(
                            "Item" to
                                CheckerDispatcherImpl(
                                    object : CheckerExecutor {
                                        override suspend fun execute(
                                            arguments: Map<String, Any?>,
                                            objectDataMap: Map<String, EngineObjectData.Sync>,
                                            context: EngineExecutionContext,
                                            checkerType: CheckerExecutor.CheckerType,
                                        ): CheckerResult {
                                            assertTrue(arguments.isEmpty())
                                            assertTrue(objectDataMap.isEmpty())
                                            assertEquals(CheckerExecutor.CheckerType.TYPE, checkerType)
                                            assertInstanceOf(Runtime2EngineExecutionContext::class.java, context)
                                            checkerCalls.incrementAndGet()
                                            return MockCheckerErrorResult(SecurityException("type denied"))
                                        }
                                    },
                                ),
                        ),
                )
            val result =
                fixture.execute(
                    dispatcherRegistryInputs(
                        fullSchema = fixture.engineSchema,
                        schemas = fixture.schemas,
                        dispatcherRegistry = dispatcherRegistry,
                        selectionForestFactory = fixture.selectionForestFactory,
                    ),
                    "{ item { value } }",
                )

            assertEquals(1, checkerCalls.get(), result.toSpecification().toString())
            assertEquals(mapOf("item" to null), result.getData())
            assertEquals(1, result.errors.size)
            assertTrue(result.errors.single().message.contains("type denied"))
        }

    @Test
    fun `builds and executes using main schema registry and GraphQL APIs`() =
        runTest {
            val fixture = Fixture("type Query { box: Box! } type Box { children: [Child!]! } type Child { value: Int! }")
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.box") { _, _, _, _, context ->
                assertSame(fixture.context.requestContext, context.requestContext)
                fixture.resolved("Box", mapOf("children" to listOf(fixture.resolved("Child", mapOf("value" to 7)))))
            }
            val registry = fixture.registry(fixture.adapt(listOf(("Query" to "box") to executor)))
            val graphQLSchema = SchemaGenerator().makeExecutableSchema(
                SchemaParser().parse(fixture.sdl),
                RuntimeWiring.newRuntimeWiring().wiringFactory(Runtime2WiringFactory(fixture.schemas.loweredSchema)).build(),
            )
            val graphQL = GraphQL.newGraphQL(graphQLSchema)
                .queryExecutionStrategy(Runtime2ExecutionStrategy(Assumptions.of(fixture.schemas.loweredSchema, registry), fixture.schemas.graphQLSchema, coroutineContext))
                .instrumentation(RequestLifetimeInstrumentation())
                .build()

            val result = graphQL.executeAsync(ExecutionInput.newExecutionInput().query("{ renamed: box { children { value } } }").build()).await()

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("renamed" to mapOf("children" to listOf(mapOf("value" to 7)))), result.getData())
        }

    @Test
    fun `does not fill missing Query registrations or unavailable node types`() {
        val fixture = Fixture(NODE_SCHEMA)
        val user = MockNodeUnbatchedResolverExecutor(typeName = "User")
        val inputs = fixture.adapt(nodes = listOf("User" to user))

        assertEquals(setOf("User"), inputs.nodeResolvers.keys.map { it.name }.toSet())
        assertEquals(setOf("node"), inputs.fieldResolvers.keys.map { it.name }.toSet())
        val failure = assertThrows<IllegalArgumentException> { fixture.registry(inputs) }
        assertTrue(failure.message.orEmpty().contains("Query fields without field resolvers"))
        assertTrue(fixture.adapt(includeBuiltIns = false).fieldResolvers.isEmpty())
    }

    @Test
    fun `only the built-in node lookups promise the types their ids name`() {
        val fixture = Fixture("interface Node { id: ID! } type User implements Node { id: ID! } type Query { node(id: ID!): Node nodes(ids: [ID!]!): [Node]! }")
        val custom = MockFieldUnbatchedResolverExecutor(resolverId = "Query.node") { _, _, _, _, _ -> null }

        fun withMetadata(
            node: ResolverMetadata,
            nodes: ResolverMetadata
        ) = mapOf("node" to node, "nodes" to nodes).entries.associate { (fieldName, resolverMetadata) ->
            ("Query" to fieldName) to object : FieldResolverExecutor by custom {
                override val metadata = resolverMetadata
            }
        }

        fun promises(inputs: ExecutorRegistryInputs): Map<String, Boolean> {
            val registry = fixture.registry(inputs)
            return listOf("node", "nodes").associateWith {
                registry.resolver(fixture.schemas.loweredSchema.requireObjectField("Query", it)).returnsTypesNamedByIds
            }
        }
        val users = MockNodeUnbatchedResolverExecutor(typeName = "User")
        val builtIns = withMetadata(ResolverMetadata.QUERY_NODE, ResolverMetadata.QUERY_NODES)
        val sameValues = withMetadata(
            ResolverMetadata.forModern("query-node-resolver", ResolverType.NODE),
            ResolverMetadata.forModern("query-nodes-resolver", ResolverType.FIELD),
        )
        val remote = withMetadata(ResolverMetadata.QUERY_NODE.withRemote(), ResolverMetadata.QUERY_NODES.withRemote())
        val all = mapOf("node" to true, "nodes" to true)
        val none = mapOf("node" to false, "nodes" to false)

        assertEquals(all, promises(fixture.adapt(nodes = listOf("User" to users))))
        assertEquals(all, promises(fixture.dispatch(builtIns, mapOf("User" to users))))
        assertEquals(none, promises(fixture.dispatch(builtIns.mapValues { custom }, mapOf("User" to users))))
        assertEquals(none, promises(fixture.dispatch(sameValues, mapOf("User" to users))))
        assertEquals(none, promises(fixture.dispatch(remote, mapOf("User" to users))))
    }

    @Test
    fun `dispatcher and instrumentation adapters keep the built-in node lookup identities`() {
        val executors = listOf(ResolverMetadata.QUERY_NODE, ResolverMetadata.QUERY_NODES).map {
            object : FieldResolverExecutor by MockFieldUnbatchedResolverExecutor(resolverId = "Query.node") {
                override val metadata = it
            }
        }
        for (executor in executors) {
            val dispatcher = FieldResolverDispatcherImpl(executor)
            val instrumented = InstrumentedFieldResolverDispatcher(dispatcher, ViaductResolverInstrumentation.DEFAULT)
            for (registered in listOf(dispatcher, instrumented)) {
                val registry = DispatcherRegistry.Impl(mapOf(("Query" to "node") to registered), emptyMap(), emptyMap(), emptyMap())
                    .instrumentForRuntime2(ViaductResolverInstrumentation.DEFAULT)

                assertSame(executor.metadata, registered.resolverMetadata)
                assertSame(executor.metadata, registry.getFieldResolverDispatcher("Query", "node")!!.resolverMetadata)
            }
        }
    }

    @Test
    fun `direct executor adapter can execute a nested mutation`(): Unit =
        runTest {
            val fixture = Fixture(
                """
                directive @resolver on FIELD_DEFINITION
                type Query { updateVersion: Int }
                type Mutation { setVersion(version: Int!): Int @resolver }
                """.trimIndent(),
            )
            val updateVersion = MockFieldUnbatchedResolverExecutor(resolverId = "Query.updateVersion") { _, _, _, _, context ->
                val mutation = context.engineSelectionSetFactory.engineSelectionSet("Mutation", "setVersion(version: 7)", emptyMap())
                context.mutation(mutation).get("setVersion")
            }
            val setVersion = MockFieldUnbatchedResolverExecutor(resolverId = "Mutation.setVersion") { arguments, _, _, _, _ ->
                arguments.getValue("version")
            }
            val inputs = fixture.adapt(
                fields = listOf(
                    ("Query" to "updateVersion") to updateVersion,
                    ("Mutation" to "setVersion") to setVersion,
                ),
            )

            val result = fixture.execute(inputs, "{ updateVersion }")

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("updateVersion" to 7), result.getData())
        }

    @Test
    fun `omits mutation-only namespace value resolvers and their dependencies from executor and dispatcher inputs`() {
        val fixture = Fixture(
            """
            directive @namespaceType on OBJECT
            directive @resolver on FIELD_DEFINITION
            type Query { value(input: Int): Int }
            type Mutation { ns: MutationNamespace }
            type MutationNamespace @namespaceType { nested: NestedNamespace, update: Int @resolver }
            type NestedNamespace @namespaceType { update: Int @resolver }
            """.trimIndent(),
        )
        val leaves = listOf("Query" to "value", "MutationNamespace" to "update", "NestedNamespace" to "update")
        val namespaces = listOf("Mutation" to "ns", "MutationNamespace" to "nested")
        for (supplyNamespaces in listOf(false, true)) {
            val executors = (leaves + if (supplyNamespaces) namespaces else emptyList()).associateWith { coordinate ->
                val namespace = coordinate in namespaces
                MockFieldUnbatchedResolverExecutor(
                    objectSelectionSet = if (namespace) createRSS(coordinate.first, "__typename") else null,
                    querySelectionSet = if (namespace) {
                        createRSS(
                            "Query",
                            "value(input: \$unused)",
                            variableProviders = listOf(FromFieldVariablesResolver("unused", listOf("value"), createRSS("Query", "value"))),
                        )
                    } else {
                        null
                    },
                    resolverId = "${coordinate.first}.${coordinate.second}",
                )
            }
            for (inputs in listOf(fixture.adapt(executors.toList()), fixture.dispatch(executors))) {
                assertEquals(leaves.toSet(), inputs.fieldResolvers.keys.map { it.containingDef.name to it.name }.toSet())
                assertTrue(inputs.variableProviders.isEmpty())
                fixture.registry(inputs)
            }
        }
    }

    @Test
    fun `omitting mutation namespace value resolvers preserves checker registrations`() {
        val fixture = Fixture(
            """
            directive @namespaceType on OBJECT
            type Query { value: Int }
            type Mutation { ns: MutationNamespace }
            type MutationNamespace @namespaceType { value: Int }
            """.trimIndent(),
        )
        val coordinate = "Mutation" to "ns"
        val inputs = dispatcherRegistryInputs(
            fullSchema = fixture.engineSchema,
            schemas = fixture.schemas,
            dispatcherRegistry = DispatcherRegistry.Impl(
                fieldResolverDispatchers = mapOf(coordinate to FieldResolverDispatcherImpl(MockFieldUnbatchedResolverExecutor(resolverId = "Mutation.ns"))),
                nodeResolverDispatchers = emptyMap(),
                fieldCheckerDispatchers = mapOf(coordinate to CheckerDispatcherImpl(MockCheckerExecutor())),
                typeCheckerDispatchers = mapOf("MutationNamespace" to CheckerDispatcherImpl(MockCheckerExecutor())),
            ),
            selectionForestFactory = fixture.selectionForestFactory,
        )

        assertTrue(inputs.fieldResolvers.isEmpty())
        assertEquals(setOf(fixture.schemas.loweredSchema.requireObjectField("Mutation", "ns")), inputs.fieldCheckers.keys)
        assertEquals(setOf(fixture.schemas.loweredSchema.requireType("MutationNamespace")), inputs.typeCheckers.keys)
    }

    @Test
    fun `namespace types shared with Query retain synthesized and supplied nested value resolvers`() =
        runTest {
            val fixture = Fixture(
                """
                directive @namespaceType on OBJECT
                type Query { shared: SharedNamespace }
                type Mutation { ns: SharedNamespace }
                type SharedNamespace @namespaceType { child: ChildNamespace }
                type ChildNamespace @namespaceType { value: Int }
                """.trimIndent(),
            )
            for (supplyChild in listOf(false, true)) {
                val childCalls = AtomicInteger()
                val executors = buildMap {
                    put("ChildNamespace" to "value", MockFieldUnbatchedResolverExecutor(resolverId = "ChildNamespace.value") { _, _, _, _, _ -> 7 })
                    if (supplyChild) {
                        put(
                            "SharedNamespace" to "child",
                            MockFieldUnbatchedResolverExecutor(resolverId = "SharedNamespace.child") { _, _, _, _, _ ->
                                childCalls.incrementAndGet()
                                fixture.resolved("ChildNamespace", emptyMap())
                            }
                        )
                    }
                }
                for (inputs in listOf(fixture.adapt(executors.toList()), fixture.dispatch(executors))) {
                    assertFalse(fixture.schemas.loweredSchema.requireObjectField("Mutation", "ns") in inputs.fieldResolvers)
                    val result = fixture.execute(inputs, "{ shared { child { value } } }")
                    assertEquals(emptyList<Any>(), result.errors)
                    assertEquals(mapOf("shared" to mapOf("child" to mapOf("value" to 7))), result.getData())
                }
                assertEquals(if (supplyChild) 2 else 0, childCalls.get())
            }
        }

    @Test
    fun `namespace value resolvers remain available through ordinary output paths`() {
        val entries = listOf(
            "extend type Mutation { payload: Payload @resolver } type Payload { shared: SharedNamespace }" to ("Mutation" to "payload"),
            "extend type Mutation { resolved: SharedNamespace @resolver }" to ("Mutation" to "resolved"),
            "extend type Mutation { many: [SharedNamespace] }" to ("Mutation" to "many"),
            "extend type Query { shared: NamespaceInterface } interface NamespaceInterface { child: ChildNamespace } extend type SharedNamespace implements NamespaceInterface" to ("Query" to "shared"),
            "extend type Query { shared: NamespaceUnion } union NamespaceUnion = SharedNamespace" to ("Query" to "shared"),
            "type Subscription { shared: SharedNamespace }" to ("Subscription" to "shared"),
        )
        for ((entry, coordinate) in entries) {
            val fixture = Fixture(
                """
                directive @namespaceType on OBJECT
                directive @resolver on FIELD_DEFINITION
                type Query { value: Int }
                type Mutation { ns: SharedNamespace }
                type SharedNamespace @namespaceType { child: ChildNamespace }
                type ChildNamespace @namespaceType { value: Int }
                $entry
                """.trimIndent(),
            )
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "${coordinate.first}.${coordinate.second}")
            for (inputs in listOf(fixture.adapt(listOf(coordinate to executor)), fixture.dispatch(mapOf(coordinate to executor)))) {
                val schema = fixture.schemas.loweredSchema
                assertFalse(schema.requireObjectField("Mutation", "ns") in inputs.fieldResolvers, entry)
                assertTrue(schema.requireObjectField("SharedNamespace", "child") in inputs.fieldResolvers, entry)
                assertTrue(schema.requireObjectField(coordinate.first, coordinate.second) in inputs.fieldResolvers, entry)
            }
        }
    }

    @Test
    fun `rejects duplicates and batching before compiling registrations`() {
        val fixture = Fixture("type Query { value: Int }")
        val field = ("Query" to "value") to MockFieldUnbatchedResolverExecutor(resolverId = "Query.value")
        val node = "User" to MockNodeUnbatchedResolverExecutor(typeName = "User")
        assertTrue(assertThrows<IllegalArgumentException> { fixture.adapt(listOf(field, field)) }.message.orEmpty().contains("unique field"))
        assertTrue(assertThrows<IllegalArgumentException> { fixture.adapt(nodes = listOf(node, node)) }.message.orEmpty().contains("unique node"))
        assertThrows<NotImplementedError> {
            fixture.adapt(listOf(("Query" to "value") to MockFieldBatchResolverExecutor(resolverId = "Query.value")))
        }
        assertThrows<NotImplementedError> { fixture.adapt(nodes = listOf("User" to MockNodeBatchResolverExecutor(typeName = "User"))) }
    }

    @Test
    fun `preserves executor failures and rejects omitted field selectors`() =
        runTest {
            val fixture = Fixture("type Query { value: Int }")
            val cause = IllegalStateException("tenant failure")
            val failing = MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, _ -> throw cause }
            val omitted = object : FieldResolverExecutor by failing {
                override suspend fun batchResolve(
                    selectors: List<FieldResolverExecutor.Selector>,
                    context: EngineExecutionContext,
                    instrumentationContext: ResolverInstrumentationContext?,
                ): Map<FieldResolverExecutor.Selector, Result<Any?>> = emptyMap()
            }
            val failure = assertInstanceOf(EngineErrorData::class.java, fixture.invoke(fixture.registry(fixture.adapt(listOf(("Query" to "value") to failing))), "value"))
            assertSame(cause, failure.cause)
            val missing = assertInstanceOf(EngineErrorData::class.java, fixture.invoke(fixture.registry(fixture.adapt(listOf(("Query" to "value") to omitted))), "value"))
            assertEquals("Field executor Query.value omitted its selector", missing.cause?.message)
        }

    @Test
    fun `node adaptation preserves absence and reference identity without synthetic values`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val userType = fixture.engineSchema.schema.getObjectType("User")
            val viewer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, context ->
                context.createNodeReference("authoritative-id", userType)
            }
            val node = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = true) { id, _, _ ->
                assertEquals("authoritative-id", id)
                ResolvedEngineObjectData(userType, emptyMap())
            }
            val registry = fixture.registry(fixture.adapt(listOf(("Query" to "user") to viewer), listOf("User" to node)))
            val reference = assertInstanceOf(RootFieldReferenceData::class.java, fixture.invoke(registry, "user"))
            val root = registry.createRootQueryInput()
            val output = assertInstanceOf(
                EngineObjectData.Sync::class.java,
                registry.resolver(reference.targetField)(
                    input = root,
                    queryValue = root,
                    arguments = reference.arguments,
                    selections = fixture.schemas.selectionsFrom("fragment Demand on User { id name }").second,
                    executionContext = fixture.resolutionContext,
                ),
            )
            assertEquals("authoritative-id", output.get("id"))
            assertFalse(output.isPresent("name"))
        }

    @Test
    fun `node projection preserves context and stored errors while restoring authoritative identity`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val type = fixture.schemas.loweredSchema.requireType("User") as ViaductSchema.Object
            val error = EngineErrorData.of(IllegalStateException("name failed"))
            val retainedMap = mapOf("id" to "payload-id", "name" to "Ada")
            for (retained in listOf(NodeResolverContext(retainedMap), retainedMap, mapOf("requestTag" to "trace-1"), Any(), null)) {
                for (selective in listOf(false, true)) {
                    for (demandId in listOf(false, true)) {
                        val source = engineObjectDataOf(type, mapOf("id" to "payload-id", "name" to error), additionalContextForResolver = retained)
                        val viewer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, context ->
                            context.createNodeReference("reference-id", source.type)
                        }
                        val node = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = selective) { _, _, _ -> source }
                        val registry = fixture.registry(fixture.adapt(listOf(("Query" to "user") to viewer), listOf("User" to node)))
                        val reference = assertInstanceOf(RootFieldReferenceData::class.java, fixture.invoke(registry, "user"))
                        val root = registry.createRootQueryInput()

                        val output = assertInstanceOf(
                            EngineObjectData.Sync::class.java,
                            registry.resolver(reference.targetField)(
                                input = root,
                                queryValue = root,
                                arguments = reference.arguments,
                                selections = fixture.schemas.selectionsFrom("fragment Demand on User { ${if (demandId) "id" else ""} name }").second,
                                executionContext = fixture.resolutionContext,
                            ),
                        )

                        if (demandId) {
                            assertEquals("reference-id", output.get("id"))
                        } else if (retained is NodeResolverContext) {
                            assertFalse(output.isPresent("id"))
                        } else {
                            assertSame(source, output)
                            assertEquals("payload-id", output.get("id"))
                        }
                        assertSame(error, output.outputValue("name"))
                        if (retained is NodeResolverContext) {
                            val restored = assertInstanceOf(NodeResolverContext::class.java, output.additionalContextForResolver)
                            assertEquals(NodeReferenceIdentity(type, "reference-id"), restored.identity)
                            assertSame(retained.retainedContext, restored.retainedContext)
                            assertNull(retained.identity)
                            assertEquals("payload-id", retainedMap["id"])
                        } else {
                            assertSame(retained, output.additionalContextForResolver)
                        }
                    }
                }
            }
        }

    @Test
    fun `selective node reference chains restore retained identity independently of selecting id`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! label: String }")
            val schema = fixture.schemas.loweredSchema
            val type = schema.requireType("User") as ViaductSchema.Object
            val queryNode = schema.requireObjectField("Query", "node")
            val retainedFields = mapOf("id" to "payload", "requestTag" to "trace-1")
            val retained = NodeResolverContext(retainedFields)
            val observedIds = mutableListOf<String>()
            val inputs = ExecutorRegistryInputs(
                fieldResolvers = fixture.adapt().fieldResolvers + mapOf(
                    schema.requireObjectField("Query", "user") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                        nodeRootFieldReferenceOf(queryNode, type, "original")
                    },
                    schema.requireObjectField("User", "label") to fieldResolverOf(schema.emptyFragmentOf("User"), schema.emptyFragmentOf("Query")) { _, _, _, context, _ ->
                        val restored = assertInstanceOf(NodeResolverContext::class.java, context)
                        assertSame(retainedFields, restored.retainedContext)
                        requireNotNull(restored.identity).id
                    },
                ),
                nodeResolvers = mapOf(
                    type to selectiveNodeResolverOf { id, _, _ ->
                        observedIds.add(id)
                        if (id == "original") {
                            nodeRootFieldReferenceOf(queryNode, type, "forwarded")
                        } else {
                            engineObjectDataOf(type, additionalContextForResolver = retained)
                        }
                    }
                ),
                variableProviders = emptyMap(),
            )

            for (idSelection in listOf("", "id", "identity: id")) {
                val result = fixture.execute(inputs, "{ user { $idSelection label } }")
                val expectedFields = if (idSelection.isEmpty()) emptyMap() else mapOf((if (idSelection == "id") "id" else "identity") to "original")
                assertEquals(emptyList<Any>(), result.errors)
                assertEquals(mapOf("user" to expectedFields + ("label" to "original")), result.getData())
            }
            assertEquals(listOf("original", "forwarded", "original", "forwarded", "original", "forwarded"), observedIds)
            assertEquals("payload", retainedFields["id"])
            assertNull(retained.identity)
        }

    @Test
    fun `selective ID-only node resolution skips loading and supplies no retained context`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node } interface Node { id: ID! } type User implements Node { id: ID! }")
            val schema = fixture.schemas.loweredSchema
            val type = schema.requireType("User") as ViaductSchema.Object
            val queryNode = schema.requireObjectField("Query", "node")
            val inputs = ExecutorRegistryInputs(
                fieldResolvers = fixture.adapt().fieldResolvers,
                nodeResolvers = mapOf(type to selectiveNodeResolverOf { _, _ -> error("ID-only demand must not invoke the node loader") }),
                variableProviders = emptyMap(),
            )
            val registry = fixture.registry(inputs)
            val root = registry.createRootQueryInput()
            val output = assertInstanceOf(
                EngineObjectData.Sync::class.java,
                registry.resolver(queryNode)(
                    input = root,
                    queryValue = root,
                    arguments = nodeRootFieldReferenceOf(queryNode, type, "original").arguments,
                    selections = fixture.schemas.selectionsFrom("fragment Demand on User { id }").second,
                    executionContext = fixture.resolutionContext,
                ),
            )

            assertEquals(setOf("id"), output.getSelections())
            assertEquals("original", output.get("id"))
            assertNull(output.additionalContextForResolver)
        }

    @Test
    fun `node reference tails ignore undemanded id and other undemanded fields`() =
        runTest {
            val fixture = Fixture(
                "type Query { node(id: ID!): Node user: User lookup: UserData } " +
                    "interface Node { id: ID! } interface UserData { id: ID! name: String extra: String } " +
                    "type User implements Node & UserData { id: ID! name: String extra: String }",
            )
            val schema = fixture.schemas.loweredSchema
            val type = schema.requireType("User") as ViaductSchema.Object
            val queryNode = schema.requireObjectField("Query", "node")
            val lookup = schema.requireObjectField("Query", "lookup")
            for (includeExtra in listOf(false, true)) {
                val fields = mapOf("id" to "payload", "name" to "Ada") + if (includeExtra) mapOf("extra" to "invalid") else emptyMap()
                val inputs = ExecutorRegistryInputs(
                    fieldResolvers = fixture.adapt().fieldResolvers + mapOf(
                        schema.requireObjectField("Query", "user") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                            nodeRootFieldReferenceOf(queryNode, type, "original")
                        },
                        lookup to selectiveFieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, _ -> engineObjectDataOf(type, fields) },
                    ),
                    nodeResolvers = mapOf(
                        type to nodeResolverOf { _ -> RootFieldReferenceData.of(path = listOf(lookup), arguments = emptyMap()) },
                    ),
                    variableProviders = emptyMap(),
                )

                val result = fixture.execute(inputs, "{ user { name } }")
                assertTrue(result.errors.isEmpty(), result.errors.toString())
                assertEquals(mapOf("user" to mapOf("name" to "Ada")), result.getData())
            }
        }

    @Test
    fun `node projection accepts delegating Sync objects in both loading modes`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val user = fixture.resolved("User", mapOf("id" to "id", "name" to "Ada"))
            val delegated = object : EngineObjectData.Sync by user {}
            val viewer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, context ->
                context.createNodeReference("id", user.type)
            }
            for (selective in listOf(false, true)) {
                val node = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = selective) { _, _, _ -> delegated }
                val registry = fixture.registry(fixture.adapt(listOf(("Query" to "user") to viewer), listOf("User" to node)))
                val reference = assertInstanceOf(RootFieldReferenceData::class.java, fixture.invoke(registry, "user"))
                val root = registry.createRootQueryInput()

                val output = assertInstanceOf(
                    EngineObjectData.Sync::class.java,
                    registry.resolver(reference.targetField)(
                        input = root,
                        queryValue = root,
                        arguments = reference.arguments,
                        selections = fixture.schemas.selectionsFrom("fragment Demand on User { id name }").second,
                        executionContext = fixture.resolutionContext,
                    ),
                )
                assertEquals("id", output.outputValue("id"))
                assertEquals("Ada", output.outputValue("name"))
            }
        }

    @Test
    fun `missing node selectors remain executor errors`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val viewer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, context ->
                context.createNodeReference("id", fixture.engineSchema.schema.getObjectType("User"))
            }
            val node = object : NodeResolverExecutor by MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = true) {
                override suspend fun resolve(
                    selectors: List<NodeResolverExecutor.Selector>,
                    context: EngineExecutionContext,
                    instrumentationContext: ResolverInstrumentationContext?,
                ): Map<NodeResolverExecutor.Selector, Result<EngineObjectData>> = emptyMap()
            }
            val registry = fixture.registry(fixture.adapt(listOf(("Query" to "user") to viewer), listOf("User" to node)))
            val reference = assertInstanceOf(RootFieldReferenceData::class.java, fixture.invoke(registry, "user"))
            val root = registry.createRootQueryInput()
            val error = assertInstanceOf(
                EngineErrorData::class.java,
                registry.resolver(reference.targetField)(
                    input = root,
                    queryValue = root,
                    arguments = reference.arguments,
                    selections = fixture.schemas.selectionsFrom("fragment Demand on User { name }").second,
                    executionContext = fixture.resolutionContext,
                ),
            )
            assertEquals("Node executor User omitted its selector", error.cause?.message)
        }

    @Test
    fun `does not invent ids for inline Node objects`() =
        runTest {
            val fixture = Fixture("type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! name: String }")
            val viewer = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, _ ->
                fixture.resolved("User", mapOf("name" to "Ada"))
            }
            val node = MockNodeUnbatchedResolverExecutor(typeName = "User")
            val registry = fixture.registry(fixture.adapt(listOf(("Query" to "user") to viewer), listOf("User" to node)))
            assertFalse((fixture.invoke(registry, "user") as EngineObjectData.Sync).isPresent("id"))
        }

    @Test
    fun `custom output conversion adapts tenant values through native dispatcher execution`() =
        runTest {
            val fixture = Fixture("type Query { item: Item } type Item { value: String }")
            val tenantValue = Any()
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.item") { _, _, _, _, _ -> tenantValue }
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    mapOf(("Query" to "item") to FieldResolverDispatcherImpl(executor)),
                    emptyMap(),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { value, type, _, _ ->
                    assertSame(tenantValue, value)
                    assertEquals("Item", (type as GraphQLObjectType).name)
                    engineObjectDataOf(
                        fixture.schemas.loweredSchema.requireType("Item") as ViaductSchema.Object,
                        mapOf("value" to "provided"),
                    )
                },
                selectionForestFactory = fixture.selectionForestFactory,
            )

            val demand = fixture.schemas.selectionsFrom("fragment Demand on Item { value }").second
            val result = assertInstanceOf(EngineObjectData.Sync::class.java, fixture.invoke(fixture.registry(inputs), "item", demand))
            assertEquals("provided", result.get("value"))
        }

    @Test
    fun `output adapter preserves inline nodes with native node lowering`() =
        runTest {
            val fixture = Fixture("type Query { item: Item node(id: ID!): Node } interface Node { id: ID! } type Item implements Node { id: ID! value: String }")
            val tenantValue = Any()
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.item") { _, _, _, _, _ -> tenantValue }
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    mapOf(
                        ("Query" to "item") to FieldResolverDispatcherImpl(executor),
                        ("Query" to "node") to FieldResolverDispatcherImpl(
                            MockFieldUnbatchedResolverExecutor(resolverId = "Query.node") { _, _, _, _, _ -> error("Inline nodes must not trigger another lookup") },
                        ),
                    ),
                    emptyMap(),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { value, _, _, _ ->
                    assertSame(tenantValue, value)
                    engineObjectDataOf(
                        fixture.schemas.loweredSchema.requireType("Item") as ViaductSchema.Object,
                        mapOf("id" to "item-id", "value" to "provided"),
                    )
                },
                selectionForestFactory = fixture.selectionForestFactory,
            )

            val result = fixture.execute(inputs, "{ item { id value } }")
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("item" to mapOf("id" to "item-id", "value" to "provided")), result.getData())
        }

    @Test
    fun `custom output conversion may intentionally return null for a non-null tenant value`() =
        runTest {
            val fixture = Fixture("type Query { value: String }")
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, _ -> "discarded" }
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    mapOf(("Query" to "value") to FieldResolverDispatcherImpl(executor)),
                    emptyMap(),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { _, _, _, _ -> null },
                selectionForestFactory = fixture.selectionForestFactory,
            )

            assertEquals(null, fixture.invoke(fixture.registry(inputs), "value"))
        }

    @ParameterizedTest(name = "{0} uses the {1} selection converter")
    @CsvSource("FIELD, ORDINARY", "IMMEDIATE_NODE, ORDINARY", "SHARED_NODE, SHARED_NODE")
    fun `dispatcher inputs convert selections and adapt the resolver result`(
        invocation: DispatcherInvocation,
        expectedConverter: SelectionConverter,
    ): Unit =
        runTest {
            val dispatchers = ItemDispatcherInputs(requestedFields = "value")
            val ordinarySelections = dispatchers.engineSelections("value")
            val sharedNodeSelections = dispatchers.nodeSelections("value")
            val tenantResult = dispatchers.tenantItem(value = "Warehouse label")
            val adaptedResult = dispatchers.engineItem(value = "Coastal Trail Map")

            val observed = dispatchers.invoke(
                invocation = invocation,
                ordinaryConverterReturns = ordinarySelections,
                sharedNodeConverterReturns = sharedNodeSelections,
                resolverReturns = tenantResult,
                outputAdapterReturns = adaptedResult,
            )

            val conversion = observed.selectionConversions.single()
            assertEquals(expectedConverter, conversion.converter)
            assertSame(dispatchers.requestedDemand, conversion.demand)
            assertSame(dispatchers.itemType, conversion.type)
            assertSame(dispatchers.dispatcherContext, conversion.context)
            assertSame(dispatchers.engineSchema.schema, conversion.context.fullSchema.schema)

            val expectedResolverSelections =
                if (expectedConverter == SelectionConverter.ORDINARY) ordinarySelections else sharedNodeSelections
            assertSame(expectedResolverSelections, observed.resolverSelections.single())

            val adaptation = observed.outputAdaptations.single()
            assertSame(tenantResult, adaptation.value)
            assertEquals("Item", (adaptation.sourceType as GraphQLObjectType).name)
            assertSame(dispatchers.requestedDemand, adaptation.demand)
            assertSame(dispatchers.dispatcherContext, adaptation.context)
            assertSame(dispatchers.engineSchema.schema, adaptation.context.fullSchema.schema)
            assertEquals("Coastal Trail Map", observed.result.get("value"))
        }

    @Test
    fun `nonselective node output adaptation receives empty demand whatever the caller demands`() =
        runTest {
            val fixture = Fixture("type Query { item: Item } interface Node { id: ID! } type Item implements Node { id: ID! value: String }")
            val type = fixture.schemas.loweredSchema.requireType("Item") as ViaductSchema.Object
            val demand = fixture.schemas.selectionsFrom("fragment Demand on Item { value }").second
            val raw = fixture.resolved("Item", mapOf("id" to "id"))
            val adaptedDemands = mutableListOf<SelectionForest>()
            val nodeExecutor = MockNodeUnbatchedResolverExecutor(typeName = "Item", isSelective = false) { _, _, _ -> raw }
            val inputs = dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    emptyMap(),
                    mapOf("Item" to viaduct.engine.runtime.NodeResolverDispatcherImpl(nodeExecutor)),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { value, _, selections, _ ->
                    adaptedDemands += selections
                    value
                },
                selectionForestFactory = fixture.selectionForestFactory,
            )

            inputs.nodeResolvers.getValue(type)("id", demand, fixture.resolutionContext)

            assertEquals(1, adaptedDemands.size)
            assertTrue(adaptedDemands.single().isEmpty())
        }

    @Test
    fun `node demand selections are equal when their demand and variable bindings are`() {
        val fixture = Fixture(NODE_SCHEMA)
        val selections = fixture.context.engineSelectionSetFactory.engineSelectionSet("User", "__typename", emptyMap())
        val demand = graphql.parser.Parser().parseDocument("{ __typename }").getDefinitionsOfType(graphql.language.OperationDefinition::class.java).single().selectionSet
        val other = graphql.parser.Parser().parseDocument("{ id }").getDefinitionsOfType(graphql.language.OperationDefinition::class.java).single().selectionSet

        assertEquals(selections.withNodeDemand(demand, mapOf("a" to 1)), selections.withNodeDemand(demand, mapOf("a" to 1)))
        assertEquals(selections.withNodeDemand(demand, mapOf("a" to 1)).hashCode(), selections.withNodeDemand(demand, mapOf("a" to 1)).hashCode())
        assertNotEquals(selections.withNodeDemand(demand, mapOf("a" to 1)), selections.withNodeDemand(demand, mapOf("a" to 2)))
        assertNotEquals(selections.withNodeDemand(demand, emptyMap()), selections.withNodeDemand(other, emptyMap()))
    }

    @Test
    fun `a selection converter without a node selection converter is rejected`() {
        val fixture = Fixture(NODE_SCHEMA)

        assertThrows<IllegalArgumentException> {
            dispatcherRegistryInputs(
                fullSchema = fixture.engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
                selectionSetConverter = { _, _, _ -> fixture.context.engineSelectionSetFactory.engineSelectionSet("User", "__typename", emptyMap()) },
                selectionForestFactory = fixture.selectionForestFactory,
            )
        }
    }

    @Test
    fun `node output adapter accepts null errors and references but rejects wrong objects`() =
        runTest {
            val fixture = Fixture(NODE_SCHEMA)
            val userType = fixture.schemas.loweredSchema.requireType("User") as ViaductSchema.Object
            val source = fixture.resolved("User", mapOf("id" to "id"))
            val target = fixture.schemas.loweredSchema.requireObjectField("Query", "user")
            val reference = RootFieldReferenceData.of(listOf(target), emptyMap())
            val error = EngineErrorData.of(IllegalStateException("adapted failure"))
            val typenameSelections = fixture.context.engineSelectionSetFactory.engineSelectionSet("User", "__typename", emptyMap())
            for (selective in listOf(false, true)) {
                var converted: Any? = null
                val executor = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = selective) { _, _, _ -> source }
                val inputs = dispatcherRegistryInputs(
                    fullSchema = fixture.engineSchema,
                    schemas = fixture.schemas,
                    dispatcherRegistry = DispatcherRegistry.Impl(
                        emptyMap(),
                        mapOf("User" to viaduct.engine.runtime.NodeResolverDispatcherImpl(executor)),
                        emptyMap(),
                        emptyMap(),
                    ),
                    outputAdapter = ResolverOutputAdapter { _, _, _, _ -> converted },
                    selectionSetConverter = { _, _, _ -> typenameSelections },
                    nodeSelectionSetConverter = { _, _, _ ->
                        typenameSelections.withNodeDemand(graphql.language.SelectionSet.newSelectionSet().build(), emptyMap())
                    },
                    selectionForestFactory = fixture.selectionForestFactory,
                )
                val node = inputs.nodeResolvers.getValue(userType)
                for (value in listOf(null, error, reference)) {
                    converted = value
                    assertSame(value, node("id", selectionForestOf(), fixture.resolutionContext))
                }
                converted = fixture.resolved("Other", mapOf("id" to "id"))
                assertThrows<IllegalArgumentException> { node("id", selectionForestOf(), fixture.resolutionContext) }
                converted = "not an object"
                assertThrows<IllegalStateException> { node("id", selectionForestOf(), fixture.resolutionContext) }
            }
        }

    @Test
    fun `dispatcher shims turn tenant failures into errors with the original cause`() =
        runTest {
            val failures = listOf(
                IllegalStateException("tenant failure"),
                CancellationException("resolver-local timeout"),
                NoSuchMethodError("tenant dependency mismatch"),
                AssertionError("tenant assertion"),
            )
            for (failure in failures) {
                assertSame(failure, assertInstanceOf(EngineErrorData::class.java, invokeDispatcherFieldResolver { throw failure }).cause)
                assertSame(failure, assertInstanceOf(EngineErrorData::class.java, invokeDispatcherNodeResolver { throw failure }).cause)
            }
        }

    @Test
    fun `field dispatcher preserves stored error data from dependency reads`(): Unit =
        runTest {
            val error = EngineErrorData.of(IllegalStateException("Dependency unavailable"))

            val result = invokeDispatcherFieldResolver { throw EngineErrorDataReadException.of(error) }

            assertSame(error, result)
        }

    @Test
    fun `node dispatcher preserves stored error data from dependency reads`(): Unit =
        runTest {
            val error = EngineErrorData.of(IllegalStateException("Dependency unavailable"))

            val result = invokeDispatcherNodeResolver { throw EngineErrorDataReadException.of(error) }

            assertSame(error, result)
        }

    @Test
    fun `dispatcher shims propagate JVM failures`() =
        runTest {
            for (failure in listOf(OutOfMemoryError("fatal dispatcher failure"), InterruptedException("interrupted dispatcher"))) {
                assertSame(failure, assertThrows<Throwable> { invokeDispatcherFieldResolver { throw failure } })
                assertSame(failure, assertThrows<Throwable> { invokeDispatcherNodeResolver { throw failure } })
            }
        }

    @Test
    fun `dispatcher shims propagate caller cancellation instead of returning error data`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            var returned: Any? = null
            val call = async {
                returned = invokeDispatcherFieldResolver {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }

            started.await()
            call.cancelAndJoin()

            assertNull(returned)
        }

    private suspend fun invokeDispatcherFieldResolver(resolver: suspend () -> Any?): Any? {
        val fixture = Fixture("type Query { value: Int }")
        val inputs = fixture.dispatch(
            fields = mapOf(("Query" to "value") to MockFieldUnbatchedResolverExecutor(resolverId = "Query.value") { _, _, _, _, _ -> resolver() }),
        )
        return fixture.invoke(fixture.registry(inputs), "value")
    }

    private suspend fun invokeDispatcherNodeResolver(resolver: suspend () -> EngineObjectData): Any? {
        val fixture = Fixture(NODE_SCHEMA)
        val inputs = fixture.dispatch(nodes = mapOf("User" to MockNodeUnbatchedResolverExecutor(typeName = "User") { _, _, _ -> resolver() }))
        val userType = fixture.schemas.loweredSchema.requireType("User") as ViaductSchema.Object
        return inputs.nodeResolvers.getValue(userType)("id", selectionForestOf(), fixture.resolutionContext)
    }

    @Test
    fun `nonselective field invocation preserves complete output and payload identity`() =
        runTest {
            val fixture = Fixture("type Query { boxes: [Box] } type Box { requested: String extra: String }")
            val box = fixture.resolved("Box", mapOf("requested" to "kept", "extra" to "retained"))
            val output = listOf(box, null)
            val executor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.boxes") { _, _, _, _, _ -> output }
            val registry = fixture.registry(fixture.adapt(fields = listOf(("Query" to "boxes") to executor)))
            val demand = fixture.schemas.selectionsFrom("fragment Demand on Box { requested }").second

            val actual = fixture.invoke(registry, "boxes", demand)

            assertSame(output, actual)
            assertEquals("retained", box.get("extra"))
        }

    @Test
    fun `node supplied argumentless registered fields suppress their standard resolver`() =
        runTest {
            for (selective in listOf(false, true)) {
                for (supplied in listOf(true, false)) {
                    val fixture = Fixture(
                        "type Query { user: User node(id: ID!): Node } interface Node { id: ID! } " +
                            "type User implements Node { id: ID! name: String computed: Int }",
                    )
                    val output = fixture.resolved("User", mapOf("name" to "Ada") + if (supplied) mapOf("computed" to 7) else emptyMap())
                    var standardCalls = 0
                    val user = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user") { _, _, _, _, context ->
                        context.createNodeReference("authoritative", output.type)
                    }
                    val computed = MockFieldUnbatchedResolverExecutor(resolverId = "User.computed") { _, _, _, _, _ ->
                        standardCalls++
                        99
                    }
                    val node = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = selective) { _, _, _ -> output }
                    val inputs = fixture.adapt(
                        fields = listOf(("Query" to "user") to user, ("User" to "computed") to computed),
                        nodes = listOf("User" to node),
                    )

                    val result = fixture.execute(inputs, "{ user { id name computed } }")

                    assertTrue(result.errors.isEmpty(), result.errors.toString())
                    assertEquals(mapOf("user" to mapOf("id" to "authoritative", "name" to "Ada", "computed" to if (supplied) 7 else 99)), result.getData())
                    assertEquals(if (supplied) 0 else 1, standardCalls)
                }
            }
        }

    @Test
    fun `field and node executors may overreturn without reading or activating extras`() =
        runTest {
            for (selective in listOf(false, true)) {
                for (throughNode in listOf(false, true)) {
                    val fixture = Fixture(
                        "type Query { user: User lookup: User node(id: ID!): Node } interface Node { id: ID! } " +
                            "type User implements Node { id: ID! name: String child: User peers: [User] extra: String ignored: User ignoredList: [User] }",
                    )
                    val schema = fixture.schemas.loweredSchema
                    val type = schema.requireType("User") as ViaductSchema.Object
                    val lookup = schema.requireObjectField("Query", "lookup")
                    val reads = mutableListOf<String>()
                    val reference = RootFieldReferenceData.of(path = listOf(lookup), arguments = emptyMap())

                    fun source(fields: Map<String, Any?>): EngineObjectData.Sync {
                        val data = engineObjectDataOf(type, fields)
                        return object : EngineObjectData.Sync by data {
                            override fun get(selection: String): Any? {
                                reads += selection
                                return data.get(selection)
                            }
                        }
                    }
                    val extras = mapOf(
                        "extra" to EngineErrorData.of(IllegalStateException("undemanded error")),
                        "ignored" to reference,
                        "ignoredList" to listOf(reference),
                    )
                    val child = source(mapOf("name" to "child") + extras)
                    val output = source(mapOf("id" to "payload", "name" to "Ada", "child" to child, "peers" to listOf(child, null)) + extras)
                    var extraCalls = 0
                    val user = MockFieldUnbatchedResolverExecutor(resolverId = "Query.user", isSelective = selective) { _, _, _, _, context ->
                        if (throughNode) context.createNodeReference("authoritative", output.type) else output
                    }
                    val unused = MockFieldUnbatchedResolverExecutor(resolverId = "Query.lookup") { _, _, _, _, _ ->
                        extraCalls++
                        output
                    }
                    val node = MockNodeUnbatchedResolverExecutor(typeName = "User", isSelective = selective) { _, _, _ -> output }
                    var extraChecks = 0
                    val adapted = fixture.adapt(fields = listOf(("Query" to "user") to user, ("Query" to "lookup") to unused), nodes = listOf("User" to node))
                    val inputs = ExecutorRegistryInputs(
                        fieldResolvers = adapted.fieldResolvers,
                        nodeResolvers = adapted.nodeResolvers,
                        variableProviders = adapted.variableProviders,
                        fieldCheckers = mapOf(
                            schema.requireObjectField("User", "extra") to FieldCheckerResolver.of(schema.requireObjectField("User", "extra"), schema.requireQueryTypeDef()) { _, _, _ ->
                                extraChecks++
                                CheckerResult.Success
                            },
                        )
                    )

                    reads.clear()
                    val result = fixture.execute(inputs, "{ user { alias: name child { name } peers { name } } }")

                    assertTrue(result.errors.isEmpty(), result.errors.toString())
                    assertEquals(mapOf("user" to mapOf("alias" to "Ada", "child" to mapOf("name" to "child"), "peers" to listOf(mapOf("name" to "child"), null))), result.getData())
                    assertEquals(0, extraCalls)
                    assertEquals(0, extraChecks)
                    assertTrue(reads.none { it in extras }, reads.toString())
                    assertTrue(output.isPresent("extra"))
                }
            }
        }

    enum class DispatcherInvocation { FIELD, IMMEDIATE_NODE, SHARED_NODE }

    enum class SelectionConverter { ORDINARY, SHARED_NODE }

    private data class SelectionConversion(
        val converter: SelectionConverter,
        val demand: SelectionForest,
        val type: ViaductSchema.CompositeTypeDef,
        val context: EngineExecutionContext,
    )

    private data class OutputAdaptation(
        val value: Any?,
        val sourceType: GraphQLOutputType,
        val demand: SelectionForest,
        val context: EngineExecutionContext,
    )

    private data class DispatcherInvocationResult(
        val selectionConversions: List<SelectionConversion>,
        val resolverSelections: List<EngineSelectionSet?>,
        val outputAdaptations: List<OutputAdaptation>,
        val result: EngineObjectData.Sync,
    )

    private class ItemDispatcherInputs(requestedFields: String) {
        private val fixture = Fixture("type Query { item: Item } interface Node { id: ID! } type Item implements Node { id: ID! value: String }")
        private val schema = fixture.schemas.loweredSchema
        val itemType = schema.requireType("Item") as ViaductSchema.Object
        val requestedDemand = fixture.schemas.selectionsFrom("fragment Demand on Item { $requestedFields }").second
        val dispatcherContext get() = fixture.dispatcherContext
        val engineSchema get() = fixture.engineSchema

        fun engineSelections(fields: String) = fixture.context.engineSelectionSetFactory.engineSelectionSet("Item", fields, emptyMap())

        fun nodeSelections(fields: String): NodeDemandSelections = engineSelections(fields).withNodeDemand(graphql.language.SelectionSet.newSelectionSet().build(), emptyMap())

        fun tenantItem(value: String) = fixture.resolved("Item", mapOf("id" to "item", "value" to value))

        fun engineItem(value: String) = engineObjectDataOf(itemType, mapOf("value" to value))

        suspend fun invoke(
            invocation: DispatcherInvocation,
            ordinaryConverterReturns: EngineSelectionSet,
            sharedNodeConverterReturns: NodeDemandSelections,
            resolverReturns: EngineObjectData.Sync,
            outputAdapterReturns: EngineObjectData.Sync,
        ): DispatcherInvocationResult {
            fixture.sharesNodeLookups = invocation == DispatcherInvocation.SHARED_NODE
            val selectionConversions = mutableListOf<SelectionConversion>()
            val resolverSelections = mutableListOf<EngineSelectionSet?>()
            val outputAdaptations = mutableListOf<OutputAdaptation>()
            val fieldExecutor = MockFieldUnbatchedResolverExecutor(resolverId = "Query.item", isSelective = true) { _, _, _, selections, _ ->
                resolverSelections += selections
                resolverReturns
            }
            val nodeExecutor = MockNodeUnbatchedResolverExecutor(typeName = "Item", isSelective = true) { _, selections, _ ->
                resolverSelections += selections
                resolverReturns
            }
            val inputs = dispatcherRegistryInputs(
                fullSchema = engineSchema,
                schemas = fixture.schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    mapOf(("Query" to "item") to FieldResolverDispatcherImpl(fieldExecutor)),
                    mapOf("Item" to viaduct.engine.runtime.NodeResolverDispatcherImpl(nodeExecutor)),
                    emptyMap(),
                    emptyMap(),
                ),
                outputAdapter = ResolverOutputAdapter { value, sourceType, demand, context ->
                    outputAdaptations += OutputAdaptation(value, sourceType, demand, context)
                    outputAdapterReturns
                },
                selectionSetConverter = { demand, type, context ->
                    selectionConversions += SelectionConversion(SelectionConverter.ORDINARY, demand, type, context)
                    ordinaryConverterReturns
                },
                nodeSelectionSetConverter = { demand, type, context ->
                    selectionConversions += SelectionConversion(SelectionConverter.SHARED_NODE, demand, type, context)
                    sharedNodeConverterReturns
                },
                selectionForestFactory = fixture.selectionForestFactory,
            )
            val result = if (invocation == DispatcherInvocation.FIELD) {
                val query = schema.requireQueryTypeDef()
                val field = schema.requireObjectField("Query", "item")
                val root = engineObjectDataOf(query)
                val resolver = inputs.fieldResolvers.getValue(field).assemble(field, query, emptyMap(), fixture.selectionForestFactory, {})
                resolver(root, root, Arguments.Resolved.of(field, emptyMap()), requestedDemand, fixture.resolutionContext)
            } else {
                inputs.nodeResolvers.getValue(itemType)("item", requestedDemand, fixture.resolutionContext)
            }
            return DispatcherInvocationResult(selectionConversions, resolverSelections, outputAdaptations, result as EngineObjectData.Sync)
        }
    }

    private class Fixture(val sdl: String) {
        val selectionForestFactory = SelectionForestFactory()
        val engineSchema = EngineSchema(UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl)))
        val schemas = ViaductAndGJSchema.fromGraphQLSchema(engineSchema.schema)
        val context = ContextMocks(myFullSchema = engineSchema, myRequestContext = Any()).engineExecutionContextImpl
        var sharesNodeLookups = false
        val dispatcherContext: Runtime2NodeLoaderContext =
            object : Runtime2NodeLoaderContext, EngineExecutionContext by context {
                private val fieldLoaders = ConcurrentHashMap<String, FieldLoader>()
                private val nodeLoaders = ConcurrentHashMap<String, NodeDataLoader>()

                override fun fieldDataLoader(resolver: FieldResolverExecutor): FieldLoader =
                    fieldLoaders.computeIfAbsent(resolver.resolverId) { FieldDataLoader(resolver, dispatchStrategy = Runtime2DispatchStrategy) }

                override fun nodeDataLoader(resolver: NodeResolverExecutor): NodeDataLoader =
                    nodeLoaders.computeIfAbsent(resolver.typeName) { NodeDataLoader(resolver, SelectiveNodeReuse.COVERING, dispatchStrategy = Runtime2DispatchStrategy) }

                override fun nodeDataLoader(
                    resolver: NodeResolverExecutor,
                    invocation: ResolutionExecutionContext,
                ): NodeDataLoader = nodeDataLoader(resolver)

                override fun sharesNodeLookups(
                    isBatching: Boolean,
                    metadata: ResolverMetadata,
                    invocation: ResolutionExecutionContext,
                ) = sharesNodeLookups

                override fun discardNodeLoaders() = Unit
            }
        val resolutionContext =
            object : ResolutionExecutionContext by ResolutionExecutionContext.Unsupported {
                override val engineExecutionContext: EngineExecutionContext = dispatcherContext
            }

        fun resolved(
            typeName: String,
            fields: Map<String, Any?>
        ): ResolvedEngineObjectData = ResolvedEngineObjectData(engineSchema.schema.getObjectType(typeName), fields)

        fun adapt(
            fields: List<Pair<Pair<String, String>, FieldResolverExecutor>> = emptyList(),
            nodes: List<Pair<String, NodeResolverExecutor>> = emptyList(),
            includeBuiltIns: Boolean = true,
        ): ExecutorRegistryInputs =
            executorRegistryInputs(
                fullSchema = engineSchema,
                schemas = schemas,
                fieldExecutors = fields,
                nodeExecutors = nodes,
                context = context,
                includeDefaultQueryNodeResolvers = includeBuiltIns,
                selectionForestFactory = selectionForestFactory,
            )

        fun dispatch(
            fields: Map<Pair<String, String>, FieldResolverExecutor> = emptyMap(),
            nodes: Map<String, NodeResolverExecutor> = emptyMap(),
        ): ExecutorRegistryInputs =
            dispatcherRegistryInputs(
                fullSchema = engineSchema,
                schemas = schemas,
                dispatcherRegistry = DispatcherRegistry.Impl(
                    fields.mapValues { FieldResolverDispatcherImpl(it.value) },
                    nodes.mapValues { viaduct.engine.runtime.NodeResolverDispatcherImpl(it.value) },
                    emptyMap(),
                    emptyMap(),
                ),
                selectionForestFactory = selectionForestFactory,
            )

        fun registry(inputs: ExecutorRegistryInputs): ResolverRegistry =
            resolverRegistryOf(
                schema = schemas,
                fieldResolvers = inputs.fieldResolvers,
                nodeResolvers = inputs.nodeResolvers,
                fieldCheckers = inputs.fieldCheckers,
                typeCheckers = inputs.typeCheckers,
                variableProviders = inputs.variableProviders,
                selectionForestFactory = selectionForestFactory,
            )

        suspend fun execute(
            inputs: ExecutorRegistryInputs,
            query: String,
            registry: ResolverRegistry = registry(inputs),
            precomputedClosure: Boolean = false,
        ): ExecutionResult {
            val graphQLSchema =
                SchemaGenerator().makeExecutableSchema(
                    SchemaParser().parse(sdl),
                    RuntimeWiring.newRuntimeWiring()
                        .wiringFactory(Runtime2WiringFactory(schemas.loweredSchema))
                        .build(),
                )
            return GraphQL.newGraphQL(graphQLSchema)
                .queryExecutionStrategy(
                    Runtime2ExecutionStrategy(
                        world = Assumptions.of(schemas.loweredSchema, registry, usePrecomputedConstructionDemand = precomputedClosure),
                        sourceSchema = schemas.graphQLSchema,
                        resolverCoroutineContext = Dispatchers.Unconfined,
                        engineExecutionContextFactory = { dispatcherContext },
                    ),
                ).instrumentation(RequestLifetimeInstrumentation())
                .build()
                .executeAsync(ExecutionInput.newExecutionInput().query(query).build())
                .await()
        }

        suspend fun invoke(
            registry: ResolverRegistry,
            name: String,
            selections: SelectionForest = selectionForestOf(),
        ): Any? {
            val field = schemas.loweredSchema.requireObjectField("Query", name)
            val root = registry.createRootQueryInput()
            return registry.resolver(field)(
                input = root,
                queryValue = root,
                arguments = Arguments.Resolved.of(field, emptyMap()),
                selections = selections,
                executionContext = resolutionContext,
            )
        }
    }

    private companion object {
        const val NODE_SCHEMA = "type Query { node(id: ID!): Node user: User } interface Node { id: ID! } type User implements Node { id: ID! } type Other implements Node { id: ID! }"
    }
}
