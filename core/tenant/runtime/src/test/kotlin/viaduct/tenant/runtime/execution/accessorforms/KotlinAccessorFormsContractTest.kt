package viaduct.tenant.runtime.execution.accessorforms

import graphql.schema.GraphQLObjectType
import kotlin.coroutines.cancellation.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.api.internal.InternalContext
import viaduct.api.resolver.Resolver
import viaduct.engine.api.EngineObjectData
import viaduct.errors.ErroneousFieldException
import viaduct.errors.FieldError
import viaduct.errors.FrameworkException
import viaduct.errors.TenantResolverException
import viaduct.service.api.spi.FlagManager
import viaduct.tenant.runtime.execution.accessorforms.resolverbases.QueryResolvers
import viaduct.tenant.runtime.execution.accessorforms.resolverbases.WidgetResolvers

private fun joinReads(vararg reads: String?) = reads.joinToString("|") { it ?: "null" }

private class ContractEngineData(
    override val type: GraphQLObjectType,
    private val values: Map<String, Any?>,
) : EngineObjectData.Sync {
    override fun get(selection: String): Any? = values.getValue(selection).also { if (it is Exception) throw it }

    override fun getOrNull(selection: String): Any? = get(selection)

    override fun isPresent(selection: String): Boolean = values.containsKey(selection)

    override fun getSelections(): Iterable<String> = values.keys

    override suspend fun fetch(selection: String): Any? = get(selection)

    override suspend fun fetchOrNull(selection: String): Any? = get(selection)

    override suspend fun fetchSelections(): Iterable<String> = values.keys
}

private fun classify(block: () -> Any?): String =
    try {
        if (block() == null) "null" else "value"
    } catch (e: Exception) {
        e::class.simpleName ?: e.javaClass.simpleName
    }

private fun classify(
    label: String,
    vararg blocks: () -> Any?
): String = "$label=${blocks.joinToString(",") { classify(it) }}"

class KotlinAccessorFormsContractTest : AccessorFormsContractTest() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `generated accessors preserve data failure and cancellation behavior on both engines`(engine2: Boolean) {
        withViaductBuilder {
            withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = engine2 && flag == FlagManager.Flags.ENGINE2_ENABLED
            })
        }
        val result = execute("{ widget { failureReads } }")
        @Suppress("UNCHECKED_CAST")
        val widget = checkNotNull(result.getData())["widget"] as Map<String, Any?>
        val reads = (widget.getValue("failureReads") as String).split(";").associate {
            val (label, outcomes) = it.split("=", limit = 2)
            label to outcomes.split(",")
        }

        assertTrue(result.errors.isEmpty(), result.errors.toString())
        for (label in listOf("resolver", "resolverError", "stored", "wrapped")) {
            assertEquals("null", reads.getValue(label).last(), label)
        }
        assertEquals(listOf("FrameworkException", "FrameworkException"), reads.getValue("framework"))
        for (label in listOf("cancellation", "wrappedCancellation")) {
            assertEquals(listOf("CancellationException", "CancellationException"), reads.getValue(label))
        }
    }

    @Resolver
    class Query_WidgetResolver : QueryResolvers.Widget() {
        override suspend fun resolve(ctx: Context) = Widget.Builder(ctx).build()
    }

    @Resolver
    class Widget_NameResolver : WidgetResolvers.Name() {
        override suspend fun resolve(ctx: Context) = "widget"
    }

    @Resolver
    class Widget_NicknameResolver : WidgetResolvers.Nickname() {
        override suspend fun resolve(ctx: Context): String? = null
    }

    @Resolver
    class Widget_BrokenResolver : WidgetResolvers.Broken() {
        override suspend fun resolve(ctx: Context): String = throw IllegalStateException("boom")
    }

    @Resolver
    class Widget_BrokenByErrorResolver : WidgetResolvers.BrokenByError() {
        override suspend fun resolve(ctx: Context): String = TODO()
    }

    @Resolver("nickname")
    class Widget_NullReadsResolver : WidgetResolvers.NullReads() {
        override suspend fun resolve(ctx: Context): String {
            val widget = ctx.getObjectValue()
            return joinReads(widget.getNicknameOrThrow(), widget.getNickname())
        }
    }

    @Resolver("name")
    class Widget_UnselectedStrictReadResolver : WidgetResolvers.UnselectedStrictRead() {
        override suspend fun resolve(ctx: Context) = ctx.getObjectValue().getNicknameOrThrow()
    }

    @Resolver("name")
    class Widget_UnselectedSoftReadResolver : WidgetResolvers.UnselectedSoftRead() {
        override suspend fun resolve(ctx: Context) = ctx.getObjectValue().getNickname()
    }

    @Resolver("alias: name")
    class Widget_AliasedReadsResolver : WidgetResolvers.AliasedReads() {
        override suspend fun resolve(ctx: Context): String {
            val widget = ctx.getObjectValue()
            return joinReads(widget.getNameOrThrow("alias"), widget.getName("alias"))
        }
    }

    @Resolver("alias: name")
    class Widget_UnaliasedReadResolver : WidgetResolvers.UnaliasedRead() {
        override suspend fun resolve(ctx: Context) = ctx.getObjectValue().getNameOrThrow()
    }

    @Resolver
    class Widget_BuilderUnsetReadResolver : WidgetResolvers.BuilderUnsetRead() {
        override suspend fun resolve(ctx: Context) = Widget.Builder(ctx).name("built").build().getNickname()
    }

    @Resolver("broken brokenByError")
    class Widget_FailureReadsResolver : WidgetResolvers.FailureReads() {
        override suspend fun resolve(ctx: Context): String {
            fun widget(value: Exception) = rawWidget(ctx, "name", value)

            val resolver = ctx.getObjectValue()
            val stored = widget(ErroneousFieldException(listOf(FieldError("boom"))))
            val wrapped = widget(
                FrameworkException("boom", TenantResolverException(IllegalStateException(), "Widget.name"))
            )
            val framework = widget(FrameworkException("boom"))
            val cancellation = widget(CancellationException("boom"))
            val wrappedCancellation = widget(
                FrameworkException(
                    "boom",
                    TenantResolverException(CancellationException("boom"), "Widget.name"),
                )
            )
            return listOf(
                classify("resolver", resolver::getBrokenOrThrow, resolver::getBroken),
                classify("resolverError", resolver::getBrokenByErrorOrThrow, resolver::getBrokenByError),
                classify("stored", stored::getNameOrThrow, stored::getName),
                classify("wrapped", wrapped::getNameOrThrow, wrapped::getName),
                classify("framework", framework::getNameOrThrow, framework::getName),
                classify("cancellation", cancellation::getNameOrThrow, cancellation::getName),
                classify("wrappedCancellation", wrappedCancellation::getNameOrThrow, wrappedCancellation::getName),
            ).joinToString(";")
        }
    }

    @Resolver
    class Widget_InvalidValueReadsResolver : WidgetResolvers.InvalidValueReads() {
        override suspend fun resolve(ctx: Context): String {
            val nonNull = rawWidget(ctx, "requiredName", null)
            val listElement = rawWidget(ctx, "strictTags", listOf(null))
            val list = rawWidget(ctx, "tags", "not-a-list")
            val objectValue = rawWidget(ctx, "child", "not-an-object")
            val otherType = ctx.schema.schema.getObjectType("Other")
            val other = ContractEngineData(otherType, mapOf("value" to "other"))
            val concreteType = rawWidget(ctx, "child", other)
            val interfaceType = rawWidget(ctx, "abstractChild", other)
            val objectListElement = rawWidget(ctx, "children", listOf(other))
            return listOf(
                classify("nonNull", nonNull::getRequiredNameOrThrow, nonNull::getRequiredName),
                classify("listElement", listElement::getStrictTagsOrThrow, listElement::getStrictTags),
                classify("list", list::getTagsOrThrow, list::getTags),
                classify("object", objectValue::getChildOrThrow, objectValue::getChild),
                classify("concreteType", concreteType::getChildOrThrow, concreteType::getChild),
                classify("interfaceType", interfaceType::getAbstractChildOrThrow, interfaceType::getAbstractChild),
                classify("objectListElement", objectListElement::getChildrenOrThrow, objectListElement::getChildren),
            ).joinToString(";")
        }
    }

    companion object {
        private fun rawWidget(
            context: InternalContext,
            field: String,
            value: Any?,
        ): Widget {
            val type = context.schema.schema.getObjectType("Widget")
            return Widget(context, ContractEngineData(type, mapOf(field to value)))
        }
    }
}
