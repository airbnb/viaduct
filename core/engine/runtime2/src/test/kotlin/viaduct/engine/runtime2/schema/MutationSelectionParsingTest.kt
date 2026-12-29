package viaduct.engine.runtime2.schema

import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.util.Collections
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.runtime2.model.MutationSelection
import viaduct.engine.runtime2.model.MutationSelectionForest

class MutationSelectionParsingTest {
    private val schemas = ViaductAndGJSchema.fromGraphQLSchema(
        UnExecutableSchemaGenerator.makeUnExecutableSchema(
            SchemaParser().parse(
                """
                directive @namespaceType on OBJECT
                directive @resolver on FIELD_DEFINITION
                type Query { value: Int }
                type Mutation { group: Group, update(value: Int = 1): Payload @resolver }
                type Group @namespaceType { nested: Nested, update(value: Int = 1): Payload @resolver }
                type Nested @namespaceType { update(value: Int): Payload @resolver }
                type Payload { value: Int }
                """.trimIndent(),
            ),
        ),
    )

    @Test
    fun `mutations collect by response key in source order while keys remain alias free`() {
        val forest = schemas.operationSelectionsFrom(
            """
            mutation {
                second: update { value }
                group { nested { update(value: 2) { value } } first: update { value } }
                ...More
                second: update { value }
            }
            fragment More on Mutation { third: update { value } }
            """.trimIndent(),
        ) as MutationSelectionForest
        val selections = forest.orderedSelections()
        assertEquals(listOf("second", "group", "third"), selections.map { it.responseKey })
        assertEquals(selections.first().key, selections.last().key)
        assertNotEquals(selections.first().responseKey, selections.last().responseKey)
        assertTrue(selections.all { it.key.field.containingDef == forest.type })
        val group = assertInstanceOf(MutationSelection.Namespace::class.java, selections[1]).subselections
        assertEquals(listOf("nested", "first"), group.orderedSelections().map { it.responseKey })
        val nested = assertInstanceOf(MutationSelection.Namespace::class.java, group.orderedSelections().first()).subselections
        val activeFields = listOf(selections.first(), selections.last(), nested.orderedSelections().single(), group.orderedSelections().last())
        activeFields.forEach { field ->
            val payload = assertInstanceOf(MutationSelection.Field::class.java, field).subselections
            assertTrue(payload.all { it.key.field.name == "value" })
            assertFalse(payload.isEmpty())
        }
    }

    @Test
    fun `excluded fields and fragments do not occupy execution positions`() {
        val forest = schemas.operationSelectionsFrom(
            "mutation(${ '$' }enabled: Boolean!) { omitted: update @skip(if: true) { value } ... @include(if: ${ '$' }enabled) { group { update { value } } } kept: update { value } }",
            mapOf("enabled" to false),
        ) as MutationSelectionForest
        assertEquals(listOf("kept"), forest.orderedSelections().map { it.responseKey })
    }

    @Test
    fun `execution order survives attempts to modify the source and returned lists`() {
        val decoded = schemas.operationSelectionsFrom(
            "mutation { first: update { value } second: update { value } third: update { value } }",
        ) as MutationSelectionForest
        val source = decoded.orderedSelections().toMutableList()
        val forest = MutationSelectionForest.of(schemas.loweredSchema, decoded.type, source)

        source.reverse()
        source.removeLast()
        // Java callers see the returned list as mutable.
        @Suppress("UNCHECKED_CAST")
        val returned = forest.orderedSelections() as MutableList<MutationSelection>
        assertThrows<UnsupportedOperationException> { Collections.reverse(returned) }
        assertThrows<UnsupportedOperationException> { returned.clear() }

        assertEquals(listOf("first", "second", "third"), forest.orderedSelections().map { it.responseKey })
    }

    @Test
    fun `mutation forests reject a Query root type`() {
        assertThrows<IllegalArgumentException> { MutationSelectionForest.of(schemas.loweredSchema, schemas.loweredSchema.queryTypeDef!!, emptyList()) }
    }
}
