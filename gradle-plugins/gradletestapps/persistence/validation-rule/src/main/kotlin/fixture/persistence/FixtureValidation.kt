@file:OptIn(viaduct.apiannotations.ExperimentalApi::class)

package fixture.persistence

import viaduct.gradle.spi.ValidationRuleProvider
import viaduct.gradle.spi.ViaductRuleSet
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.validation.SchemaLocation
import viaduct.graphql.schema.validation.SchemaValidationError
import viaduct.graphql.schema.validation.ValidationContext
import viaduct.graphql.schema.validation.ValidationRule

class FixtureValidation : ValidationRuleProvider {
    override fun createRuleSet(schema: ViaductSchema): ViaductRuleSet =
        object : ViaductRuleSet {
            override fun createContext(): ValidationContext? = null

            override fun getRules() =
                listOf(object : ValidationRule("dev.example.persistence.fixture") {
                    override fun visitSchema(ctx: ValidationContext) {
                        if ("DisallowedFixtureType" in ctx.schema.types) {
                            ctx.reportError(
                                "PERSISTENCE_FIXTURE_RULE",
                                "DisallowedFixtureType is rejected by the published validation SPI fixture",
                                SchemaLocation(emptyList()),
                                SchemaValidationError.Severity.ERROR,
                            )
                        }
                    }
                })
        }
}
