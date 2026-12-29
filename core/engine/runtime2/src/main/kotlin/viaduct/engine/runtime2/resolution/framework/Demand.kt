package viaduct.engine.runtime2.resolution.framework

import viaduct.apiannotations.InternalApi
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.concatenatedWith
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.graphql.schema.ViaductSchema

/**
 * Construction demand distinguished by whether consuming each selected value enforces checks.
 *
 * [checked] and [unchecked] classify fields inside the OER at the root of this demand.
 * [typeCheckDemanded] instead summarizes checked demand on that root OER itself. For a descended
 * OER, it is true exactly when at least one checked field occurrence demands the OER as an
 * object-valued base result; an ordinary checked resolution root is the corresponding entry-case
 * demand. A checked parent field therefore demands the reached OER's type check, while checked
 * fields added inside an OER during closure do not.
 *
 * This distinction means [typeCheckDemanded] cannot be derived from whether [checked] is empty.
 * Descending through a field establishes the bit from that field's checked provenance, combining
 * demands joins it with logical OR, and local demand closure preserves it.
 */
@InternalApi
class Demand<out S : SelectionForest>(
    val checked: S,
    val unchecked: S,
    /** Whether the concrete OER at the root of this demand must produce a type-check result. */
    val typeCheckDemanded: Boolean,
    /** Runtime provenance of checked incoming edges, independent of local field activation. */
    val typeCheckCondition: InclusionCondition = if (typeCheckDemanded) InclusionCondition.Always else InclusionCondition.Never,
    /** The world's factory when preparation creates this demand; execution omits it. */
    selectionForestFactory: SelectionForestFactory? = null,
) {
    /** All values that must be constructed, independent of how their consumers read them. */
    val values: SelectionForest = checked.concatenatedWith(unchecked, selectionForestFactory)

    companion object {
        /** No field or root-occurrence demand; the identity element for [plus]. */
        val EMPTY: Demand<SelectionForest> =
            Demand(
                checked = selectionForestOf(),
                unchecked = selectionForestOf(),
                typeCheckDemanded = false,
            )

        /** Ordinary checked demand requires the rooted occurrence's type-check result. */
        fun checked(
            selections: SelectionForest,
            typeCheckDemanded: Boolean = true,
        ): Demand<SelectionForest> =
            Demand(
                checked = selections,
                unchecked = selectionForestOf(),
                typeCheckDemanded = typeCheckDemanded,
            )

        /** Raw demand neither enforces field checks nor requires the rooted occurrence's type check. */
        fun unchecked(selections: SelectionForest): Demand<SelectionForest> =
            Demand(
                checked = selectionForestOf(),
                unchecked = selections,
                typeCheckDemanded = false,
            )
    }
}

/** Adds checked and unchecked demand independently. */
internal operator fun Demand<SelectionForest>.plus(other: Demand<SelectionForest>): Demand<SelectionForest> =
    if (this === Demand.EMPTY) {
        other
    } else if (other === Demand.EMPTY) {
        this
    } else {
        Demand(
            checked = checked + other.checked,
            unchecked = unchecked + other.unchecked,
            typeCheckDemanded = typeCheckDemanded || other.typeCheckDemanded,
            typeCheckCondition = typeCheckCondition.or(other.typeCheckCondition),
        )
    }

/** Applies the same inclusion guard without losing demand provenance. */
internal fun Demand<SelectionForest>.guardedBy(
    condition: InclusionCondition,
    selectionForestFactory: SelectionForestFactory? = null,
): Demand<SelectionForest> =
    if (condition === InclusionCondition.Always) {
        this
    } else {
        Demand(
            checked = checked.guardedBy(condition, selectionForestFactory),
            unchecked = unchecked.guardedBy(condition, selectionForestFactory),
            typeCheckDemanded = typeCheckDemanded,
            typeCheckCondition = typeCheckCondition.and(condition),
            selectionForestFactory = selectionForestFactory,
        )
    }

/** Normalizes each demand component independently for one concrete object type. */
internal fun Demand<SelectionForest>.merge(type: ViaductSchema.Object): Demand<ObjectSelectionForest> =
    Demand(
        checked = checked.merge(type),
        unchecked = unchecked.merge(type),
        typeCheckDemanded = typeCheckDemanded,
        typeCheckCondition = typeCheckCondition,
    )

/** Descendant provenance travels through value publication, including lists and references. */
internal fun Demand<ObjectSelectionForest>.descendants(key: ObjectEngineResult.ObjectKey): Demand<SelectionForest> =
    Demand(
        checked = checked.byKey()[key]?.subselections ?: selectionForestOf(),
        unchecked = unchecked.byKey()[key]?.subselections ?: selectionForestOf(),
        typeCheckDemanded = key in checked.byKey(),
        typeCheckCondition = checked.byKey()[key]?.inclusionCondition ?: InclusionCondition.Never,
    )
