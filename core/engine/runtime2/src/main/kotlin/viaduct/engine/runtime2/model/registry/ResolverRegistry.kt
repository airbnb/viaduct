package viaduct.engine.runtime2.model.registry

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.graphql.schema.ViaductSchema

/**
 * The externally supplied resolver slots and resolver-relative variable definitions fixed for one
 * reasoning world.
 *
 * A canonical object field is an actual resolver coordinate exactly when [contains] returns true.
 * Registration producers and field lookup callers supply definitions from the same canonical lowered schema.
 * The registry satisfies canonical schema ownership, special-field exclusions, query coverage,
 * resolver-local variable-template names, and acyclicity across object fields and
 * variable-template values. Acyclicity is intentionally checked over a conservative
 * coordinate-level possibility relation derived from fixed open fragment shapes. The relation
 * may therefore contain an edge whose exact occurrence is inactive because of an inclusion condition,
 * runtime type guard, or erroneous argument tuple. Even statically excluded selections contribute
 * dependencies, and the registry may reject a world whose exact active occurrences would be acyclic.
 *
 * Every variable is defined from one argument of its resolver field, from one nonempty canonical
 * [ObjectEngineResult.Key] path relative to that field's containing object, or by its resolver's
 * one-shot [FieldResolverDependencies.variablesProvider]. Object-field paths are structurally contained by the
 * defining field resolver's fixed [FieldResolverDependencies.objectFragment] envelope.
 * Variables referenced by a field resolver's object fragment, query fragment, or one of its
 * object-field paths belong to that same field. An object-field path must terminate at an
 * input-compatible value whose effective nullability and list shape can be coerced at every
 * argument position consuming the variable.
 */
interface ResolverRegistry {
    /**
     * The one factory that created this registry's prepared selections. Every [Assumptions] over this
     * registry exposes the same instance for operation decoding and nested execution.
     */
    val selectionForestFactory: SelectionForestFactory

    /** Creates the root Query input. Every Query field is supplied by a registered resolver. */
    fun createRootQueryInput(): EngineObjectData.Sync

    operator fun contains(field: ViaductSchema.ObjectField): Boolean

    /** Defined only when [field] is registered. */
    fun resolver(field: ViaductSchema.ObjectField): FieldValueResolver

    /** Retains grounded argument-bearing selections as producer fetch metadata, without supplying their values passively. */
    fun preservesArgumentSelections(
        field: ViaductSchema.ObjectField,
        engineExecutionContext: EngineExecutionContext? = null,
    ): Boolean = false

    /** Returns the checker for [field], or null when no field checker applies. */
    fun fieldChecker(field: ViaductSchema.ObjectField): FieldCheckerResolver? = null

    /** Returns the checker for [type], or null when no type checker applies. */
    fun typeChecker(type: ViaductSchema.Object): TypeCheckerResolver? = null

    /**
     * Whether [field]'s checker result alone decides access to the field, because no type-checker
     * result can combine with it. This holds when the field returns a scalar, an enum, a list (each
     * element carries its own type check), or a composite type with no type checker on any possible
     * object type.
     *
     * False is always safe: a checked read then waits for the value and its type check. A decorator
     * that adds type checkers must override this function.
     */
    fun isFieldCheckerFinal(field: ViaductSchema.ObjectField): Boolean = false

    /** Selects prepared construction inputs for this execution, or null when templates are unavailable. */
    fun precomputedConstructionDemand(
        field: ViaductSchema.ObjectField,
        context: EngineExecutionContext?,
    ): ConstructionDemandTemplate? = null

    /**
     * Registry-owned summaries for fixed checker inputs, looked up by checker instance.
     *
     * [checker] must be an instance that this registry returned from [fieldChecker] or [typeChecker].
     * Registry assembly replaces a checker prepared by another [SelectionForestFactory]; the original is then
     * not a valid argument. A decorator that returns its own checkers must also supply their summaries.
     */
    fun checkerParentDemand(checker: CheckerResolverBase<*>): CheckerParentConstructionDemand = error("This registry does not supply checker parent summaries")

    /** Requested-field transitions that can activate fixed parent requirements on this type. */
    fun parentSelectionDemand(type: ViaductSchema.Object): Map<String, ParentSelectionDemand> = emptyMap()
}

/** Direct inputs preserve source-sensitive activation boundaries. */
class ConstructionDemandTemplate internal constructor(
    val objectDemand: FragmentConstructionDemandTemplate,
    val queryDemand: FragmentConstructionDemandTemplate,
    val queryRootDemand: FragmentConstructionDemandTemplate?,
)

/**
 * [reusableDemand] can be shared directly across occurrences.
 * [templatedDemand] needs occurrence-specific processing, including variable instantiation and inclusion-condition handling.
 */
class FragmentConstructionDemandTemplate internal constructor(
    val reusableDemand: ObjectSelectionForest,
    internal val reusableParentDemand: ParentConstructionDemandTemplate,
    val templatedDemand: ObjectSelectionForest,
    internal val templatedParentDemand: ParentConstructionDemandTemplate,
)

/** Checker inputs retain raw provenance; active values resume ordinary resolver templates. */
internal class CheckerConstructionDemandTemplate(
    val staticObjectDemand: ObjectSelectionForest,
    val dynamicObjectDemand: ObjectSelectionForest,
    val staticQueryDemand: ObjectSelectionForest,
    val dynamicQueryDemand: ObjectSelectionForest,
)

/** Parent summaries depend on the registry even when the checker instance is shared. */
class CheckerParentConstructionDemand internal constructor() {
    internal val objectParentDemand = ParentConstructionDemandTemplate()
    internal val queryParentDemand = ParentConstructionDemandTemplate()
    internal val staticObjectParentDemand = ParentConstructionDemandTemplate()
    internal val dynamicObjectParentDemand = ParentConstructionDemandTemplate()
    internal val staticQueryParentDemand = ParentConstructionDemandTemplate()
    internal val dynamicQueryParentDemand = ParentConstructionDemandTemplate()
}

/** Indicates that no field resolver is defined at a valid schema coordinate. */
class MissingResolverException(
    val typeName: String,
    val fieldName: String,
) : NoSuchElementException("Missing field resolver: $typeName/$fieldName")
