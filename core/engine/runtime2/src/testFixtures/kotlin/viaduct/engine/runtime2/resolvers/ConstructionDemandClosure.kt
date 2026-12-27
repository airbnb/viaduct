package viaduct.engine.runtime2.resolvers

import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.OrchestrationConstructionDemand
import viaduct.engine.runtime2.resolution.framework.ResolverInputConstructionDemand
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.argumentsContainErrorValue
import viaduct.engine.runtime2.resolution.framework.plus
import viaduct.engine.runtime2.resolution.framework.requiresStandardResolution
import viaduct.engine.runtime2.resolution.liftParentConstructionDemand
import viaduct.graphql.schema.ViaductSchema

/**
 * Closes object- and Query-rooted construction demand for one orchestration scope.
 *
 * Object-side resolvers contribute object fragments to
 * [OrchestrationConstructionDemand.objectRooted] and Query fragments to
 * [OrchestrationConstructionDemand.queryRooted]. Query-side resolvers contribute both fragments
 * back to the Query-rooted component. Every resolver input contribution is checked even when
 * unchecked demand activated its owner. Applicable type-checker fragments likewise contribute
 * unchecked demand on their object and associated Query roots.
 *
 * Each step grounds selections under existing variable bindings, binds variables for newly discovered
 * standard resolvers, and adds their direct input-fragment demand as checked. Active checker
 * object fragments add unchecked demand on the same root side. Type-checker fragments are added
 * once for each checked root occurrence. Fields supplied by the object source remain passive. The
 * associated Query OER has no passive source; every demanded Query field uses its registered
 * resolver. Only demand and expansion bookkeeping change between steps.
 */
fun EngineObjectData.Sync.closeOrchestrationConstructionDemand(
    operation: SharedOperationContext<*>,
    objectOccurrence: OEROccurrence,
    queryOccurrence: OEROccurrence,
    initialDemand: OrchestrationConstructionDemand<SelectionForest>,
): OrchestrationConstructionDemand<ObjectSelectionForest> {
    require(schemaType(operation.world.schema) == objectOccurrence.target.type) {
        "Source type ${type.name} does not match result type ${objectOccurrence.target.type.name}"
    }
    require(queryOccurrence.target.type == operation.world.schema.requireQueryTypeDef()) {
        "Query-rooted construction demand must target Query"
    }
    require(
        queryOccurrence.root === queryOccurrence.target &&
            queryOccurrence.path.isEmpty(),
    ) {
        "Query-rooted construction demand must use a root OER occurrence"
    }
    require(queryOccurrence.root !== objectOccurrence.root) {
        "Resolver Query demand must not reuse the containing operation root"
    }
    if (operation.world.usePrecomputedConstructionDemand) {
        return closePrecomputedConstructionDemand(operation, objectOccurrence, queryOccurrence, initialDemand)
    }
    // `accumulatedDemand` will become all construction demand rooted at this OER pair.
    var accumulatedDemand = initialDemand

    // Unlike Resolution, these resolvers ground each key before expanding its fixed input.
    val expandedObjectResolverKeys = linkedSetOf<ObjectEngineResult.GroundKey>()
    val expandedQueryResolverKeys = linkedSetOf<ObjectEngineResult.GroundKey>()
    val expandedObjectCheckerKeyInclusions =
        linkedSetOf<Pair<ObjectEngineResult.GroundKey, InclusionCondition>>()
    val expandedQueryCheckerKeyInclusions =
        linkedSetOf<Pair<ObjectEngineResult.GroundKey, InclusionCondition>>()
    val boundObjectCheckerKeys = linkedSetOf<ObjectEngineResult.GroundKey>()
    val boundQueryCheckerKeys = linkedSetOf<ObjectEngineResult.GroundKey>()
    // Associated Query fragments demand fields, and schema validation excludes parent backedges
    // to Query, so only the object side can require a type check.
    var expandedObjectTypeChecker = false

    var demandNotClosed: Boolean
    do {
        // Assume optimistically that demand is closed. Discovering another resolver key on either
        // root adds its fixed input demand and requires another pass.
        demandNotClosed = false
        val groundedDemand =
            accumulatedDemand.groundWithLiftedParentDemand(
                operation = operation,
                objectType = objectOccurrence.target.type,
            )
        val newObjectResolverKeys =
            groundedDemand.objectRooted.newResolverKeys(
                operation = operation,
                expandedKeys = expandedObjectResolverKeys,
                requiresStandardResolution = ::requiresStandardResolution,
            )
        val newQueryResolverKeys =
            groundedDemand.queryRooted.newResolverKeys(
                operation = operation,
                expandedKeys = expandedQueryResolverKeys,
                requiresStandardResolution = { true },
            )
        val newObjectCheckerKeyInclusions =
            groundedDemand.objectRooted.newCheckerKeyInclusions(
                operation,
                expandedObjectCheckerKeyInclusions,
            )
        val newQueryCheckerKeyInclusions =
            groundedDemand.queryRooted.newCheckerKeyInclusions(
                operation,
                expandedQueryCheckerKeyInclusions,
            )
        val objectTypeCheckerInputs =
            groundedDemand.objectRooted.typeCheckerInputDemand(
                operation = operation,
                occurrence = objectOccurrence,
                alreadyExpanded = expandedObjectTypeChecker,
            )

        if (
            newObjectResolverKeys.isNotEmpty() ||
            newQueryResolverKeys.isNotEmpty() ||
            newObjectCheckerKeyInclusions.isNotEmpty() ||
            newQueryCheckerKeyInclusions.isNotEmpty() ||
            objectTypeCheckerInputs != null
        ) {
            demandNotClosed = true
            newObjectResolverKeys.bindResolverVariables(
                operation,
                objectOccurrence.root,
                objectOccurrence.path,
            )
            newQueryResolverKeys.bindResolverVariables(
                operation,
                queryOccurrence.root,
                queryOccurrence.path,
            )

            val objectResolverInputs =
                newObjectResolverKeys.resolverInputDemand(operation, objectOccurrence)
            val queryResolverInputs =
                newQueryResolverKeys.resolverInputDemand(operation, queryOccurrence)
            val queryInputSelections =
                objectResolverInputs.queryFragment +
                    queryResolverInputs.objectFragment +
                    queryResolverInputs.queryFragment
            val objectCheckerInputs =
                newObjectCheckerKeyInclusions.checkerInputDemand(
                    operation,
                    objectOccurrence,
                    boundObjectCheckerKeys,
                )
            val queryCheckerInputs =
                newQueryCheckerKeyInclusions.checkerInputDemand(
                    operation,
                    queryOccurrence,
                    boundQueryCheckerKeys,
                )
            accumulatedDemand =
                groundedDemand +
                OrchestrationConstructionDemand(
                    objectRooted =
                        Demand(
                            checked = objectResolverInputs.objectFragment,
                            unchecked =
                                objectCheckerInputs.objectFragment +
                                    (objectTypeCheckerInputs?.objectFragment ?: selectionForestOf()),
                            typeCheckDemanded = false,
                        ),
                    queryRooted =
                        Demand(
                            checked = queryInputSelections,
                            unchecked =
                                objectCheckerInputs.queryFragment +
                                    queryCheckerInputs.objectFragment +
                                    queryCheckerInputs.queryFragment +
                                    (objectTypeCheckerInputs?.queryFragment ?: selectionForestOf()),
                            typeCheckDemanded = false,
                        ),
                )
            expandedObjectResolverKeys += newObjectResolverKeys
            expandedQueryResolverKeys += newQueryResolverKeys
            if (objectTypeCheckerInputs != null) expandedObjectTypeChecker = true
        }
    } while (demandNotClosed)

    return accumulatedDemand.groundWithLiftedParentDemand(
        operation = operation,
        objectType = objectOccurrence.target.type,
    )
}

private fun Demand<ObjectSelectionForest>.typeCheckerInputDemand(
    operation: SharedOperationContext<*>,
    occurrence: OEROccurrence,
    alreadyExpanded: Boolean,
): ResolverInputConstructionDemand? {
    if (alreadyExpanded || !typeCheckDemanded) return null
    val checker =
        operation.world.resolverRegistry.typeChecker(occurrence.target.type)?.takeIf { it.isApplicable(occurrence.root, occurrence.path, executionContext = null) }
            ?: return null
    require(checker.variables.isEmpty()) {
        "Grounded type checker ${checker.target.type.name} cannot declare variables"
    }
    val fragments = checker.instantiateFragmentsAt(occurrence.root, occurrence.path)
    return ResolverInputConstructionDemand(
        objectFragment = fragments.objectFragment.constructionSelections,
        queryFragment = fragments.queryFragment.constructionSelections,
    )
}

internal fun OrchestrationConstructionDemand<SelectionForest>.groundWithLiftedParentDemand(
    operation: SharedOperationContext<*>,
    objectType: ViaductSchema.Object,
): OrchestrationConstructionDemand<ObjectSelectionForest> {
    val objectWithParentDemand =
        objectRooted + objectRooted.liftParentConstructionDemand(operation.world, engineExecutionContext = null)
    val queryWithParentDemand =
        queryRooted + queryRooted.liftParentConstructionDemand(operation.world, engineExecutionContext = null)
    return OrchestrationConstructionDemand(
        objectRooted = objectWithParentDemand.applicableGroundSelections(operation, objectType),
        queryRooted =
            queryWithParentDemand.applicableGroundSelections(
                operation,
                operation.world.schema.requireQueryTypeDef(),
            ),
    )
}

private fun Demand<ObjectSelectionForest>.newResolverKeys(
    operation: SharedOperationContext<*>,
    expandedKeys: Set<ObjectEngineResult.GroundKey>,
    requiresStandardResolution: (ObjectEngineResult.GroundKey) -> Boolean,
): Set<ObjectEngineResult.GroundKey> =
    values
        .merge(checked.type)
        .groundKeys()
        .filterTo(linkedSetOf()) { key ->
            key !in expandedKeys &&
                !key.arguments.argumentsContainErrorValue() &&
                key.field in operation.world.resolverRegistry &&
                requiresStandardResolution(key)
        }

private fun Demand<ObjectSelectionForest>.newCheckerKeyInclusions(
    operation: SharedOperationContext<*>,
    expanded: MutableSet<Pair<ObjectEngineResult.GroundKey, InclusionCondition>>,
): List<Pair<ObjectEngineResult.GroundKey, InclusionCondition>> =
    checked.byGroundKey().mapNotNull { (key, selection) ->
        if (
            key.arguments.argumentsContainErrorValue() ||
            operation.world.resolverRegistry.fieldChecker(key.field) == null
        ) {
            null
        } else {
            (key to selection.inclusionCondition).takeIf(expanded::add)
        }
    }

private fun List<Pair<ObjectEngineResult.GroundKey, InclusionCondition>>.checkerInputDemand(
    operation: SharedOperationContext<*>,
    occurrence: OEROccurrence,
    boundKeys: MutableSet<ObjectEngineResult.GroundKey>,
): ResolverInputConstructionDemand {
    var objectFragment: SelectionForest = selectionForestOf()
    var queryFragment: SelectionForest = selectionForestOf()
    forEach { (key, inclusion) ->
        val fragments =
            requireNotNull(operation.world.resolverRegistry.fieldChecker(key.field))
                .instantiateFragmentsAt(occurrence.root, occurrence.coordinate(key))
        if (boundKeys.add(key)) {
            fragments.bindFromArguments(
                operation,
                key.arguments as Arguments.Resolved,
            )
        }
        objectFragment += fragments.objectFragment.constructionSelections.guardedBy(inclusion)
        queryFragment += fragments.queryFragment.constructionSelections.guardedBy(inclusion)
    }
    return ResolverInputConstructionDemand(objectFragment, queryFragment)
}

private fun Set<ObjectEngineResult.GroundKey>.resolverInputDemand(
    operation: SharedOperationContext<*>,
    occurrence: OEROccurrence,
): ResolverInputConstructionDemand {
    var objectFragment: SelectionForest = selectionForestOf()
    var queryFragment: SelectionForest = selectionForestOf()
    forEach { key ->
        val fragments =
            operation.world.resolverRegistry
                .resolver(key.field)
                .declaredDependencies.instantiateFragmentsAt(occurrence.root, occurrence.coordinate(key))
        objectFragment += fragments.objectFragment.constructionSelections
        queryFragment += fragments.queryFragment.constructionSelections
    }
    return ResolverInputConstructionDemand(objectFragment, queryFragment)
}
