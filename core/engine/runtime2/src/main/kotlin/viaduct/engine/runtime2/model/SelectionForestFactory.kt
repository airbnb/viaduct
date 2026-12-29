package viaduct.engine.runtime2.model

import viaduct.graphql.schema.ViaductSchema

/**
 * Creates the construction selections and forests prepared for one reasoning world.
 *
 * One instance belongs to each engine2 world. Registry preparation, operation decoding, and nested
 * execution share it, including for selections and forests created while preparation merges, guards,
 * or partitions existing demand. Algorithms that also run during execution accept an optional factory:
 * preparation supplies the world's instance, and execution omits it.
 *
 * Schema-only parsing has no world and uses its own instance. A factory holds no state, so it is safe
 * for concurrent operations. Its results retain the identity rules of [Selection] and [SelectionForest]:
 * every occurrence is preserved, and results are never compared or shared.
 */
class SelectionForestFactory {
    /**
     * Returns the ordinary construction view of [selections], recursively erasing response keys and
     * other source-only metadata.
     *
     * Source occurrences, canonical keys, applicability guards, and nested construction selections are
     * preserved. [selections] retains the view prepared by its latest factory, so named fragments that
     * share a child forest also share that child's view instead of expanding it once per path.
     */
    fun constructionSelections(selections: MaterializeSelectionForest): SelectionForest =
        selections.retainedConstructionView(this) { occurrences ->
            adoptSelections(
                occurrences.map { selection ->
                    selectionOf(
                        key = selection.key,
                        possibleTypes = selection.possibleTypes,
                        subselections = constructionSelections(selection.subselections),
                        inclusionCondition = selection.inclusionCondition,
                    )
                },
            )
        }

    /**
     * Creates a selection from components satisfying [Selection]'s invariants without rechecking them.
     * The result will conform to invariants of [Selection], which implies if [key] is an
     * [ObjectKey][ObjectEngineResult.ObjectKey] then the result will implement [ObjectSelection].
     */
    fun selectionOf(
        key: ObjectEngineResult.Key,
        possibleTypes: Set<ViaductSchema.Object>,
        subselections: SelectionForest,
        inclusionCondition: InclusionCondition = InclusionCondition.Always,
    ): Selection = Selection.of(key, possibleTypes, subselections, inclusionCondition)

    /** Creates the precise selection category for a concrete-object field key. */
    fun selectionOf(
        key: ObjectEngineResult.ObjectKey,
        possibleTypes: Set<ViaductSchema.Object>,
        subselections: SelectionForest,
        inclusionCondition: InclusionCondition = InclusionCondition.Always,
    ): ObjectSelection = ObjectSelection.of(key, possibleTypes, subselections, inclusionCondition)

    /** Creates a forest containing every supplied occurrence. */
    fun selectionForestOf(selections: Iterable<Selection>): SelectionForest = selections.toSelectionForest()

    /** Creates a normalized forest after checking [ObjectSelectionForest]'s invariant. */
    fun objectSelectionForestOf(
        type: ViaductSchema.Object,
        selections: Iterable<ObjectSelection>,
    ): ObjectSelectionForest = ObjectSelectionForest.of(type, selections)

    /** Creates a forest that takes ownership of [selections]; the caller must not modify the list afterward. */
    internal fun adoptSelections(selections: List<Selection>): SelectionForest = ordinarySelectionForest(selections)

    /** Creates a forest from a completed merge, whose keys and applicability are already normalized. */
    internal fun adoptMergedSelections(
        type: ViaductSchema.Object,
        selectionsByKey: Map<ObjectEngineResult.ObjectKey, ObjectSelection>,
    ): ObjectSelectionForest = mergedSelectionForest(type, selectionsByKey)

    /** Creates a forest over two nonempty forests without copying their occurrences. */
    internal fun concatenate(
        left: SelectionForest,
        right: SelectionForest,
    ): SelectionForest = concatenatedSelectionForest(left, right)
}
