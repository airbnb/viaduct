@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.GraphQLError
import graphql.GraphqlErrorBuilder
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.ExecutionContext
import graphql.execution.preparsed.PreparsedDocumentProvider
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.ResolveSelectionSetOptions
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.ResolverType
import viaduct.engine.api.instrumentation.resolver.ResolverFunction
import viaduct.engine.api.instrumentation.resolver.ViaductResolverInstrumentation
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockCheckerExecutorFactory
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.runStandardViaductFeatureTest
import viaduct.engine.runtime2.Engine2
import viaduct.engine.runtime2.airbnb.DispatcherResolverRegistryFactory
import viaduct.engine.runtime2.airbnb.Engine2ResolverRegistryFactory
import viaduct.engine.runtime2.airbnb.resolverRegistryWithRequestDependencies
import viaduct.engine.runtime2.bootstrap.dispatcherRegistryInputs
import viaduct.engine.runtime2.bootstrap.resolverRegistryOf
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.DocumentProviderFactory
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

class Engine2StandardViaductTest {
    @Test
    fun `feature harness leaves batching disabled by default`() {
        assertFalse(EngineConfiguration.featureTestDefault.flagManager.isEnabled(FlagManager.Flags.ENGINE2_BATCHING))
    }

    @ParameterizedTest(name = "ENGINE2_BATCHING={0}")
    @ValueSource(booleans = [false, true])
    fun `feature harness respects the explicit batching flag`(batchingEnabled: Boolean) {
        val flags = RecordingFlagManager(
            flag = FlagManager.Flags.ENGINE2_BATCHING,
            enabled = batchingEnabled,
            fallback = EngineConfiguration.featureTestDefault.flagManager,
        )
        val module = EngineTestModule("extend type Query { value: Int @resolver }") {
            fieldWithValue("Query" to "value", 7)
        }

        module.runStandardViaductFeatureTest(
            engine2Enabled = true,
            engineConfig = EngineConfiguration.featureTestDefault.copy(flagManager = flags),
        ) {
            assertInstanceOf(Engine2::class.java, engine)
            runQuery("{ value }").assertJson("{data: {value: 7}}")
        }

        assertEquals(
            batchingEnabled,
            flags.lastReadValue(FlagManager.Flags.ENGINE2_BATCHING),
        )
    }

    @Test
    fun `an item failure preserves other results from a batching capable executor`() {
        val failure = IllegalStateException("item 2 failed")
        val module = valueQueryModule { key ->
            if (key == 2) Result.failure(failure) else Result.success(key * 10)
        }

        module.runRuntime2FeatureTest {
            val result = runQueryWithTimeout(
                """
                {
                  first: value(key: 1)
                  middle: value(key: 2)
                  last: value(key: 3)
                }
                """.trimIndent(),
            )

            assertEquals(mapOf("first" to 10, "middle" to null, "last" to 30), result.getData())
            assertEquals(listOf(listOf("middle")), result.errors.map { it.path })
            assertTrue(result.errors.single().message.contains("item 2 failed"))
        }
    }

    @Test
    fun `an executor exception preserves unrelated fields`() {
        val failure = IllegalStateException("executor call failed")
        val module = valueAndBrokenQueryModule(
            resolveValue = { key -> key * 10 },
            resolveBroken = { throw failure },
        )

        module.runRuntime2FeatureTest {
            val result = runQueryWithTimeout(
                """
                {
                  first: broken(key: 1)
                  second: broken(key: 2)
                  healthy: value(key: 3)
                }
                """.trimIndent(),
            )

            assertEquals(mapOf("first" to null, "second" to null, "healthy" to 30), result.getData())
            assertEquals(2, result.errors.size)
            assertEquals(setOf(listOf("first"), listOf("second")), result.errors.map { it.path }.toSet())
            assertTrue(result.errors.all { it.message.contains("executor call failed") })
        }
    }

    @Test
    fun `awaiting a cancelled deferred in an active resolver publishes a local field error`() {
        // This deferred has no parent, so its cancellation leaves the receiving resolver active.
        val cancelledValue = CompletableDeferred<Int>().apply {
            cancel(CancellationException("independent value cancelled"))
        }
        var receivingResolverWasActive = false
        val module = valueAndBrokenQueryModule(
            resolveValue = { key -> key * 10 },
            resolveBroken = {
                try {
                    cancelledValue.await()
                    error("Cancelled value unexpectedly completed")
                } catch (cancellation: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    receivingResolverWasActive = true
                    throw cancellation
                }
            },
        )

        module.runRuntime2FeatureTest {
            val result = runQueryWithTimeout(
                """
                {
                  first: value(key: 1)
                  middle: broken(key: 2)
                  last: value(key: 3)
                }
                """.trimIndent(),
            )

            assertTrue(receivingResolverWasActive)
            assertEquals(mapOf("first" to 10, "middle" to null, "last" to 30), result.getData())
            assertEquals(listOf(listOf("middle")), result.errors.map { it.path })
            assertTrue(result.errors.single().message.contains("independent value cancelled"))
        }
    }

    @Test
    fun `invocation metadata belongs to the active GraphQL call including nested direct calls`() {
        val sdl = "extend type Query { probe: String @resolver value: String @resolver }"
        val module = EngineTestModule(sdl) {
            fieldWithValue("Query" to "probe", "unused")
            fieldWithValue("Query" to "value", "unused")
        }
        val invocations = mutableListOf<ExecutionContext>()
        val viaduct = StandardViaduct.Builder()
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .withEngine2ResolverRegistryFactory(
                Engine2ResolverRegistryFactory { _, schemas, _, _ ->
                    val schema = schemas.loweredSchema
                    resolverRegistryOf(
                        schema = schemas,
                        nodeResolvers = emptyMap(),
                        variableProviders = emptyMap(),
                        fieldResolvers = mapOf(
                            schema.requireObjectField("Query", "probe") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, resolution ->
                                val context = resolution.engineExecutionContext as Engine2ExecutionContext
                                val outer = context.graphQLExecutionContext
                                assertEquals("Outer", outer.operationDefinition.name)
                                assertEquals("outer request", context.requestContext)
                                val graphQL = (context.engine as EngineGraphQLJavaCompat).getGraphQL()
                                val nested = graphQL.executeAsync(
                                    graphql.ExecutionInput.newExecutionInput()
                                        .query("query Nested { ...Value } fragment Value on Query { value }")
                                        .context("nested request")
                                        .build(),
                                ).await()
                                assertEquals(emptyList<GraphQLError>(), nested.errors)
                                assertEquals(mapOf("value" to "nested request"), nested.getData())
                                assertSame(outer, context.graphQLExecutionContext)
                                invocations.add(outer)
                                "done"
                            },
                            schema.requireObjectField("Query", "value") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, resolution ->
                                val context = resolution.engineExecutionContext as Engine2ExecutionContext
                                val invocation = context.graphQLExecutionContext
                                assertEquals("Nested", invocation.operationDefinition.name)
                                assertEquals(setOf("Value"), invocation.fragmentsByName.keys)
                                assertEquals("nested request", invocation.getContext<Any?>())
                                invocations.add(invocation)
                                context.requestContext
                            },
                        ),
                    )
                }
            )
            .build()

        val result = runBlocking {
            viaduct.execute(ExecutionInput.create("query Outer { probe }", requestContext = "outer request"), SchemaId.Base)
        }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(mapOf("probe" to "done"), result.getData())
        assertEquals(listOf("Nested", "Outer"), invocations.map { it.operationDefinition.name })
        assertTrue(invocations[0] !== invocations[1])
    }

    @Test
    fun `one shared registry selects request dependencies without rebuilding`() {
        val defaultCalls = AtomicInteger()
        val alternativeCalls = AtomicInteger()
        val factoryCalls = AtomicInteger()
        val sdl = "extend type Query { adapted: String @resolver dependency: String @resolver }"
        val module = EngineTestModule(sdl) {
            field("Query" to "dependency") {
                resolver {
                    fn { _, _, _, _, _ ->
                        defaultCalls.incrementAndGet()
                        "default"
                    }
                }
            }
            field("Query" to "adapted") {
                resolver {
                    objectSelections("dependency")
                    fn { _, objectValue, _, _, _ -> objectValue.get("dependency") }
                }
            }
        }
        val viaduct = StandardViaduct.Builder()
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .withEngine2ResolverRegistryFactory(
                Engine2ResolverRegistryFactory { fullSchema, schemas, dispatchers, selectivity ->
                    factoryCalls.incrementAndGet()
                    val inputs = dispatcherRegistryInputs(fullSchema, schemas, dispatchers, selectivity)
                    val schema = schemas.loweredSchema
                    val field = schema.requireObjectField("Query", "adapted")
                    val fields = inputs.fieldResolvers.mapValues { (coordinate, definition) ->
                        if (coordinate != field) {
                            definition
                        } else {
                            definition
                                .mapFunction { modern ->
                                    { input, queryInput, arguments, demand, extra, context ->
                                        if (context.engineExecutionContext?.requestContext == "alternative") {
                                            alternativeCalls.incrementAndGet()
                                            "alternative"
                                        } else {
                                            modern(input, queryInput, arguments, demand, extra, context)
                                        }
                                    }
                                }
                        }
                    }
                    resolverRegistryWithRequestDependencies(
                        schema = schemas,
                        fieldResolvers = fields,
                        nodeResolvers = inputs.nodeResolvers,
                        fieldCheckers = inputs.fieldCheckers,
                        typeCheckers = inputs.typeCheckers,
                        variableProviders = inputs.variableProviders,
                        fieldDependenciesEnabled = mapOf(field to { context -> context?.requestContext != "alternative" }),
                    )
                },
            ).build()
        viaduct.engineRegistry.getEngine(SchemaId.Base)
        val requestContext = Any()
        assertSame(requestContext, viaduct.createEngineExecutionContext(SchemaId.Base, requestContext).requestContext)
        for (incrementalExecution in listOf(false, true)) {
            val context = viaduct.createEngineExecutionContext(SchemaId.Base, requestContext, incrementalExecution)
            assertSame(requestContext, context.requestContext)
        }
        val createdFactories = factoryCalls.get()
        assertTrue(createdFactories > 0)

        for ((index, mode) in listOf("default", "alternative", "default").withIndex()) {
            val result = runBlocking {
                viaduct.execute(ExecutionInput.create("{ adapted }", requestContext = mode), SchemaId.Base)
            }
            assertEquals(emptyList<GraphQLError>(), result.errors)
            assertEquals(mapOf("adapted" to mode), result.getData())
            assertEquals(if (index == 2) 2 else 1, defaultCalls.get())
            assertEquals(if (index == 0) 0 else 1, alternativeCalls.get())
            assertEquals(createdFactories, factoryCalls.get(), "Factories belong to the schema, not individual requests")
        }
    }

    @Test
    fun `base and full-schema engines share the lowered full schema`() {
        val sdl = "extend type Query { publicField: String @resolver internalOnly: String @resolver @tenantLocal }"
        val module = EngineTestModule(sdl) {
            fieldWithValue("Query" to "publicField", "public")
            fieldWithValue("Query" to "internalOnly", "internal")
        }
        val lowered = mutableListOf<ViaductAndGJSchema>()
        val registry = StandardViaduct.Builder()
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .withEngine2ResolverRegistryFactory(
                Engine2ResolverRegistryFactory { fullSchema, schemas, dispatchers, selectivity ->
                    lowered += schemas
                    DispatcherResolverRegistryFactory.create(fullSchema, schemas, dispatchers, selectivity)
                }
            )
            .build()
            .engineRegistry

        val baseEngine = registry.getEngine(SchemaId.Base)
        val fullSchemaEngine = registry.getFullSchemaEngine()

        assertTrue(baseEngine.schema !== fullSchemaEngine.schema)
        assertEquals(2, lowered.size)
        assertSame(registry.getFullSchema().schema, lowered[0].graphQLSchema)
        assertSame(lowered[0], lowered[1])
    }

    @Test
    fun `engine2 attributes production resolver failures to their response path`() {
        val sdl =
            """
            extend type Query {
                failure: String @resolver
            }
            """.trimIndent()
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "failure") {
                    resolver {
                        fn { _, _, _, _, _ -> throw IllegalStateException("resolver failed") }
                    }
                }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(operationText = "{ attributed: failure }"),
                    SchemaId.Base,
                )
            }

        assertEquals(mapOf("attributed" to null), result.getData())
        assertEquals(listOf("attributed"), result.errors.single().path)
    }

    @Test
    fun `engine2 sends stored resolver failures through the configured exception handler`() {
        val sdl = "extend type Query { failure: String @resolver }"
        val failure = IllegalStateException("private resolver failure")
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "failure") {
                    resolver {
                        fn { _, _, _, _, _ -> throw failure }
                    }
                }
            }
        val handlerCalls = AtomicInteger()
        val handler =
            DataFetcherExceptionHandler { parameters ->
                handlerCalls.incrementAndGet()
                assertSame(failure, parameters.exception)
                val errors =
                    listOf("FIRST", "SECOND").map { code ->
                        GraphqlErrorBuilder.newError(parameters.dataFetchingEnvironment)
                            .message("Public message $code")
                            .extensions(mapOf("code" to code))
                            .build()
                    }
                CompletableFuture.completedFuture(
                    DataFetcherExceptionHandlerResult.newResult().errors(errors).build(),
                )
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withDataFetcherExceptionHandler(handler)
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(operationText = "{ attributed: failure }"),
                    SchemaId.Base,
                )
            }

        assertEquals(1, handlerCalls.get())
        assertEquals(mapOf("attributed" to null), result.getData())
        assertEquals(listOf("Public message FIRST", "Public message SECOND"), result.errors.map { it.message })
        assertEquals(listOf(mapOf("code" to "FIRST"), mapOf("code" to "SECOND")), result.errors.map { it.extensions })
        assertEquals(listOf(listOf("attributed"), listOf("attributed")), result.errors.map { it.path })
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `engine2 receives StandardViaduct operation inputs through its preparsed document provider`(batchingEnabled: Boolean) {
        val sdl =
            """
            extend type Query {
                echo(value: String!): String @resolver
            }
            """.trimIndent()
        val requestContext = Any()
        val resolverCalls = AtomicInteger()
        val preparsedDocumentCalls = AtomicInteger()
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "echo") {
                    resolver {
                        fn { arguments, _, _, _, context ->
                            assertSame(requestContext, context.requestContext)
                            resolverCalls.incrementAndGet()
                            arguments.getValue("value")
                        }
                    }
                }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withDocumentProviderFactory(
                    DocumentProviderFactory { _, _ ->
                        PreparsedDocumentProvider { input, parseAndValidate ->
                            preparsedDocumentCalls.incrementAndGet()
                            CompletableFuture.completedFuture(parseAndValidate.apply(input))
                        }
                    },
                ).withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean =
                            flag == FlagManager.Flags.ENGINE2_ENABLED ||
                                (flag == FlagManager.Flags.ENGINE2_BATCHING && batchingEnabled)
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(
                        operationText =
                            """
                            query Ignored { echo(value: "ignored") }
                            query Selected(${'$'}value: String!) { echo(value: ${'$'}value) }
                            """.trimIndent(),
                        operationName = "Selected",
                        variables = mapOf("value" to "selected"),
                        requestContext = requestContext,
                    ),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(mapOf("echo" to "selected"), result.getData())
        assertEquals(1, resolverCalls.get())
        assertEquals(1, preparsedDocumentCalls.get())
    }

    @Test
    fun `engine2 scoped execution resolves private full-schema inputs`() {
        val sdl =
            """
            extend type Query @scope(to: ["scoped"]) {
                publicValue: Int @resolver
            }

            extend type Query @scope(to: ["private"]) {
                privateValue: Int @resolver
            }
            """.trimIndent()
        val suppliedModule =
            EngineTestModule(sdl) {
                fieldWithValue("Query" to "privateValue", 3)
                field("Query" to "publicValue") {
                    resolver {
                        objectSelections("privateValue")
                        fn { _, objectValue, _, _, _ -> objectValue.get("privateValue") }
                    }
                }
            }
        val schemaId = SchemaId.Scoped("scoped", setOf("scoped"))
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(
                    SchemaConfiguration.fromSdl(
                        sdl,
                        scopes =
                            setOf(
                                SchemaConfiguration.ScopeConfig.Scoped(
                                    id = "scoped",
                                    scopeIds = setOf("scoped"),
                                ),
                            ),
                    ),
                ).withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(operationText = "{ publicValue }"),
                    schemaId,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(mapOf("publicValue" to 3), result.getData())
    }

    @Test
    fun `engine2 invokes production node resolver instrumentation once`() {
        val sdl =
            """
            type User implements Node {
                id: ID!
                name: String!
            }
            """.trimIndent()
        val nodeResolverCalls = AtomicInteger()
        val nodeInstrumentationCalls = AtomicInteger()
        val suppliedModule =
            EngineTestModule(sdl) {
                type("User") {
                    nodeUnbatchedExecutor(selective = true) { _, _, _ ->
                        nodeResolverCalls.incrementAndGet()
                        createEngineObjectData(
                            objectType,
                            mapOf("name" to "Ada"),
                        )
                    }
                }
            }
        val instrumentation =
            object : ViaductResolverInstrumentation {
                override fun <T> instrumentResolverExecution(
                    resolver: ResolverFunction<T>,
                    parameters: ViaductResolverInstrumentation.InstrumentExecuteResolverParameters,
                    state: ViaductResolverInstrumentation.InstrumentationState?,
                ): ResolverFunction<T> =
                    if (parameters.fieldCoordinate == null) {
                        ResolverFunction {
                            nodeInstrumentationCalls.incrementAndGet()
                            resolver.resolve()
                        }
                    } else {
                        resolver
                    }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withResolverInstrumentation(instrumentation)
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()
        val globalId = Base64.getEncoder().encodeToString("User:u1".toByteArray())

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(
                        operationText =
                            """
                            query Node(${'$'}id: ID!) {
                                node(id: ${'$'}id) {
                                    __typename
                                    ... on User { name }
                                }
                            }
                            """.trimIndent(),
                        variables = mapOf("id" to globalId),
                    ),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(
            mapOf("node" to mapOf("__typename" to "User", "name" to "Ada")),
            result.getData(),
        )
        assertEquals(1, nodeResolverCalls.get())
        assertEquals(1, nodeInstrumentationCalls.get())
    }

    @Suppress("DEPRECATION")
    @Test
    fun `engine2 executes a single subscription event through its subscription root`() {
        val sdl =
            """
            extend type Query {
                noop: String @resolver
            }

            extend type Subscription {
                events: String @resolver
            }
            """.trimIndent()
        val resolverCalls = AtomicInteger()
        val suppliedModule =
            EngineTestModule(sdl) {
                fieldWithValue("Query" to "noop", "noop")
                field("Subscription" to "events") {
                    resolver {
                        querySelections("noop")
                        fn { _, _, queryValue, _, _ ->
                            resolverCalls.incrementAndGet()
                            "event ${queryValue.get("noop")}"
                        }
                    }
                }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).allowSubscriptions(true)
                .build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(operationText = "subscription { events }"),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(mapOf("events" to "event noop"), result.getData())
        assertEquals(1, resolverCalls.get())
    }

    @Test
    fun `engine2 nested execution resolves resolver-returned root field references through Resolution`() {
        val sdl =
            """
            extend type Query {
                probe: String @resolver
                referencedItem(id: Int!): Item @resolver
                catalog: Catalog
            }

            type Catalog @namespaceType {
                selectiveItem(id: Int!): Item @resolver
            }

            type Item {
                value: String
                unselected: String
            }
            """.trimIndent()
        val targetCalls = AtomicInteger()
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "referencedItem") {
                    resolver {
                        fn { arguments, _, _, _, context ->
                            context.createRootFieldReference(
                                rootFieldPath = listOf("catalog", "selectiveItem"),
                                type = schema.schema.getObjectType("Item"),
                                args = mapOf("id" to arguments.getValue("id")),
                            )
                        }
                    }
                }
                field("Catalog" to "selectiveItem") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            resolverId = resolverId,
                            isSelective = true,
                        ) { arguments, _, _, selections, _ ->
                            targetCalls.incrementAndGet()
                            assertEquals(listOf("value"), requireNotNull(selections).selections().map { it.fieldName })
                            ResolvedEngineObjectData(schema.schema.getObjectType("Item"), mapOf("value" to "selective-${arguments.getValue("id")}"))
                        }
                    }
                }
                field("Query" to "probe") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val handle = requireNotNull(context.executionHandle)
                            val querySelections =
                                context.engineSelectionSetFactory.engineSelectionSet(
                                    "Query",
                                    "referencedItem(id: 4) { value }",
                                    emptyMap(),
                                )
                            val queryResult =
                                context.engine.resolveSelectionSet(
                                    handle,
                                    querySelections,
                                    ResolveSelectionSetOptions.DEFAULT,
                                )
                            val item = queryResult.get("referencedItem") as EngineObjectData.Sync
                            item.get("value")
                        }
                    }
                }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(
                        operationText = "{ probe referencedItem(id: 7) { value } }",
                    ),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(
            mapOf(
                "probe" to "selective-4",
                "referencedItem" to mapOf("value" to "selective-7"),
            ),
            result.getData(),
        )
        assertEquals(2, targetCalls.get())
    }

    @Test
    fun `engine2 exposes resolver-owned selections through its Engine API context`() {
        val sdl =
            """
            extend type Query {
                listing: Listing @resolver
            }

            type Listing {
                title: String
                price: Int @resolver
            }
            """.trimIndent()
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "listing") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            resolverId = resolverId,
                            isSelective = true,
                        ) { _, _, _, selections, context ->
                            val owned =
                                context.projectOwnedSelections(
                                    requireNotNull(selections),
                                    ResolverType.FIELD,
                                )
                            assertEquals(listOf("title"), owned.selections().map { it.fieldName })
                            ResolvedEngineObjectData(schema.schema.getObjectType("Listing"), mapOf("title" to "owned"))
                        }
                    }
                }
                fieldWithValue("Listing" to "price", 9)
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(
                        operationText = "{ listing { title price } }",
                    ),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(
            mapOf("listing" to mapOf("title" to "owned", "price" to 9)),
            result.getData(),
        )
    }

    @Test
    fun `engine2 executes production providers and checker dispatchers`() {
        val sdl =
            """
            extend type Query {
                item: Item @resolver
            }

            type Item {
                allowed(value: Int!): String @resolver
                secret(multiplier: Int!): String @resolver
            }
            """.trimIndent()
        val fieldResolverProviderCalls = AtomicInteger()
        val fieldCheckerProviderCalls = AtomicInteger()
        val fieldCheckerCalls = AtomicInteger()
        val typeCheckerProviderCalls = AtomicInteger()
        val typeCheckerCalls = AtomicInteger()
        val requestContext = Any()
        val suppliedModule =
            EngineTestModule(sdl) {
                field("Query" to "item") {
                    resolver {
                        fn { _, _, _, _, context ->
                            ResolvedEngineObjectData(context.fullSchema.schema.getObjectType("Item"), emptyMap())
                        }
                    }
                }
                field("Item" to "allowed") {
                    resolver {
                        fn { arguments, _, _, _, _ -> "allowed-${arguments.getValue("value")}" }
                    }
                }
                field("Item" to "secret") {
                    resolver {
                        objectSelections("resolverAllowed: allowed(value: \$provided)") {
                            variables("provided") { invocation, context ->
                                assertSame(requestContext, context.requestContext)
                                fieldResolverProviderCalls.incrementAndGet()
                                val multiplier = invocation.arguments.getValue("multiplier") as Int
                                mapOf("provided" to multiplier + 1)
                            }
                        }
                        fn { _, objectValue, _, _, _ -> objectValue.get("resolverAllowed") }
                    }
                    checker {
                        objectSelections("object", "checkerAllowed: allowed(value: \$provided)") {
                            variables("provided") { invocation, context ->
                                assertSame(requestContext, context.requestContext)
                                fieldCheckerProviderCalls.incrementAndGet()
                                mapOf("provided" to invocation.arguments.getValue("multiplier"))
                            }
                        }
                        fn { _, inputs ->
                            assertEquals("allowed-5", inputs.getValue("object").get("checkerAllowed"))
                            fieldCheckerCalls.incrementAndGet()
                        }
                    }
                }
                type("Item") {
                    checker {
                        objectSelections("object", "typeAllowed: allowed(value: \$provided)") {
                            variables("provided") { _, context ->
                                assertSame(requestContext, context.requestContext)
                                typeCheckerProviderCalls.incrementAndGet()
                                mapOf("provided" to 9)
                            }
                        }
                        fn { _, inputs ->
                            assertEquals("allowed-9", inputs.getValue("object").get("typeAllowed"))
                            typeCheckerCalls.incrementAndGet()
                        }
                    }
                }
            }
        val viaduct =
            StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(
                    MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
                ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
                .withCheckerExecutorFactory(
                    MockCheckerExecutorFactory(
                        suppliedModule.checkerExecutors,
                        suppliedModule.typeCheckerExecutors,
                    ),
                ).withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(
                    object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                    },
                ).build()

        val result =
            runBlocking {
                viaduct.execute(
                    ExecutionInput.create(
                        operationText = "{ item { secret(multiplier: 5) } }",
                        requestContext = requestContext,
                    ),
                    SchemaId.Base,
                )
            }

        assertEquals(emptyList<GraphQLError>(), result.errors)
        assertEquals(mapOf("item" to mapOf("secret" to "allowed-6")), result.getData())
        assertEquals(1, fieldResolverProviderCalls.get())
        assertEquals(1, fieldCheckerProviderCalls.get())
        assertEquals(1, fieldCheckerCalls.get())
        assertEquals(1, typeCheckerProviderCalls.get())
        assertEquals(1, typeCheckerCalls.get())
    }

    private class RecordingFlagManager(
        private val flag: FlagManager.Flag,
        private val enabled: Boolean,
        private val fallback: FlagManager,
    ) : FlagManager by fallback {
        private val lastRead = AtomicReference<Boolean>()

        override fun isEnabled(flag: FlagManager.Flag): Boolean =
            if (flag == this.flag) {
                lastRead.set(enabled)
                enabled
            } else {
                fallback.isEnabled(flag)
            }

        fun lastReadValue(flag: FlagManager.Flag): Boolean? = if (flag == this.flag) lastRead.get() else null
    }

    private fun valueQueryModule(resolveValue: suspend (Int) -> Result<Int>): EngineTestModule =
        EngineTestModule("extend type Query { value(key: Int!): Int @resolver }") {
            field("Query" to "value") {
                resolver {
                    fn { selectors, _ ->
                        selectors.reversed().associateWith { selector -> resolveValue(selector.arguments.getValue("key") as Int) }
                    }
                }
            }
        }

    private fun valueAndBrokenQueryModule(
        resolveValue: suspend (Int) -> Int,
        resolveBroken: suspend () -> Int,
    ): EngineTestModule =
        EngineTestModule("extend type Query { value(key: Int!): Int @resolver broken(key: Int!): Int @resolver }") {
            field("Query" to "value") {
                resolver {
                    fn { selectors, _ ->
                        selectors.associateWith { selector -> Result.success(resolveValue(selector.arguments.getValue("key") as Int)) }
                    }
                }
            }
            field("Query" to "broken") {
                resolver {
                    fn { selectors, _ -> selectors.associateWith { Result.success(resolveBroken()) } }
                }
            }
        }
}
