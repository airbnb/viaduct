package viaduct.engine.runtime2.contract

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import viaduct.engine.runtime2.arbitrary.FieldCoordinate
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.contract.GeneratedFieldCheckerCoverageSignature.FROM_PROVIDER_VARIABLE
import viaduct.engine.runtime2.contract.GeneratedFieldCheckerCoverageSignature.PARENT_READING_RESOLVER_INPUT
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom

class GeneratedFieldCheckerCoverageTest {
    private val world = TestWorld.fromSDL(
        """
        type Query {
          first: Result!
          second: Entity
        }

        union Result = Item

        interface Entity {
          value: Int!
        }

        type Item implements Entity {
          value: Int!
          other: Int!
        }
        """.trimIndent(),
    ).schemas

    @Test
    fun `a missed signature carried only by coordinates the mode leaves unchecked is reported as withheld`() {
        val message = missedFieldCheckerCoverageMessage(
            GeneratedFieldCheckerMode.MIXED,
            missingGenerated = setOf(PARENT_READING_RESOLVER_INPUT, FROM_PROVIDER_VARIABLE),
            missingActivated = setOf(PARENT_READING_RESOLVER_INPUT),
            withheldCases = mapOf(PARENT_READING_RESOLVER_INPUT to 9, FROM_PROVIDER_VARIABLE to 0),
            summary = "summary",
        )

        assertEquals(
            "Generated field-checker profile missed required coverage signatures" +
                "; not generated=[PARENT_READING_RESOLVER_INPUT, FROM_PROVIDER_VARIABLE]" +
                "; not activated=[PARENT_READING_RESOLVER_INPUT]" +
                "; withheld by MIXED=[PARENT_READING_RESOLVER_INPUT in 9 cases]" +
                " (each occurs only at generated checker coordinates MIXED leaves without a checker; " +
                "ArbitraryRegistry.generatedFieldCheckerCoordinates chooses them, so restore an installed witness there " +
                "rather than topping up the suite)" +
                "; summary",
            message,
        )
    }

    @Test
    fun `a missed signature no coordinate carries is not reported as withheld`() {
        val message = missedFieldCheckerCoverageMessage(
            GeneratedFieldCheckerMode.MIXED,
            missingGenerated = setOf(FROM_PROVIDER_VARIABLE),
            missingActivated = emptySet(),
            withheldCases = emptyMap(),
            summary = "summary",
        )

        assertEquals("Generated field-checker profile missed required coverage signatures; not generated=[FROM_PROVIDER_VARIABLE]; summary", message)
    }

    @Test
    fun `recognizes repeated concrete coordinates through different abstract object paths`() {
        val selections = world.fragmentFrom(
            """
            fragment Generated on Query {
              first { ... on Item { value } }
              second { value }
            }
            """.trimIndent(),
        ).subselections

        assertEquals(setOf(FieldCoordinate("Item", "value")), selections.repeatedSelectedFieldCoordinates())
    }

    @Test
    fun `different fields on the same returned type do not imply a repeated coordinate`() {
        val selections = world.fragmentFrom(
            """
            fragment Generated on Query {
              first { ... on Item { other } }
              second { value }
            }
            """.trimIndent(),
        ).subselections

        assertEquals(emptySet(), selections.repeatedSelectedFieldCoordinates())
    }

    @Test
    fun `one abstract field selection does not imply repetition`() {
        val selections = world.fragmentFrom(
            "fragment Generated on Query { second { value } }",
        ).subselections

        assertEquals(emptySet(), selections.repeatedSelectedFieldCoordinates())
    }
}
