@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineOutputData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.sameCompletedResultAs
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.testing.objectOf
import viaduct.engine.runtime2.model.testing.snipToDemand
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.ResolutionObserver
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema

class PassiveValueResolutionLogicTest : ResolutionDispatcherResource {
    @Test
    fun `undemanded unknown and argument-bearing fields are ignored at every object depth`() {
        val fixture = TestWorld.fromSDL("type Query { item: Item } type Item { selected: String child: Item extra(arg: Int): String }")
        val itemType = fixture.schemas.graphQLSchema.getObjectType("Item")
        val itemField = fixture.schema.requireObjectField("Query", "item")
        val demand = fixture.schemas.fragmentFrom("fragment Demand on Item { selected child { selected } }").subselections
        for (surplusField in listOf("unknown", "extra")) {
            for (nested in listOf(false, true)) {
                fun source(fields: Map<String, Any?>): EngineObjectData.Sync {
                    val output = ResolvedEngineObjectData(itemType, fields)
                    return object : EngineObjectData.Sync by output {
                        override fun get(selection: String): Any? {
                            check(selection != surplusField) { "Undemanded field must not be read" }
                            return output.get(selection)
                        }
                    }
                }
                val extra = mapOf(surplusField to "ignored")
                val child = source(mapOf("selected" to "nested") + if (nested) extra else emptyMap())
                val output = source(mapOf("selected" to "root", "child" to child) + if (nested) emptyMap() else extra)

                val result = assertIs<ObjectEngineResult>(
                    resolvePassiveValues(fixture.assumptions, output, itemField.outputType, listOf(itemField.key()), demand, demand)
                )

                assertEquals(setOf("selected", "child"), result.keys.map { it.field.name }.toSet())
                assertEquals("root", result.getCell(fixture.schema.requireObjectField("Item", "selected").key()).value.get())
                val resolvedChild = assertIs<ObjectEngineResult>(result.getCell(fixture.schema.requireObjectField("Item", "child").key()).value.get())
                assertEquals(setOf("selected"), resolvedChild.keys.map { it.field.name }.toSet())
                assertEquals("nested", resolvedChild.getCell(resolvedChild.keys.single()).value.get())
            }
        }
    }

    @Test
    fun `demanded argument-bearing passive output is rejected`() {
        val fixture = TestWorld.fromDSL(
            """
            extend type Query { item: Item }
            type Item { extra(arg: Int): String @resolver(script: "'active'") }
            """.trimIndent(),
        )
        val itemField = fixture.schema.requireObjectField("Query", "item")
        val output = ResolvedEngineObjectData(fixture.schemas.graphQLSchema.getObjectType("Item"), mapOf("extra" to "invalid"))
        val demand = fixture.schemas.fragmentFrom("fragment Demand on Item { extra(arg: 1) }").subselections

        val failure = assertFailsWith<IllegalArgumentException> {
            resolvePassiveValues(fixture.assumptions, output, itemField.outputType, listOf(itemField.key()), demand, demand)
        }

        assertTrue(failure.message.orEmpty().contains("argument-bearing field Item/extra"))
    }

    @Test
    fun `production skip agrees with projection for abstract lists errors and conditional references`() {
        val referenceCalls = AtomicInteger()
        val fixture = TestWorld.fromSDL(
            schemaSDL = """
                type Query { container: Container lookup: User }
                interface Named { name: String }
                type User implements Named { name: String userOnly: String ignored: String }
                type Team implements Named { name: String teamOnly: Int ignored: String }
                union Search = User | Team
                type Container {
                  named: [Named]
                  search: [Search]
                  matrix: [[Search]]
                  references: [Named]
                  ignoredReferences: [Named]
                  ignored: String
                }
            """.trimIndent(),
            fieldResolvers = { schemas ->
                mapOf(
                    schemas.loweredSchema.requireObjectField("Query", "lookup") to fieldResolverOf(schemas.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                        referenceCalls.incrementAndGet()
                        ResolvedEngineObjectData(schemas.graphQLSchema.getObjectType("User"), mapOf("name" to "reference", "ignored" to "surplus"))
                    },
                )
            },
        )
        val schema = fixture.schema
        val containerField = schema.requireObjectField("Query", "container")
        val user = ResolvedEngineObjectData(fixture.schemas.graphQLSchema.getObjectType("User"), mapOf("name" to "Ada", "userOnly" to "user", "ignored" to "surplus"))
        val team = ResolvedEngineObjectData(fixture.schemas.graphQLSchema.getObjectType("Team"), mapOf("name" to "Ductworks", "teamOnly" to 7, "ignored" to "surplus"))
        val error = EngineErrorData.of(IllegalStateException("list element"))
        val reference = RootFieldReferenceData.of(listOf(schema.requireObjectField("Query", "lookup")), emptyMap())
        val output = ResolvedEngineObjectData(
            fixture.schemas.graphQLSchema.getObjectType("Container"),
            mapOf(
                "named" to listOf(user, error, null, team),
                "search" to listOf(team, user, null, error),
                "matrix" to listOf(listOf(user, team), null, listOf(error)),
                "references" to listOf(reference, null, error),
                "ignoredReferences" to listOf(reference),
                "ignored" to "surplus",
            ),
        )
        for (includeReferences in listOf(false, true)) {
            referenceCalls.set(0)
            val demand = fixture.schemas.fragmentFrom(
                """
                fragment Demand on Container {
                  named { name ... on User { userOnly } ... on Team { teamOnly } }
                  search { ... on User { userOnly } ... on Team { teamOnly } }
                  matrix { ... on User { userOnly } ... on Team { teamOnly } }
                  references @include(if: $includeReferences) { name }
                  ignoredReferences @skip(if: true) { name }
                }
                """.trimIndent(),
            ).subselections

            fun resolve(value: EngineObjectData.Sync) =
                assertIs<ObjectEngineResult>(
                    resolvePassiveValues(fixture.assumptions, value, containerField.outputType, listOf(containerField.key()), demand, demand)
                )
            val complete = resolve(output)
            val projected = resolve(output.snipToDemand(demand, containerField.outputType.baseTypeDef))

            assertTrue(complete.sameCompletedResultAs(projected))
            assertEquals(if (includeReferences) 2 else 0, referenceCalls.get())
            val named = assertIs<ListEngineResult>(complete.getCell(schema.requireObjectField("Container", "named").key()).value.get())
            val resolvedUser = assertIs<ObjectEngineResult>(named[0].value.get())
            val resolvedTeam = assertIs<ObjectEngineResult>(named[3].value.get())
            assertEquals(setOf("name", "userOnly"), resolvedUser.keys.map { it.field.name }.toSet())
            assertEquals(setOf("name", "teamOnly"), resolvedTeam.keys.map { it.field.name }.toSet())
            assertSame(error, assertIs<ErrorEngineResult>(named[1].value.get()).errorData)
            assertEquals(null, named[2].value.get())
            assertTrue(schema.requireObjectField("Container", "ignoredReferences").key() !in complete.keys)
            assertTrue(schema.requireObjectField("Container", "ignored").key() !in complete.keys)
        }
    }

    @Test
    fun `resolved source values nulls and errors suppress resolvers while absent fields resolve`() {
        val calls = AtomicInteger()
        val fixture = TestWorld.fromDSL(
            """
            extend type Query { item: Item }
            type Item {
              name: String @resolver(script: "throw 'Source-supplied fields must suppress their standard resolvers'")
              nickname: String @resolver(script: "throw 'Source-supplied fields must suppress their standard resolvers'")
              age: Int @resolver(script: "throw 'Source-supplied fields must suppress their standard resolvers'")
              computed: String @resolver(of: "name", script: "calls.incrementAndGet(); 'computed:' + objectValue.name")
            }
            """.trimIndent(),
            scriptBindings = mapOf("calls" to calls),
        )
        val schema = fixture.schema
        val itemField = schema.requireObjectField("Query", "item")
        val error = EngineErrorData.of(IllegalStateException("field failure"))
        val source = ResolvedEngineObjectData(fixture.schemas.graphQLSchema.getObjectType("Item"), mapOf("name" to "Ada", "nickname" to null, "age" to error))
        val demand = fixture.schemas.fragmentFrom("fragment Demand on Item { name nickname age computed }").subselections

        val result = assertIs<ObjectEngineResult>(
            resolvePassiveValues(
                world = fixture.assumptions,
                value = source,
                expectedType = itemField.outputType,
                path = listOf(itemField.key()),
                invocationDemand = demand,
                constructionDemand = demand,
            )
        )

        assertEquals("Ada", result.getCell(schema.requireObjectField("Item", "name").key()).value.get())
        assertEquals(null, result.getCell(schema.requireObjectField("Item", "nickname").key()).value.get())
        assertSame(error, assertIs<ErrorEngineResult>(result.getCell(schema.requireObjectField("Item", "age").key()).value.get()).errorData)
        assertEquals("computed:Ada", result.getCell(schema.requireObjectField("Item", "computed").key()).value.get())
        assertEquals(1, calls.get())
    }

    @Test
    fun `only eligible passive lists get an asynchronous field task`() {
        val fixture = TestWorld.fromSDL(
            """
                type Query { container: Container! }
                type Container { first: [Item!]! second: [Item!]! small: [Item!]! labels: [String!]! }
                type Item { value: String! }
            """.trimIndent(),
        )
        val schema = fixture.assumptions.schema
        val container = schema.requireObjectField("Query", "container")
        val demand = fixture.schemas.fragmentFrom(
            "fragment ignored on Container { first { value } second { value } small { value } labels }",
        ).subselections
        val labels = List(16) { it.toString() }
        val items = labels.map { label -> schema.objectOf("Item") { "value" setTo label } }
        val output = schema.objectOf("Container") {
            "first" setTo items
            "second" setTo items.reversed()
            "small" setTo items.dropLast(1)
            "labels" setTo labels
        }

        fun ObjectEngineResult.cell(name: String) = getCell(schema.requireObjectField("Container", name).key())

        fun resolve(ordered: Boolean) =
            runBlocking {
                val fields = mutableListOf<String>()
                val observer = object : ResolutionObserver {
                    override val onTaskPrepared: (ResolutionTask) -> Unit = { task ->
                        if (task is FieldResolverTask) fields.add(task.publication.sourceOccurrence.selection.key.field.name)
                    }
                }
                val base = SharedOperationContext.create(fixture.assumptions, resolutionObserver = observer)
                val result = coroutineScope {
                    val operation = OperationContext.create(base, this, inOrderedMutation = ordered)
                    val parent = assertIs<ObjectEngineResult>(
                        operation.passiveValues.resolvePassiveValues(
                            value = output,
                            root = ObjectEngineResult.of(schema.requireQueryTypeDef(), values = emptyMap()),
                            expectedType = container.outputType,
                            path = listOf(container.key()),
                            invocationDemand = demand,
                            constructionDemand = Demand.checked(demand),
                        ),
                    )
                    assertEquals(setOf("first", "second", "small", "labels"), parent.keys.map { it.field.name }.toSet())
                    parent
                }
                assertEquals(if (ordered) emptyList() else listOf("first", "second"), fields.sorted())
                result
            }

        resolve(ordered = true)
        val result = resolve(ordered = false)
        val valueKey = schema.requireObjectField("Item", "value").key()

        fun values(name: String) =
            assertIs<ListEngineResult>(result.cell(name).value.get()).map {
                assertIs<ObjectEngineResult>(it.value.get()).getCell(valueKey).value.get()
            }
        assertEquals(labels, values("first"))
        assertEquals(labels.reversed(), values("second"))
    }

    @Test
    fun `an unconditional large list starts while its object's later fields are still being resolved`() {
        lateinit var containerTask: OrchestrationTask
        val root = resolveContainer("{ container { items { value } tail { value } } }") { orchestration ->
            containerTask = orchestration
            val container = orchestration.objectOER.occurrence.target
            assertTrue(container.cell("items").value.isCompleted, "The list waited for the later field")
            val items = assertIs<ListEngineResult>(container.cell("items").value.get())
            assertEquals(List(16) { "item-$it" }, items.map { assertIs<ObjectEngineResult>(it.value.get()).cell("value").value.get() })
            assertFalse(container.cell("tail").value.isCompleted, "The later field was already resolved")
        }

        assertTrue(containerTask.hasActiveWork)
        val container = assertIs<ObjectEngineResult>(root.cell("container").value.get())
        assertEquals("tail", assertIs<ObjectEngineResult>(container.cell("tail").value.get()).cell("value").value.get())
    }

    @Test
    fun `resolvers below an eagerly started list wait for parent fields that are not resolved yet`() {
        val root = resolveContainer("{ container { items { derived } } }") { orchestration ->
            val container = orchestration.objectOER.occurrence.target
            assertTrue(container.cell("items").value.isCompleted, "The list waited for the later field")
            val items = assertIs<ListEngineResult>(container.cell("items").value.get())
            items.forEach { assertFalse(assertIs<ObjectEngineResult>(it.value.get()).cell("derived").value.isCompleted) }
        }

        val container = assertIs<ObjectEngineResult>(root.cell("container").value.get())
        val derived = assertIs<ListEngineResult>(container.cell("items").value.get()).map { assertIs<ObjectEngineResult>(it.value.get()).cell("derived").value.get() }
        assertEquals(List(16) { "tail computed" }, derived)
    }

    @Test
    fun `a failure after a list has started reaches only the field that produced the object`() {
        val failure = IllegalStateException("later field")
        val requestJob = Job()

        val root = resolveContainer("{ container { items { derived } } healthy }", requestJob) { orchestration ->
            assertTrue(orchestration.objectOER.occurrence.target.cell("items").value.isCompleted, "The list waited for the later field")
            throw failure
        }

        val error = assertIs<ErrorEngineResult>(root.cell("container").value.get()).errorData
        assertSame(failure, error.cause)
        assertEquals("healthy", root.cell("healthy").value.get())
        assertTrue(requestJob.isActive, "The failure must not cancel the request")
        assertEquals(16, requestJob.children.count(), "Resolvers waiting for the discarded object's fields stay pending")
        requestJob.cancel()
    }

    /**
     * Resolves [operation] on this thread. When passive descent of the container reaches `tail`, runs all
     * work dispatched so far and then [beforeTail].
     */
    private fun resolveContainer(
        operation: String,
        requestJob: Job = Job(),
        beforeTail: (OrchestrationTask) -> Unit,
    ): ObjectEngineResult {
        val scheduler = TestCoroutineScheduler()
        var containerTask: OrchestrationTask? = null
        var paused = false
        val fixture = TestWorld.fromSDL(
            """
                directive @parent on FIELD_DEFINITION
                type Query { container: Container healthy: String }
                type Container { items: [Item!]! tail: Tail! computed: String }
                type Item { parent: Container @parent value: String! derived: String }
                type Tail { value: String! }
            """.trimIndent(),
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema

                fun data(
                    type: String,
                    vararg fields: Pair<String, Any?>
                ) = ResolvedEngineObjectData(schemas.graphQLSchema.getObjectType(type), mapOf(*fields))
                val fields = data("Container", "items" to List(16) { data("Item", "value" to "item-$it") }, "tail" to data("Tail", "value" to "tail"))
                val source = object : EngineObjectData.Sync by fields {
                    override fun get(selection: String): Any? {
                        val task = containerTask
                        if (selection == "tail" && task != null && !paused) {
                            paused = true
                            scheduler.advanceUntilIdle()
                            beforeTail(task)
                        }
                        return fields.get(selection)
                    }
                }
                mapOf(
                    schema.requireObjectField("Query", "container") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> source },
                    schema.requireObjectField("Query", "healthy") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> "healthy" },
                    schema.requireObjectField("Container", "computed") to fieldResolverOf(schema.emptyFragmentOf("Container")) { _, _ -> "computed" },
                    schema.requireObjectField("Item", "derived") to
                        fieldResolverOf(schemas.fragmentFrom("fragment ignored on Item { parent { tail { value } computed } }")) { input, _ ->
                            val parent = input.get("parent") as EngineObjectData.Sync
                            "${(parent.get("tail") as EngineObjectData.Sync).get("value")} ${parent.get("computed")}"
                        },
                )
            },
        )
        val observer = object : ResolutionObserver {
            override val onTaskPrepared: (ResolutionTask) -> Unit = { task ->
                if (task is OrchestrationTask && task.objectOER.occurrence.target.type.name == "Container") containerTask = task
            }
        }
        val root = OperationContext.create(
            SharedOperationContext.create(fixture.assumptions, resolutionObserver = observer),
            CoroutineScope(requestJob + StandardTestDispatcher(scheduler)),
        ).startResolve(fixture.schemas.operationSelectionsFrom(operation))
        scheduler.advanceUntilIdle()
        assertTrue(paused, "Passive descent did not reach the later field")
        return root
    }

    private fun ObjectEngineResult.cell(name: String) = getCell(type.requireField(name).key())

    @Test
    fun `passive-only object trees with small lists freeze synchronously as they are created`() {
        val worldFixture = TestWorld
            .fromSDL(
                """
                    type Query {
                      container: Container!
                    }

                    type Container {
                      items: [Item!]!
                      omitted: String
                    }

                    type Item {
                      value: String!
                      omitted: String
                    }
                """.trimIndent(),
            )
        val world = worldFixture.assumptions
        val schema = world.schema
        val containerField = schema.requireObjectField("Query", "container")
        val itemsKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Container", "items"),
                emptyMap(),
            )
        val containerOmittedKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Container", "omitted"),
                emptyMap(),
            )
        val valueKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Item", "value"),
                emptyMap(),
            )
        val itemOmittedKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Item", "omitted"),
                emptyMap(),
            )
        val output =
            schema.objectOf("Container") {
                "items" setTo
                    listOf(
                        objectOf("Item") { "value" setTo "one" },
                        objectOf("Item") { "value" setTo "two" },
                    )
            }
        val invocationDemand =
            worldFixture.schemas.fragmentFrom(
                "fragment ignored on Container { items { value } }",
            ).subselections

        val result =
            assertIs<ObjectEngineResult>(
                resolvePassiveValues(
                    world = world,
                    value = output,
                    expectedType = containerField.outputType,
                    path = listOf(containerField.key()),
                    invocationDemand = invocationDemand,
                    constructionDemand = selectionForestOf(),
                ),
            )

        assertFailsWith<NoSuchElementException> {
            result.reserveCell(containerOmittedKey)
        }
        val items =
            assertIs<ListEngineResult>(
                result.getCell(itemsKey).value.get(),
            )
        assertEquals(
            listOf("one", "two"),
            items.map { cell ->
                val item = assertIs<ObjectEngineResult>(cell.value.get())
                assertFailsWith<NoSuchElementException> {
                    item.reserveCell(itemOmittedKey)
                }
                item.getCell(valueKey).value.get()
            }
        )
    }

    @Test
    fun `projection materializes passive values while construction launches active values`() {
        val testWorld =
            TestWorld.fromDSL(
                """
                extend type Query { item: Item! }
                type Item {
                  raw: String!
                  computed: String! @resolver(script: "'computed'")
                  omitted: String
                }
                """.trimIndent(),
            )
        val world = testWorld.assumptions
        val schema = world.schema
        val itemField = schema.requireObjectField("Query", "item")
        val rawKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Item", "raw"),
                emptyMap(),
            )
        val computedKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Item", "computed"),
                emptyMap(),
            )
        val omittedKey =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Item", "omitted"),
                emptyMap(),
            )
        val output =
            schema.objectOf("Item") {
                "raw" setTo "raw"
            }
        val invocationDemand =
            testWorld.schemas.fragmentFrom(
                "fragment ignored on Item { raw }",
            ).subselections
        val constructionDemand =
            testWorld.schemas.fragmentFrom(
                "fragment ignored on Item { computed }",
            ).subselections

        val result =
            assertIs<ObjectEngineResult>(
                resolvePassiveValues(
                    world = world,
                    value = output,
                    expectedType = itemField.outputType,
                    path = listOf(itemField.key()),
                    invocationDemand = invocationDemand,
                    constructionDemand = constructionDemand,
                ),
            )

        assertEquals("raw", result.getCell(rawKey).value.get())
        assertEquals("computed", result.getCell(computedKey).value.get())
        assertFailsWith<NoSuchElementException> {
            result.reserveCell(omittedKey)
        }
    }

    @Test
    fun `source-provided active field coalesces equal invocation and construction keys`() {
        val testWorld =
            TestWorld.fromDSL(
                """
                extend type Query { item: Item! }
                type Item {
                  computed: String! @resolver(script: "throw 'standard resolver must not run'")
                }
                """.trimIndent(),
            )
        val world = testWorld.assumptions
        val schema = world.schema
        val itemField = schema.requireObjectField("Query", "item")
        val itemKey = itemField.key()
        val computedField = schema.requireObjectField("Item", "computed")
        val computedKey =
            ObjectEngineResult.GroundKey.of(
                field = computedField,
                arguments = Arguments.Resolved.of(computedField, emptyMap()),
            )
        val demand =
            selectionForestOf(
                Selection.of(
                    key = computedKey,
                    possibleTypes = setOf(schema.requireType("Item") as ViaductSchema.Object),
                    subselections = selectionForestOf(),
                ),
            )
        val output =
            schema.objectOf("Item") {
                "computed" setTo "ancestor"
            }

        val result =
            assertIs<ObjectEngineResult>(
                resolvePassiveValues(
                    world = world,
                    value = output,
                    expectedType = itemField.outputType,
                    path = listOf(itemKey),
                    invocationDemand = demand,
                    constructionDemand = demand,
                ),
            )

        assertEquals(1, result.keys.size)
        assertEquals(computedKey, result.keys.single { key -> key == computedKey })
        result.keys.forEach { key ->
            assertEquals("ancestor", result.getCell(key).value.get())
        }
    }

    private fun ViaductSchema.ObjectField.key(): ObjectEngineResult.GroundKey = ObjectEngineResult.GroundKey.of(this, emptyMap())

    private fun resolvePassiveValues(
        world: Assumptions,
        value: EngineOutputData?,
        expectedType: ViaductSchema.TypeExpr<ViaductSchema.OutputTypeDef>,
        path: List<PathComponent>,
        invocationDemand: SelectionForest,
        constructionDemand: SelectionForest,
    ): EngineResult? =
        runBlocking(resolverDispatcher) {
            coroutineScope {
                val baseOperation = SharedOperationContext.create(world)
                val operation =
                    OperationContext.create(
                        base = baseOperation,
                        requestScope = this,
                    )
                operation.passiveValues.resolvePassiveValues(
                    value = value,
                    root =
                        ObjectEngineResult.of(
                            world.schema.requireQueryTypeDef(),
                            values = emptyMap(),
                        ),
                    expectedType = expectedType,
                    path = path,
                    invocationDemand = invocationDemand,
                    constructionDemand = Demand.checked(constructionDemand),
                )
            }
        }
}
