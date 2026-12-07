package viaduct.engine.api

import graphql.execution.MergedField
import graphql.language.Field
import graphql.language.FragmentDefinition
import graphql.language.OperationDefinition
import graphql.parser.Parser
import graphql.schema.DataFetchingEnvironment
import graphql.schema.DataFetchingEnvironmentImpl
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.runtime.dfe.ViaductDataFetchingEnvironment
import viaduct.engine.runtime.dfe.engineExecutionContext
import viaduct.engine.runtime.dfe.requireViaductDataFetchingEnvironment

class ViaductDataFetchingEnvironmentTest {
    @Test
    fun `default field selection combines all merged fields with active field scope`() {
        val document = Parser().parseDocument(
            """
            query { item { ...ItemFields } item { name } }
            fragment ItemFields on Item { detail }
            """.trimIndent()
        )
        val fields = document.definitions.filterIsInstance<OperationDefinition>()
            .single().selectionSet.selections.filterIsInstance<Field>()
        val fragment = document.definitions.filterIsInstance<FragmentDefinition>().single()
        val activeFragments = mapOf(fragment.name to fragment)
        val bindings = mapOf("limit" to 5, "filter" to null)
        val activeScope = mockk<EngineExecutionContext.FieldExecutionScope> {
            every { fragments } returns activeFragments
            every { variables } returns bindings
        }
        val context = mockk<EngineExecutionContext> {
            every { fieldScope } returns activeScope
        }
        val graphqlEnvironment = DataFetchingEnvironmentImpl.newDataFetchingEnvironment()
            .mergedField(MergedField.newMergedField(fields).build())
            .fragmentsByName(emptyMap())
            .variables(mapOf("limit" to 10))
            .build()
        val environment: DataFetchingEnvironment = object :
            ViaductDataFetchingEnvironment,
            DataFetchingEnvironment by graphqlEnvironment {
            override val engineExecutionContext = context
        }

        val selection = environment.requireViaductDataFetchingEnvironment().fieldSelection

        assertSame(context, environment.engineExecutionContext)
        assertEquals(fields, selection.selections)
        assertEquals(activeFragments, selection.fragments)
        assertEquals(bindings, selection.variables)
    }

    @Test
    fun `plain GraphQL environment has no Viaduct execution context`() {
        val environment = DataFetchingEnvironmentImpl.newDataFetchingEnvironment().build()

        val exception = assertThrows<IllegalStateException> { environment.engineExecutionContext }

        assertTrue(exception.message.orEmpty().startsWith("Expected ViaductDataFetchingEnvironment"))
    }
}
