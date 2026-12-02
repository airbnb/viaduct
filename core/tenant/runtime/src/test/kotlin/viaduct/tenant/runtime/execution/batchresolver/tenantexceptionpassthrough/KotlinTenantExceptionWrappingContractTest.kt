@file:Suppress("unused", "ClassName")

package viaduct.tenant.runtime.execution.batchresolver.tenantexceptionpassthrough

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.api.FieldValue
import viaduct.api.documents.GraphQLOperation
import viaduct.api.documents.QueryFromAnnotation
import viaduct.api.resolver.Resolver
import viaduct.errors.ErroneousFieldException
import viaduct.errors.FieldError
import viaduct.errors.TenantUsageException
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.globalid.GlobalIDCodecDefault
import viaduct.tenant.runtime.execution.batchresolver.tenantexceptionpassthrough.resolverbases.NodeResolvers
import viaduct.tenant.runtime.execution.batchresolver.tenantexceptionpassthrough.resolverbases.QueryResolvers

@GraphQLOperation("{ dependency }")
object NodeDependencyQuery : QueryFromAnnotation()

class KotlinTenantExceptionWrappingContractTest : TenantExceptionWrappingContractTest() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `node batch error entries preserve dependency failures and healthy siblings`(engine2: Boolean) {
        withViaductBuilder {
            withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = engine2 && flag == FlagManager.Flags.ENGINE2_ENABLED
            })
        }
        val first = GlobalIDCodecDefault.serialize("DependentItem", "first")
        val second = GlobalIDCodecDefault.serialize("DependentItem", "second")

        val result = execute("""{ first: dependentItem(id: "$first") { id } second: dependentItem(id: "$second") { id } }""")

        assertEquals(mapOf("first" to mapOf("id" to first), "second" to null), result.getData())
        assertEquals(1, result.errors.size)
        val error = result.errors.single()
        assertEquals(listOf("second"), error.path)
        assertTrue(error.message.contains("node dependency failed"))
        assertFalse(error.message.contains("EngineErrorDataReadException"))
        assertFalse(error.extensions["isFrameworkError"].toString() == "true")
    }

    @Resolver
    class Query_DependentItemResolver : QueryResolvers.DependentItem() {
        override suspend fun resolve(ctx: Context): DependentItem = ctx.ref(ctx.arguments.id)
    }

    @Resolver
    class Query_DependencyResolver : QueryResolvers.Dependency() {
        override suspend fun resolve(ctx: Context): String = error("node dependency failed")
    }

    @Resolver
    class DependentItemResolver : NodeResolvers.DependentItem() {
        override suspend fun batchResolve(contexts: List<Context>): Map<Context, FieldValue<DependentItem>> =
            contexts.associateWith { ctx ->
                try {
                    if (ctx.id.internalID == "second") (ctx.query(NodeDependencyQuery) as Query).getDependencyOrThrow()
                    FieldValue.ofValue(DependentItem.Builder(ctx).id(ctx.id).build())
                } catch (failure: Exception) {
                    FieldValue.ofError(failure)
                }
            }
    }

    override fun setNodeBatchShouldReturnTenantException(enabled: Boolean) {
        ItemResolver.shouldReturnTenantException = enabled
    }

    override fun setNodeBatchShouldReturnErroneousFieldException(enabled: Boolean) {
        ItemResolver.shouldReturnErroneousFieldException = enabled
    }

    @Resolver
    class Query_ItemResolver : QueryResolvers.Item() {
        override suspend fun resolve(ctx: Context): Item = ctx.ref(ctx.arguments.id)
    }

    @Resolver
    class ItemResolver : NodeResolvers.Item() {
        companion object {
            var shouldReturnTenantException = false
            var shouldReturnErroneousFieldException = false
        }

        override suspend fun batchResolve(contexts: List<Context>): Map<Context, FieldValue<Item>> =
            contexts.associateWith { ctx ->
                when {
                    shouldReturnTenantException ->
                        FieldValue.ofError(TenantUsageException("node api misuse"))
                    shouldReturnErroneousFieldException ->
                        FieldValue.ofError(
                            ErroneousFieldException(
                                listOf(FieldError(message = "upstream error"))
                            )
                        )
                    else ->
                        FieldValue.ofValue(Item.Builder(ctx).id(ctx.id).build())
                }
            }
    }
}
