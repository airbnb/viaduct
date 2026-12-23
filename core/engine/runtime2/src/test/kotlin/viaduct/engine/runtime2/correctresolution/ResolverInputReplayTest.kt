@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.correctresolution

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineErrorDataReadException
import viaduct.engine.runtime2.model.EngineObjectDataEntry
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.accessDenialOf
import viaduct.engine.runtime2.model.claimReport
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.materializedEngineObjectDataOf
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.resolution.framework.materializeResult
import viaduct.graphql.schema.ViaductSchema

class ResolverInputReplayTest {
    private val worldFixture =
        TestWorld.fromSDL(
            """
            directive @bypassPolicyCheck on FIELD
            type Query { item: Item! items: [[Item!]!]! holder: Holder! scalar: Int! consume: Int! }
            type Holder { item: Item! }
            type Item { value: Int! }
            """.trimIndent(),
            typeCheckers = { schema ->
                val item = schema.loweredSchema.requireType("Item") as ViaductSchema.Object
                mapOf(item to TypeCheckerResolver.of(item, schema.loweredSchema.requireQueryTypeDef()) { _, _ -> CheckerResult.Success })
            },
        )
    private val world = worldFixture.assumptions
    private val schema = worldFixture.schemas
    private val query = schema.loweredSchema.requireQueryTypeDef()
    private val consumer = schema.loweredSchema.requireObjectField("Query", "consume")
    private val consumerKey = ObjectEngineResult.GroundKey.of(consumer, emptyMap())

    @Test
    fun `replay accepts a denial that combine creates afresh and passes on the observed input`() {
        ITEM_SELECTIONS.forEach { selection ->
            val root = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial() }))
            val observed = root.input(selection)

            assertSame(observed, replay(root, selection, observed), selection)
        }
    }

    @Test
    fun `replay accepts a fresh denial whose error is a read failure`() {
        val readFailure = { EngineErrorDataReadException.of(EngineErrorData.of(IllegalStateException("read failed"))) }
        ITEM_SELECTIONS.forEach { selection ->
            val root = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial(error = readFailure()) }))

            assertNotNull(replay(root, selection, root.input(selection)), selection)
        }
    }

    @Test
    fun `replay rejects a field denial when the combined result grants access`() {
        ITEM_SELECTIONS.forEach { selection ->
            val granted = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial(denies = { false }) }))
            val denied = root(fieldResult = Denial(), typeResult = CheckerResult.Success)

            assertNull(replay(granted, selection, denied.input(selection)), selection)
            assertNull(replay(denied, selection, granted.input(selection)), selection)
            assertNotNull(replay(granted, selection, granted.input(selection)), selection)
        }
    }

    @Test
    fun `replay decides each list element by its type result`() {
        val selection = "items { value }"
        val granted = root(typeResult = CheckerResult.Success)
        val denied = root(typeResult = Denial())

        assertNotNull(replay(denied, selection, root(typeResult = Denial()).input(selection)))
        assertNull(replay(granted, selection, denied.input(selection)))
        assertNull(replay(denied, selection, granted.input(selection)))
    }

    @Test
    fun `replay rejects a raw error where the reconstructed input is denied`() {
        val rawErrors =
            mapOf(
                "unreported" to EngineErrorData.of(IllegalStateException("resolver failed")),
                "reported" to EngineErrorData.of(IllegalStateException("resolver failed")).also { it.claimReport() },
                "denied read that the resolver rethrew" to accessDenialOf(IllegalStateException("denied elsewhere")),
            )
        rawErrors.forEach { (description, rawError) ->
            val denied = root(scalar = ErrorEngineResult.of(rawError), scalarFieldResult = Denial())
            val granted = root(scalar = ErrorEngineResult.of(rawError))

            assertNotNull(replay(denied, "scalar", denied.input("scalar")))
            assertNull(replay(denied, "scalar", granted.input("scalar")), description)
            assertNull(replay(granted, "scalar", denied.input("scalar")), description)
            assertNotNull(replay(granted, "scalar", granted.input("scalar")))
        }
    }

    @Test
    fun `replay tells a raw error from a denial that has the same cause`() {
        val rawErrors =
            mapOf(
                "resolver failure" to EngineErrorData.of(IllegalStateException("resolver failed")),
                "denied read that the resolver rethrew" to accessDenialOf(IllegalStateException("denied elsewhere")),
            )
        rawErrors.forEach { (description, rawError) ->
            val scalar = ErrorEngineResult.of(rawError)
            val denied = root(scalar = scalar, scalarFieldResult = Denial(error = EngineErrorDataReadException.of(rawError)))
            val otherDenied = root(scalar = scalar, scalarFieldResult = Denial())
            val granted = root(scalar = scalar)

            assertNull(replay(denied, "scalar", granted.input("scalar")), description)
            assertNull(replay(granted, "scalar", denied.input("scalar")), description)
            assertNotNull(replay(denied, "scalar", denied.input("scalar")), description)
            assertNotNull(replay(denied, "scalar", otherDenied.input("scalar")), description)
            assertNotNull(replay(granted, "scalar", granted.input("scalar")), description)
        }
    }

    @Test
    fun `replay rejects a resolver error from another cell where an object is denied`() {
        val item = schema.loweredSchema.requireObjectField("Query", "item")
        listOf(false, true).forEach { isReported ->
            val scalarError = EngineErrorData.of(IllegalStateException("scalar failed")).also { if (isReported) it.claimReport() }
            val root = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial() }), scalar = ErrorEngineResult.of(scalarError))
            val observed = materializedEngineObjectDataOf(query, listOf(EngineObjectDataEntry.of("item", item, scalarError)))

            assertNull(replay(root, "item { value }", observed), "reported: $isReported")
        }
    }

    @Test
    fun `replay applies the resolver exemption of each alias`() {
        val bypassable = { Denial(denies = { !checkNotNull(it.fieldDirectives).hasDirective("bypassPolicyCheck") { arguments -> arguments.isEmpty() } }) }
        val root = root(fieldResult = Denial(), typeResult = Denial(combined = bypassable))
        val selection = "first: item { value } second: item @bypassPolicyCheck { value }"
        val swapped = "first: item @bypassPolicyCheck { value } second: item { value }"

        assertNotNull(replay(root, selection, root.input(selection)))
        assertNull(replay(root, selection, root.input(swapped)))
    }

    @Test
    fun `replay still requires the exact value beside a fresh denial`() {
        val selection = "item { value } scalar"
        val root = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial() }), scalar = 1)
        val otherValue = root(fieldResult = Denial(), typeResult = Denial(combined = { Denial() }), scalar = 2)

        assertNotNull(replay(root, selection, root.input(selection)))
        assertNull(replay(root, selection, otherValue.input(selection)))
    }

    private fun root(
        fieldResult: CheckerResult? = null,
        typeResult: CheckerResult? = null,
        scalar: Any = 1,
        scalarFieldResult: CheckerResult? = null,
    ): ObjectEngineResult {
        fun key(
            type: String,
            field: String
        ) = ObjectEngineResult.GroundKey.of(schema.loweredSchema.requireObjectField(type, field), emptyMap())

        fun item() =
            ObjectEngineResult.of(
                schema.loweredSchema.requireType("Item") as ViaductSchema.Object,
                values = mapOf(key("Item", "value") to 1),
                typeCheckerResult = Promise.of(typeResult),
            )
        val holder =
            ObjectEngineResult.of(
                schema.loweredSchema.requireType("Holder") as ViaductSchema.Object,
                values = mapOf(key("Holder", "item") to item()),
                fieldCheckerResults = mapOf(key("Holder", "item") to fieldResult),
            )
        val itemsType = checkNotNull(schema.loweredSchema.requireObjectField("Query", "items").outputType.unwrapList())
        val items = ListEngineResult.of(itemsType, listOf(ListEngineResult.of(checkNotNull(itemsType.unwrapList()), listOf(item()))))
        return ObjectEngineResult.of(
            query,
            values = mapOf(key("Query", "item") to item(), key("Query", "items") to items, key("Query", "holder") to holder, key("Query", "scalar") to scalar),
            fieldCheckerResults =
                mapOf(key("Query", "item") to fieldResult, key("Query", "items") to null, key("Query", "holder") to null, key("Query", "scalar") to scalarFieldResult),
        )
    }

    private fun ObjectEngineResult.input(
        selection: String,
        checked: Boolean = true,
    ): EngineObjectData.Sync =
        runBlocking {
            materializeResult(SharedOperationContext.create(world), selections(selection), fieldResolverCycleTask(listOf(consumerKey)), checked = checked)
        }

    private fun selections(selection: String) = schema.fragmentFrom("fragment Input on Query { $selection }").materializeSelections

    private fun replay(
        root: ObjectEngineResult,
        selection: String,
        observed: EngineObjectData.Sync,
    ): EngineObjectData.Sync? {
        val id = ResolverOccurrenceId.at(root, listOf(consumerKey))
        val emptyQuery = engineObjectDataOf(query)
        val observer = CorrectnessResolverObserver().apply {
            onResolverInvocation(
                ResolverInvocationObservation(
                    listOf(consumerKey),
                    consumer,
                    observed,
                    selections(selection),
                    emptyQuery,
                    schema.loweredSchema.emptyFragmentOf("Query").materializeSelections,
                    Arguments.Resolved.of(consumer, emptyMap()),
                    null,
                    id,
                )
            )
        }
        return SharedOperationContext.create(world, resolutionObserver = observer)
            .resolverInputsForReplay(
                id,
                ReconstructedResolverInput(root.input(selection)) { root.input(selection, checked = false) },
                ReconstructedResolverInput(emptyQuery),
            )?.objectValue
    }

    private companion object {
        val ITEM_SELECTIONS = listOf("item { value }", "alias: item { value }", "holder { alias: item { value } }")
    }
}

private class Denial(
    private val denies: (CheckerResultContext) -> Boolean = { true },
    private val combined: (() -> CheckerResult.Error)? = null,
    override val error: Exception = IllegalStateException("denied"),
) : CheckerResult.Error {
    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = denies(ctx)

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = combined?.invoke() ?: this
}
