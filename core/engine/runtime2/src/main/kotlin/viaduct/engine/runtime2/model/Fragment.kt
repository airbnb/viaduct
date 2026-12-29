package viaduct.engine.runtime2.model

import viaduct.graphql.schema.ViaductSchema

/**
 * A nominal type and unnormalized nested selections interpreted as one selection requirement.
 *
 * ### Invariant: fragment-selection-context
 *
 * [materializeSelections] are the response-key-preserving flattened field occurrences of a
 * post-validation selection set interpreted with [nominalType]. [subselections] is their ordinary
 * construction view, prepared by [SelectionForestFactory].
 *
 * ### Invariant: fragment-well-foundedness
 *
 * A fragment and its [materializeSelections] form a finite, well-founded value. The selections may
 * be empty.
 *
 * Source field-resolver definitions use fragments while registry preparation preserves source
 * guards and occurrence shape. Canonical registry assembly specializes the root to its concrete
 * resolver owner and exposes the result as an [ObjectSelectionForest].
 */
sealed interface Fragment {
    /** The nominal type carried by this fragment. */
    val nominalType: ViaductSchema.CompositeTypeDef

    /** The response-key-preserving selections nested within this fragment. */
    val materializeSelections: MaterializeSelectionForest

    /** The ordinary construction view of [materializeSelections]. */
    val subselections: SelectionForest

    companion object {
        /** Prepares the construction view with [selectionForestFactory] on first use. */
        fun of(
            nominalType: ViaductSchema.CompositeTypeDef,
            materializeSelections: MaterializeSelectionForest,
            selectionForestFactory: SelectionForestFactory,
        ): Fragment = FragmentImpl(nominalType, materializeSelections, lazy { selectionForestFactory.constructionSelections(materializeSelections) })

        /** Uses the already-created [subselections] as the construction view. */
        fun of(
            nominalType: ViaductSchema.CompositeTypeDef,
            subselections: SelectionForest,
        ): Fragment =
            FragmentImpl(
                nominalType,
                subselections.toCanonicalMaterializeSelectionForest(),
                lazyOf(subselections),
            )
    }
}

private class FragmentImpl(
    override val nominalType: ViaductSchema.CompositeTypeDef,
    override val materializeSelections: MaterializeSelectionForest,
    constructionView: Lazy<SelectionForest>,
) : Fragment {
    override val subselections: SelectionForest by constructionView
}

/** Constructs an empty requirement that GraphQL fragment text cannot express. */
fun ViaductSchema.emptyFragmentOf(typeName: String): Fragment =
    Fragment.of(
        nominalType = requireType(typeName) as ViaductSchema.CompositeTypeDef,
        subselections = selectionForestOf(),
    )
