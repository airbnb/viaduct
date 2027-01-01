@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockCheckerExecutorFactory
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.mocks.MockTenantModuleDSL
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.CoroutineInterop
import viaduct.engine.runtime.execution.AccessCheckExecutionContract
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime.execution.mutation
import viaduct.engine.runtime.execution.query
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.engine.runtime2.model.encodeNodeReferenceId
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.graphql.schema.ViaductSchema
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.DecodedGlobalID
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.GlobalIDCodec
import viaduct.service.api.spi.globalid.GlobalIDCodecDefault
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

@ExperimentalCoroutinesApi
class Engine2AccessCheckExecutionContractTest : AccessCheckExecutionContract, Engine2QueryExecutionContract {
    override val checkedInputFailureMessage: String get() = "Access denied"

    @Test
    fun `the second mutation checker sees the first mutation's write`(): Unit =
        runTest(timeout = 10.seconds) {
            var productVersion = 7
            val versionsSeenByCheckers = mutableListOf<Int>()

            val viaduct = runtime2WithVersionedProduct(
                dispatcher = StandardTestDispatcher(testScheduler),
                productId = "p1",
                resolveProductVersion = { productVersion },
                checkIncrement = { checkerContext ->
                    versionsSeenByCheckers += checkerContext.queryProductVersion()
                },
                incrementVersion = { ++productVersion },
            )

            val result = viaduct.execute(
                ExecutionInput.create("mutation { first: incrementVersion second: incrementVersion }"),
                SchemaId.Base,
            )

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("first" to 8, "second" to 9), result.getData())
            assertEquals(listOf(7, 8), versionsSeenByCheckers)
        }

    @Test
    fun `mutation namespace checks finish before effects and denied namespaces preserve siblings`() =
        runTest(timeout = 10.seconds) {
            for (typeCheck in listOf(false, true)) {
                val pending = PendingAccessCheck()
                val effects = mutableListOf<String>()
                val module = EngineTestModule(
                    """
                    extend type Query { idle: Int @resolver }
                    extend type Mutation { group: Group, later: Int @resolver }
                    type Group @namespaceType { update: Int @resolver }
                    """.trimIndent(),
                ) {
                    field("Query" to "idle") {
                        resolver { fn { _, _, _, _, _ -> 0 } }
                    }
                    field("Group" to "update") {
                        resolver {
                            fn { _, _, _, _, _ ->
                                effects += "update"
                                1
                            }
                        }
                    }
                    field("Mutation" to "later") {
                        resolver {
                            fn { _, _, _, _, _ ->
                                effects += "later"
                                2
                            }
                        }
                    }
                    if (typeCheck) {
                        type("Group") {
                            checker { fn { _, _ -> if (!pending.awaitDecision()) throw SecurityException("namespace denied") } }
                        }
                    } else {
                        field("Mutation" to "group") {
                            checker { fn { _, _ -> if (!pending.awaitDecision()) throw SecurityException("namespace denied") } }
                        }
                    }
                }
                val execution = backgroundScope.async {
                    executeEngine2Query(module, StandardTestDispatcher(testScheduler), "mutation { group { update } later }")
                }
                pending.started.await()
                runCurrent()
                assertTrue(effects.isEmpty())
                assertFalse(execution.isCompleted)
                pending.decision.complete(false)
                val result = execution.await()
                assertEquals(mapOf("group" to null, "later" to 2), result.getData())
                assertEquals(listOf(listOf("group")), result.errors.map { it.path })
                assertEquals(listOf("later"), effects)
            }
        }

    @Test
    fun `mutation checker failures preserve namespace error paths and later effects`() {
        val events = mutableListOf<String>()
        var typeCalls = 0
        val module = EngineTestModule(
            """
            extend type Mutation { group: Group, update(value: Int): Int @resolver }
            type Group @namespaceType { update(value: Int): Int @resolver }
            """.trimIndent(),
        ) {
            field("Mutation" to "group") {
                checker { fn { _, _ -> events += "group" } }
            }
            type("Group") {
                checker {
                    fn { _, _ ->
                        events += "type:${++typeCalls}"
                        if (typeCalls == 2) throw SecurityException("namespace denied")
                    }
                }
            }
            for (owner in listOf("Mutation", "Group")) {
                field(owner to "update") {
                    checker {
                        fn { arguments, _ ->
                            val value = arguments.getValue("value") as Int
                            events += "check:$value"
                            if (value < 0) throw SecurityException("field denied")
                        }
                    }
                    resolver {
                        fn { arguments, _, _, _, _ ->
                            val value = arguments.getValue("value") as Int
                            events += "effect:$value"
                            value
                        }
                    }
                }
            }
        }
        module.runRuntime2FeatureTest {
            val result = runQuery("mutation { first: group { blocked: update(value: -1) ok: update(value: 1) } denied: group { update(value: 99) } update(value: 2) }")
            assertEquals(mapOf("first" to mapOf("blocked" to null, "ok" to 1), "denied" to null, "update" to 2), result.getData())
            assertEquals(setOf(listOf("first", "blocked"), listOf("denied")), result.errors.map { it.path }.toSet())
        }
        assertEquals(listOf("group", "type:1", "check:-1", "check:1", "effect:1", "group", "type:2", "check:2", "effect:2"), events)
    }

    @Test
    fun `nested mutation calls check each fresh alias before its effect`() {
        val checks = mutableListOf<Int>()
        val effects = mutableListOf<Int>()
        EngineTestModule(
            """
            extend type Query { trigger: Int @resolver }
            extend type Mutation { update(value: Int): Int @resolver }
            """.trimIndent(),
        ) {
            field("Mutation" to "update") {
                checker {
                    fn { arguments, _ ->
                        val value = arguments.getValue("value") as Int
                        checks += value
                        if (value == 0) throw SecurityException("denied")
                    }
                }
                resolver {
                    fn { arguments, _, _, _, _ ->
                        (arguments.getValue("value") as Int).also { effects += it }
                    }
                }
            }
            field("Query" to "trigger") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet("Mutation", "denied: update(value: 0) allowed: update(value: 7)", emptyMap())
                        var sum = 0
                        repeat(2) { sum += ctx.mutation(selections).fetchAs<Int>("allowed") }
                        sum
                    }
                }
            }
        }.runRuntime2FeatureTest {
            val result = runQuery("{ trigger }")
            assertEquals(mapOf("trigger" to 14), result.getData())
            assertTrue(result.errors.isEmpty())
        }
        assertEquals(listOf(0, 7, 0, 7), checks)
        assertEquals(listOf(7, 7), effects)
    }

    @Test
    fun `secret reads wait for field checks and respect denial`() =
        runTest(timeout = 10.seconds) {
            val allowedCheck = PendingAccessCheck()
            val deniedCheck = PendingAccessCheck()
            val independentFieldResolved = CompletableDeferred<Unit>()
            val returnedItemKeys = mutableListOf<Int>()
            val secretsReadByResolvers = mutableListOf<String>()

            // Each Item already contains its secret. The field checker protects Item.secret.
            val module = itemsReturningSecretsWithFieldChecks(
                secretsByKey = mapOf(1 to "secret-1", 2 to "secret-2"),
                checkSecret = { key ->
                    val check = if (key == 1) allowedCheck else deniedCheck
                    if (!check.awaitDecision()) throw SecurityException("secret denied")
                },
                // Nullable Item.secretCopy requires secret as input even when the client selects only secretCopy.
                secretCopyRequiredSelections = "secret",
                resolveSecretCopy = { requiredItemFields ->
                    (requiredItemFields.get("secret") as String).also { secretsReadByResolvers += it }
                },
                resolveIndependent = {
                    independentFieldResolved.complete(Unit)
                    "ok"
                },
                onItemReturned = { returnedItemKeys += it },
            )
            val execution = backgroundScope.async {
                executeEngine2Query(
                    module = module,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    // allowed and denied name the two item results in the response.
                    query = """
                        {
                          allowed: item(key: 1) { secretCopy }
                          denied: item(key: 2) { secretCopy }
                          independent
                        }
                    """.trimIndent(),
                )
            }

            allowedCheck.started.await()
            deniedCheck.started.await()
            independentFieldResolved.await()
            runCurrent()
            assertEquals(listOf(1, 2), returnedItemKeys.sorted())
            assertTrue(secretsReadByResolvers.isEmpty())
            assertFalse(execution.isCompleted)

            allowedCheck.decision.complete(true)
            runCurrent()
            assertEquals(listOf("secret-1"), secretsReadByResolvers)
            assertFalse(execution.isCompleted)

            deniedCheck.decision.complete(false)
            val result = execution.await()
            assertEquals(
                mapOf(
                    "allowed" to mapOf("secretCopy" to "secret-1"),
                    "denied" to mapOf("secretCopy" to null),
                    "independent" to "ok",
                ),
                result.getData(),
            )
            // Denial nulls the nullable copy field and reports its client path, not the internal secret input.
            val error = result.errors.single()
            assertEquals(listOf("denied", "secretCopy"), error.path)
            assertTrue(error.message.contains("secret denied"))
            assertEquals(listOf("secret-1"), secretsReadByResolvers)
        }

    @Test
    fun `secret reads wait for type checks and respect denial`() =
        runTest(timeout = 10.seconds) {
            val allowedCheck = PendingAccessCheck()
            val deniedCheck = PendingAccessCheck()
            val independentFieldResolved = CompletableDeferred<Unit>()
            val returnedItemKeys = mutableListOf<Int>()
            val secretsReadByResolvers = mutableListOf<String>()

            // Each Item already contains its secret. The type checker protects the whole Item.
            val module = itemsReturningSecretsWithTypeChecks(
                secretsByKey = mapOf(1 to "secret-1", 2 to "secret-2"),
                checkItem = { key ->
                    val check = if (key == 1) allowedCheck else deniedCheck
                    if (!check.awaitDecision()) throw SecurityException("item denied")
                },
                // Nullable Query copy fields require Item.secret as input beyond the fields requested by the client.
                allowedSecretCopyRequiredSelections = "item(key: 1) { secret }",
                deniedSecretCopyRequiredSelections = "item(key: 2) { secret }",
                resolveSecretCopy = { requiredQueryFields ->
                    val item = requiredQueryFields.get("item") as EngineObjectData.Sync
                    (item.get("secret") as String).also { secretsReadByResolvers += it }
                },
                resolveIndependent = {
                    independentFieldResolved.complete(Unit)
                    "ok"
                },
                onItemReturned = { returnedItemKeys += it },
            )
            val execution = backgroundScope.async {
                executeEngine2Query(
                    module = module,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    query = "{ allowedSecretCopy deniedSecretCopy independent }",
                )
            }

            allowedCheck.started.await()
            deniedCheck.started.await()
            independentFieldResolved.await()
            runCurrent()
            assertEquals(listOf(1, 2), returnedItemKeys.sorted())
            assertTrue(secretsReadByResolvers.isEmpty())
            assertFalse(execution.isCompleted)

            allowedCheck.decision.complete(true)
            runCurrent()
            assertEquals(listOf("secret-1"), secretsReadByResolvers)
            assertFalse(execution.isCompleted)

            deniedCheck.decision.complete(false)
            val result = execution.await()
            assertEquals(
                mapOf("allowedSecretCopy" to "secret-1", "deniedSecretCopy" to null, "independent" to "ok"),
                result.getData(),
            )
            // Denial nulls the nullable Query copy field; its error uses the client path, not item.secret.
            val error = result.errors.single()
            assertEquals(listOf("deniedSecretCopy"), error.path)
            assertTrue(error.message.contains("item denied"))
            assertEquals(listOf("secret-1"), secretsReadByResolvers)
        }

    @Engine2Disabled(Engine2DisabledKind.TODO, "ErrorData: Preserve resolver-error precedence when the field checker also fails")
    override fun `async field throws, checker throws`() {
        super<AccessCheckExecutionContract>.`async field throws, checker throws`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "AsyncEOD: Asynchronous object ingress fails before leaf completion")
    override fun `sync field throws, checker throws`() {
        super<AccessCheckExecutionContract>.`sync field throws, checker throws`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "ErrorData: Preserve resolver-error precedence for checked required selections")
    override fun `objectValueFragment field - field throws, checker throws`() {
        super<AccessCheckExecutionContract>.`objectValueFragment field - field throws, checker throws`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "CheckerVarsRSS: Checker variables resolvers with their own required selections are unsupported")
    override fun `checker with rss - access checks skipped`() {
        super<AccessCheckExecutionContract>.`checker with rss - access checks skipped`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "CheckerErrorData: Checker errors do not reach the configured error builder")
    override fun `field access check errors are handled`() {
        super<AccessCheckExecutionContract>.`field access check errors are handled`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "CheckerVarsRSS: Checker variables resolvers with their own required selections are unsupported")
    override fun `type checker RSS variable resolver can fetch from current object`() {
        super<AccessCheckExecutionContract>.`type checker RSS variable resolver can fetch from current object`()
    }

    @Test
    fun `a node lookup with an encoded id from a variable supplies the returned type's checker`() {
        lateinit var encodedId: String
        val module = EngineTestModule("extend type Query { name: String } type Item implements Node { id: ID! secret: Int }") {
            field("Query" to "name") {
                resolver {
                    querySelections("node(id: \$id) { id }") {
                        variables("id") { _, _ -> mapOf("id" to encodedId) }
                    }
                    fn { _, _, query, _, _ -> query.fetchAs<EngineObjectData.Sync>("node").fetchAs<String>("id") }
                }
            }
            itemWithCheckedSecret()
        }
        val itemType = ViaductAndGJSchema.fromGraphQLSchema(module.fullSchema.schema).loweredSchema.requireType("Item") as ViaductSchema.Object
        encodedId = encodeNodeReferenceId(itemType, "7")

        module.runRuntime2FeatureTest {
            val result = runQuery("{ name }")

            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("name" to "7"), result.getData())
        }
    }

    @Test
    fun `the built-in nodes lookup decodes each id twice however many ids it has`() {
        val decodes = AtomicInteger()
        val codec = object : GlobalIDCodec by GlobalIDCodecDefault {
            override fun deserialize(globalID: String): DecodedGlobalID {
                decodes.incrementAndGet()
                return GlobalIDCodecDefault.deserialize(globalID)
            }
        }
        val module = EngineTestModule("extend type Query { unused: Int } type Item implements Node { id: ID! secret: Int }") { itemWithCheckedSecret() }

        module.runRuntime2FeatureTest(engineConfig = EngineConfiguration.featureTestDefault.copy(globalIDCodec = codec)) {
            for (count in listOf(1, 10, 100)) {
                val ids = (1..count).map { GlobalIDCodecDefault.serialize("Item", "$it") }
                decodes.set(0)

                val result = runQuery("query(\$ids: [ID!]!) { nodes(ids: \$ids) { __typename } }", mapOf("ids" to ids))

                assertTrue(result.errors.isEmpty(), result.errors.toString())
                assertEquals(mapOf("nodes" to ids.map { mapOf("__typename" to "Item") }), result.getData())
                // The resolver decodes each id once, and working out its checker inputs decodes each id once.
                assertEquals(2 * count, decodes.get())
            }
        }
    }

    @Test
    fun `a codec failure fails only the node lookup whose id caused it`() {
        val failures = listOf(IllegalArgumentException("malformed"), IllegalStateException("codec bug"), NotImplementedError("codec bug"))
        for (failure in failures) {
            val codec = object : GlobalIDCodec by GlobalIDCodecDefault {
                override fun deserialize(globalID: String): DecodedGlobalID = if (globalID == "bad") throw failure else GlobalIDCodecDefault.deserialize(globalID)
            }
            val module = EngineTestModule("extend type Query { unused: Int } type Item implements Node { id: ID! secret: Int }") { itemWithCheckedSecret() }

            module.runRuntime2FeatureTest(engineConfig = EngineConfiguration.featureTestDefault.copy(globalIDCodec = codec)) {
                val good = GlobalIDCodecDefault.serialize("Item", "1")
                val single = runQuery("{ good: node(id: \"$good\") { __typename } bad: node(id: \"bad\") { __typename } }")

                assertEquals(mapOf("good" to mapOf("__typename" to "Item"), "bad" to null), single.getData())
                assertEquals(listOf(listOf("bad")), single.errors.map { it.path })
            }
        }
    }

    private fun MockTenantModuleDSL<*>.itemWithCheckedSecret() {
        type("Item") {
            nodeUnbatchedExecutor(selective = true) { _, selections, _ ->
                createEngineObjectData(objectType, if (selections!!.containsField("Item", "secret")) mapOf("secret" to 1) else emptyMap())
            }
            checker {
                objectSelections("key", "fragment _ on Item { secret }")
                fn { _, objectDataMap -> assertEquals(1, objectDataMap["key"]!!.fetch("secret")) }
            }
        }
    }

    private fun itemsReturningSecretsWithFieldChecks(
        secretsByKey: Map<Int, String>,
        checkSecret: suspend (Int) -> Unit,
        secretCopyRequiredSelections: String,
        resolveSecretCopy: suspend (EngineObjectData.Sync) -> String,
        resolveIndependent: suspend () -> String,
        onItemReturned: (Int) -> Unit,
    ): EngineTestModule =
        EngineTestModule(
            """
            extend type Query {
                item(key: Int!): Item @resolver
                independent: String @resolver
            }
            type Item {
                key: Int!
                secret: String
                secretCopy: String @resolver
            }
            """.trimIndent(),
        ) {
            field("Query" to "item") {
                resolver {
                    fn { selectors, _ ->
                        selectors.associateWith { selector ->
                            val key = selector.arguments.getValue("key") as Int
                            onItemReturned(key)
                            Result.success(createEngineObjectData("Item", mapOf("key" to key, "secret" to secretsByKey.getValue(key))))
                        }
                    }
                }
            }
            field("Item" to "secret") {
                checker {
                    objectSelections("object", "key")
                    fn { _, inputs ->
                        val key = inputs.getValue("object").get("key")
                        checkSecret(key as Int)
                    }
                }
            }
            field("Item" to "secretCopy") {
                resolver {
                    objectSelections(secretCopyRequiredSelections)
                    fn { _, requiredItemFields, _, _, _ -> resolveSecretCopy(requiredItemFields) }
                }
            }
            field("Query" to "independent") {
                resolver {
                    fn { _, _, _, _, _ -> resolveIndependent() }
                }
            }
        }

    private fun itemsReturningSecretsWithTypeChecks(
        secretsByKey: Map<Int, String>,
        checkItem: suspend (Int) -> Unit,
        allowedSecretCopyRequiredSelections: String,
        deniedSecretCopyRequiredSelections: String,
        resolveSecretCopy: suspend (EngineObjectData.Sync) -> String,
        resolveIndependent: suspend () -> String,
        onItemReturned: (Int) -> Unit,
    ): EngineTestModule =
        EngineTestModule(
            """
            extend type Query {
                item(key: Int!): Item @resolver
                allowedSecretCopy: String @resolver
                deniedSecretCopy: String @resolver
                independent: String @resolver
            }
            type Item {
                key: Int!
                secret: String
            }
            """.trimIndent(),
        ) {
            field("Query" to "item") {
                resolver {
                    fn { selectors, _ ->
                        selectors.associateWith { selector ->
                            val key = selector.arguments.getValue("key") as Int
                            onItemReturned(key)
                            Result.success(createEngineObjectData("Item", mapOf("key" to key, "secret" to secretsByKey.getValue(key))))
                        }
                    }
                }
            }
            type("Item") {
                checker {
                    objectSelections("object", "key")
                    fn { _, inputs ->
                        val key = inputs.getValue("object").get("key")
                        checkItem(key as Int)
                    }
                }
            }
            field("Query" to "allowedSecretCopy") {
                resolver {
                    objectSelections(allowedSecretCopyRequiredSelections)
                    fn { _, requiredQueryFields, _, _, _ -> resolveSecretCopy(requiredQueryFields) }
                }
            }
            field("Query" to "deniedSecretCopy") {
                resolver {
                    objectSelections(deniedSecretCopyRequiredSelections)
                    fn { _, requiredQueryFields, _, _, _ -> resolveSecretCopy(requiredQueryFields) }
                }
            }
            field("Query" to "independent") {
                resolver {
                    fn { _, _, _, _, _ -> resolveIndependent() }
                }
            }
        }

    private fun runtime2WithVersionedProduct(
        dispatcher: CoroutineDispatcher,
        productId: String,
        resolveProductVersion: () -> Int,
        checkIncrement: suspend (EngineExecutionContext) -> Unit,
        incrementVersion: () -> Int,
    ): StandardViaduct =
        EngineTestModule(
            """
            extend type Query { product: Product @resolver }
            extend type Mutation { incrementVersion: Int @resolver }
            type Product implements Node { id: ID!, version: Int }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, context ->
                        context.createNodeReference(productId, schema.schema.getObjectType("Product"))
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    selectors.associateWith {
                        Result.success(createEngineObjectData(objectType, mapOf("version" to resolveProductVersion())))
                    }
                }
            }
            field("Mutation" to "incrementVersion") {
                checkerExecutor {
                    object : CheckerExecutor {
                        override suspend fun execute(
                            arguments: Map<String, Any?>,
                            objectDataMap: Map<String, EngineObjectData.Sync>,
                            context: EngineExecutionContext,
                            checkerType: CheckerExecutor.CheckerType,
                        ): CheckerResult {
                            checkIncrement(context)
                            return CheckerResult.Success
                        }
                    }
                }
                resolver { fn { _, _, _, _, _ -> incrementVersion() } }
            }
        }.engine2Viaduct(dispatcher)

    private suspend fun EngineExecutionContext.queryProductVersion(): Int {
        val query = engineSelectionSetFactory.engineSelectionSet("Query", "product { version }", emptyMap())
        return query(query).fetchAs<EngineObjectData.Sync>("product").fetchAs<Int>("version")
    }

    private suspend fun executeEngine2Query(
        module: EngineTestModule,
        dispatcher: CoroutineDispatcher,
        query: String,
    ) = module.engine2Viaduct(dispatcher).execute(ExecutionInput.create(query), SchemaId.Base)

    private class PendingAccessCheck {
        val started = CompletableDeferred<Unit>()
        val decision = CompletableDeferred<Boolean>()

        suspend fun awaitDecision(): Boolean {
            started.complete(Unit)
            return decision.await()
        }
    }

    private fun EngineTestModule.engine2Viaduct(dispatcher: CoroutineDispatcher): StandardViaduct =
        StandardViaduct.Builder()
            .withSchemaConfiguration(SchemaConfiguration.fromSchema(fullSchema))
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(toModuleConfigSource()))
            .withCheckerExecutorFactory(MockCheckerExecutorFactory(checkerExecutors, typeCheckerExecutors))
            .withLenientResolverValidation()
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .withCoroutineInterop(object : CoroutineInterop by DefaultCoroutineInterop {
                override fun <T> enterThreadLocalCoroutineContext(
                    callerContext: CoroutineContext,
                    block: suspend CoroutineScope.() -> T,
                ): CompletableFuture<T> =
                    DefaultCoroutineInterop.enterThreadLocalCoroutineContext(callerContext) {
                        withContext(dispatcher, block)
                    }
            })
            .build()
}
