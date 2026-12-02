@file:Suppress("unused", "ClassName")

package viaduct.tenant.runtime.execution.fieldbatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.api.FieldValue
import viaduct.api.resolver.Resolver
import viaduct.service.api.spi.FlagManager
import viaduct.tenant.runtime.execution.fieldbatch.resolverbases.ItemResolvers
import viaduct.tenant.runtime.execution.fieldbatch.resolverbases.QueryResolvers

class KotlinFieldBatchResolverContractTest : FieldBatchResolverContractTest() {
    private object ReadOutcome

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `batch error entries preserve hard-read failures and healthy siblings on both engines`(engine2: Boolean) {
        withViaductBuilder {
            withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = engine2 && flag == FlagManager.Flags.ENGINE2_ENABLED
            })
        }
        val result = execute("{ items(count: 3) { id listField { id } } }", requestContext = ReadOutcome)
        @Suppress("UNCHECKED_CAST")
        val items = checkNotNull(result.getData())["items"] as List<Map<String, Any?>>

        assertEquals(listOf("item-1", "item-2", "item-3"), items.map { it["id"] })
        assertNotNull(items[0]["listField"])
        assertNotNull(items[1]["listField"])
        assertNull(items[2]["listField"])
        assertEquals(1, result.errors.size)
        val error = result.errors.single()
        assertEquals(listOf("items", 2, "listField"), error.path)
        assertTrue(error.message.contains("item failed"))
        assertFalse(error.message.contains("EngineErrorDataReadException"))
        assertFalse(error.extensions["isFrameworkError"].toString() == "true")
    }

    @Resolver(objectValueFragment = "fragment _ on Item { id }")
    class Item_OutcomeFieldResolver : ItemResolvers.OutcomeField() {
        override suspend fun batchResolve(contexts: List<Context>): List<FieldValue<String?>> {
            if (contexts.any { it.arguments.failBatch == true }) throw IllegalStateException("batch failed")
            return contexts.map { ctx ->
                when (ctx.getObjectValue().getIdOrThrow()) {
                    "item-1" -> FieldValue.ofValue("success")
                    "item-2" -> FieldValue.ofValue(null)
                    else -> FieldValue.ofError(IllegalArgumentException("item failed"))
                }
            }
        }
    }

    @Resolver
    class Query_ItemsResolver : QueryResolvers.Items() {
        override suspend fun resolve(ctx: Context): List<Item> {
            val count = ctx.arguments.count ?: 2
            return (1..count).map { i ->
                Item.Builder(ctx).id("item-$i").build()
            }
        }
    }

    @Resolver(
        objectValueFragment = "fragment _ on Item { id }",
    )
    class Item_BatchedFieldResolver : ItemResolvers.BatchedField() {
        override suspend fun batchResolve(contexts: List<Context>): List<FieldValue<String>> {
            return contexts.map { ctx ->
                val itemId = ctx.getObjectValue().getIdOrThrow()
                FieldValue.Companion.ofValue("batched-$itemId-size-${contexts.size}")
            }
        }
    }

    @Resolver(
        objectValueFragment = "fragment _ on Item { id outcomeField }",
    )
    class Item_ListFieldResolver : ItemResolvers.ListField() {
        override suspend fun batchResolve(contexts: List<Context>): List<FieldValue<List<Item>>> {
            return contexts.map { ctx ->
                try {
                    if (ctx.requestContext === ReadOutcome) ctx.getObjectValue().getOutcomeFieldOrThrow()
                    val itemId = ctx.getObjectValue().getIdOrThrow()
                    FieldValue.Companion.ofValue(
                        (1..contexts.size).map { i ->
                            Item.Builder(ctx).id("$itemId-list-$i-size-${contexts.size}").build()
                        }
                    )
                } catch (failure: Exception) {
                    FieldValue.ofError(failure)
                }
            }
        }
    }
}
