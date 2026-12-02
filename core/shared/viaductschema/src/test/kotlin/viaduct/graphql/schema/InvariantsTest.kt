package viaduct.graphql.schema

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.graphql.schema.builder.InterfaceTypeBuilder
import viaduct.graphql.schema.builder.ObjectTypeBuilder
import viaduct.graphql.schema.builder.OutputFieldBuilder
import viaduct.graphql.schema.builder.ScalarTypeBuilder
import viaduct.graphql.schema.builder.TypeExprBuilder
import viaduct.graphql.schema.builder.UnionTypeBuilder
import viaduct.graphql.schema.builder.ViaductSchemaBuilder
import viaduct.invariants.FailureCollector

class InvariantsTest {
    private class RetypedSchema(
        delegate: ViaductSchema,
        override val types: Map<String, ViaductSchema.TypeDef>,
    ) : ViaductSchema by delegate

    private val schema: ViaductSchema =
        TypeExprBuilder("String").let { stringType ->
            ViaductSchemaBuilder(
                queryTypeName = null,
                noStandardDefs = true,
            ).addDefinition(ScalarTypeBuilder("String"))
                .addDefinition(InterfaceTypeBuilder("Node").addField(OutputFieldBuilder("id", stringType)))
                .addDefinition(ObjectTypeBuilder("A").addInterface("Node").addField(OutputFieldBuilder("id", stringType)))
                .addDefinition(ObjectTypeBuilder("B").addInterface("Node").addField(OutputFieldBuilder("id", stringType)))
                .addDefinition(UnionTypeBuilder("First").addMember("A").addMember("B"))
                .addDefinition(UnionTypeBuilder("Second").addMember("A"))
                .build()
        }

    private fun failingContexts(
        types: Map<String, ViaductSchema.TypeDef>,
        label: String,
    ): List<String> {
        val check = FailureCollector()
        checkViaductSchemaInvariants(RetypedSchema(schema, types), check)
        return check.filter { it.label == label }.map { it.context }
    }

    @Test
    fun `consistent memberships satisfy the invariants`() {
        val check = FailureCollector()
        checkViaductSchemaInvariants(schema, check)
        assertTrue(check.isEmpty, check.toListOfErrors().joinToString("\n"))
    }

    @Test
    fun `object unions must list every union entry that contains the object`() {
        val types = schema.types + ("SecondAlias" to schema.types.getValue("Second"))

        assertEquals(listOf("A"), failingContexts(types, "OBJECT_UNIONS"))
    }

    @Test
    fun `object unions must not list a union entry that omits the object`() {
        val second = schema.types.getValue("Second") as ViaductSchema.Union
        val emptied =
            object : ViaductSchema.Union by second {
                override val possibleObjectTypes = emptySet<ViaductSchema.Object>()
            }

        assertEquals(listOf("A"), failingContexts(schema.types + ("Second" to emptied), "OBJECT_UNIONS"))
    }

    @Test
    fun `interface possible object types must list every implementing object entry`() {
        val types = schema.types + ("BAlias" to schema.types.getValue("B"))

        assertEquals(listOf("Node"), failingContexts(types, "POSSIBLE_OBJECT_TYPES_EXHAUSTIVE"))
    }

    @Test
    fun `interface possible object types must not list an object entry that does not implement it`() {
        val b = schema.types.getValue("B") as ViaductSchema.Object
        val detached =
            object : ViaductSchema.Object by b {
                override val supers = emptyList<ViaductSchema.Interface>()
            }

        assertEquals(listOf("Node"), failingContexts(schema.types + ("B" to detached), "POSSIBLE_OBJECT_TYPES_EXHAUSTIVE"))
    }

    @Test
    fun `membership checks ignore the order of the schema types`() {
        val types = listOf("String", "Second", "First", "B", "A", "Node").associateWith { schema.types.getValue(it) }

        assertEquals(emptyList<String>(), failingContexts(types, "OBJECT_UNIONS"))
        assertEquals(emptyList<String>(), failingContexts(types, "POSSIBLE_OBJECT_TYPES_EXHAUSTIVE"))
    }
}
