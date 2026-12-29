package viaduct.engine.runtime2.resolution

import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime2.model.OperationSelections
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.registry.ExecutionScope
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.schema.mutationSelections
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema

class ExecutionScopeTest : ResolutionDispatcherResource {
    private val invocations = ConcurrentHashMap<String, ResolutionExecutionContext>()

    private fun scopeOf(field: String): ExecutionScope = requireNotNull(invocations.getValue(field).executionScope)

    @Test
    fun `field resolvers share the query's execution scope across objects and references`() {
        val fieldTasks = resolveAndRecordFieldTasks(
            schema = """
                type Query { item: Item, sibling: Int, reference: Int, target: Int }
                type Item { rating: Int }
            """.trimIndent(),
            query = "{ item { rating } sibling reference }",
            resolverResults = {
                mapOf(
                    "Query.item" to engineObjectDataOf(requireType("Item") as ViaductSchema.Object),
                    "Item.rating" to 4,
                    "Query.sibling" to 12,
                    "Query.reference" to RootFieldReferenceData.of(listOf(requireObjectField("Query", "target")), emptyMap()),
                    "Query.target" to 23,
                )
            },
        )

        val queryScope = fieldTasks.getValue("Query.item").executionScope
        assertFalse(queryScope.inOrderedMutation)

        for (field in listOf("Query.item", "Item.rating", "Query.sibling", "Query.reference", "Query.target")) {
            val task = fieldTasks.getValue(field)
            assertSame(queryScope, task.executionScope, "$field should report the query's scope")
            assertNotSame<Any>(task.publication, task.executionScope, "$field should not report its own publication")
        }
    }

    @Test
    fun `nested query and mutation scopes are distinct and only the mutation is ordered`() {
        val world = nestedExecutionWorld()

        world.resolve(world.schemas.fragmentFrom("fragment Result on Query { outer mutate }").subselections)

        val primary = scopeOf("outer")
        assertSame(primary, scopeOf("mutate"))
        assertFalse(primary.inOrderedMutation)
        assertNotSame(primary, scopeOf("inner"))
        assertFalse(scopeOf("inner").inOrderedMutation)
        assertNotSame(primary, scopeOf("write"))
        assertTrue(scopeOf("write").inOrderedMutation)
        assertNotSame(scopeOf("write"), scopeOf("afterWrite"))
        assertTrue(scopeOf("afterWrite").inOrderedMutation, "A query nested in an ordered mutation is still under it")
    }

    @Test
    fun `a nested query scope waits for a denied field's resolver and finishes before its caller`(): Unit =
        runTest {
            val nestedQueryReturned = CompletableDeferred<Unit>()
            val nestedQueryScope = CompletableDeferred<ExecutionScope>()
            val allowDeniedResolverToFinish = CompletableDeferred<Unit>()
            val allowOuterResolverToFinish = CompletableDeferred<Unit>()

            val query = resolutionQueryWithDeniedField(
                resolveOuter = { resolveNestedQuery ->
                    resolveNestedQuery("{ restricted }")
                    nestedQueryReturned.complete(Unit)
                    allowOuterResolverToFinish.await()
                    13
                },
                resolveRestricted = { context ->
                    nestedQueryScope.complete(assertNotNull(context.executionScope))
                    allowDeniedResolverToFinish.await()
                    29
                },
            )

            val request = async {
                SharedOperationContext.create(query.assumptions)
                    .startResolution(query.schemas.operationSelectionsFrom("{ outer }"), this)
                    .await()
            }

            try {
                val scopeFinished = CompletableDeferred<Unit>()
                nestedQueryScope.await().invokeOnCompletion { scopeFinished.complete(Unit) }

                nestedQueryReturned.await()
                assertFalse(scopeFinished.isCompleted, "The denied field's resolver is still running")

                allowDeniedResolverToFinish.complete(Unit)
                testScheduler.runCurrent()

                assertTrue(scopeFinished.isCompleted, "The nested scope should finish while the outer resolver is still blocked")
            } finally {
                allowDeniedResolverToFinish.complete(Unit)
                allowOuterResolverToFinish.complete(Unit)
            }

            request.await()
        }

    @Test
    fun `a mutation operation and the queries nested in it are ordered`() {
        val world = nestedExecutionWorld()

        world.resolve(world.schemas.operationSelectionsFrom("mutation { write }"))

        assertTrue(scopeOf("write").inOrderedMutation)
        assertNotSame(scopeOf("write"), scopeOf("afterWrite"))
        assertTrue(scopeOf("afterWrite").inOrderedMutation)
    }

    @Test
    fun `a field checker task reports the scope of a sibling field task`() {
        val world = checkedItemWorld()

        world.resolve(world.schemas.fragmentFrom("fragment Result on Query { checked { value } sibling }").subselections)

        assertIs<FieldCheckerTask>(invocations.getValue("fieldChecker"))
        assertSame(scopeOf("sibling"), scopeOf("fieldChecker"))
    }

    @Test
    fun `a type checker task reports the scope of a sibling field task`() {
        val world = checkedItemWorld()

        world.resolve(world.schemas.fragmentFrom("fragment Result on Query { checked { value } sibling }").subselections)

        assertIs<TypeCheckerTask>(invocations.getValue("typeChecker"))
        assertSame(scopeOf("sibling"), scopeOf("typeChecker"))
    }

    private fun resolutionQueryWithDeniedField(
        resolveOuter: suspend (suspend (String) -> Unit) -> Int,
        resolveRestricted: suspend (ResolutionExecutionContext) -> Int,
    ): TestWorld {
        val denial = object : CheckerResult.Error {
            override val error = IllegalStateException("denied")

            override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = true

            override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this
        }
        return TestWorld.fromSDL(
            "type Query { outer: Int restricted: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val query = schema.emptyFragmentOf("Query")
                mapOf(
                    schema.requireObjectField("Query", "outer") to fieldResolverOf(query) { _, _, context ->
                        resolveOuter { document ->
                            val selections = schemas.fragmentFrom("fragment Nested on Query $document").materializeSelections
                            context.resolveSelectionSet(selections)
                        }
                    },
                    schema.requireObjectField("Query", "restricted") to fieldResolverOf(query) { _, _, context -> resolveRestricted(context) },
                )
            },
            fieldCheckers = { schemas ->
                val schema = schemas.loweredSchema
                val field = schema.requireObjectField("Query", "restricted")
                mapOf(field to FieldCheckerResolver.of(field, schema.requireQueryTypeDef()) { _, _, _ -> denial })
            },
        )
    }

    private fun resolveAndRecordFieldTasks(
        schema: String,
        query: String,
        resolverResults: ViaductSchema.() -> Map<String, Any>,
    ): Map<String, FieldResolverTask> {
        val fieldTasks = ConcurrentHashMap<String, FieldResolverTask>()
        val world = TestWorld.fromSDL(
            schema,
            fieldResolvers = { schemas ->
                val lowered = schemas.loweredSchema
                lowered.resolverResults().entries.associate { (coordinate, result) ->
                    val (type, field) = coordinate.split(".")
                    lowered.requireObjectField(type, field) to fieldResolverOf(lowered.emptyFragmentOf(type)) { _, _, context ->
                        fieldTasks[coordinate] = assertIs<FieldResolverTask>(context)
                        result
                    }
                }
            },
        )
        world.resolve(world.schemas.operationSelectionsFrom(query))
        return fieldTasks
    }

    private fun checkedItemWorld(): TestWorld =
        TestWorld.fromSDL(
            "type Query { checked: Item sibling: Int } type Item { value: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val query = schema.emptyFragmentOf("Query")
                val item = schema.requireType("Item") as ViaductSchema.Object
                mapOf(
                    schema.requireObjectField("Query", "checked") to fieldResolverOf(query) { _, _, _ -> engineObjectDataOf(item) },
                    schema.requireObjectField("Item", "value") to fieldResolverOf(schema.emptyFragmentOf("Item")) { _, _, _ -> 1 },
                    schema.requireObjectField("Query", "sibling") to fieldResolverOf(query) { _, _, context ->
                        invocations["sibling"] = context
                        2
                    },
                )
            },
            fieldCheckers = { schemas ->
                val schema = schemas.loweredSchema
                val checked = schema.requireObjectField("Query", "checked")
                mapOf(
                    checked to FieldCheckerResolver.of(checked, schema.requireQueryTypeDef()) { _, _, context ->
                        invocations["fieldChecker"] = context
                        CheckerResult.Success
                    },
                )
            },
            typeCheckers = { schemas ->
                val schema = schemas.loweredSchema
                val item = schema.requireType("Item") as ViaductSchema.Object
                mapOf(
                    item to TypeCheckerResolver.of(item, schema.requireQueryTypeDef()) { _, context ->
                        invocations["typeChecker"] = context
                        CheckerResult.Success
                    },
                )
            },
        )

    private fun nestedExecutionWorld(): TestWorld =
        TestWorld.fromSDL(
            "type Query { outer: Int inner: Int mutate: Int afterWrite: Int } type Mutation { write: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val query = schema.emptyFragmentOf("Query")

                fun queryField(
                    name: String,
                    nested: String? = null,
                ) = schema.requireObjectField("Query", name) to fieldResolverOf(query) { _, _, context ->
                    invocations[name] = context
                    nested?.let { context.resolveSelectionSet(schemas.fragmentFrom("fragment Nested on Query { $it }").materializeSelections) }
                    1
                }
                mapOf(
                    queryField("outer", nested = "inner"),
                    queryField("inner"),
                    queryField("afterWrite"),
                    schema.requireObjectField("Query", "mutate") to fieldResolverOf(query) { _, _, context ->
                        invocations["mutate"] = context
                        val selections = schemas.fragmentFrom("fragment Nested on Mutation { write }").materializeSelections
                        context.resolveMutationSelectionSet(
                            selections,
                            selections.mutationSelections(schema, requireNotNull(schema.mutationTypeDef), SelectionForestFactory()),
                        )
                        1
                    },
                    schema.requireObjectField("Mutation", "write") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _, context ->
                        invocations["write"] = context
                        context.resolveSelectionSet(schemas.fragmentFrom("fragment Nested on Query { afterWrite }").materializeSelections)
                        1
                    },
                )
            },
        )

    private fun TestWorld.resolve(selections: OperationSelections) {
        SharedOperationContext.create(assumptions).resolveWithTestDispatcher(selections)
    }
}
