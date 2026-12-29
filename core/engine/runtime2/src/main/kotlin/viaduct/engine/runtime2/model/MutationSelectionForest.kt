package viaduct.engine.runtime2.model

import java.util.Collections
import viaduct.graphql.schema.ViaductSchema

/**
 * Ordered demand on the Mutation root or a mutation namespace object.
 *
 * Members are collected by response key at their first included occurrence and execute in that order.
 * Every member belongs to [type] and is unconditional: excluded occurrences are filtered out before
 * construction. Distinct aliases remain distinct invocations even when their keys are equal.
 *
 * Forest and member equality are undefined.
 */
sealed interface MutationSelectionForest : OperationSelections {
    val type: ViaductSchema.Object

    /** Returns members in their stipulated execution order. */
    fun orderedSelections(): List<MutationSelection>

    companion object {
        fun of(
            schema: ViaductSchema,
            type: ViaductSchema.Object,
            selections: Iterable<MutationSelection>,
        ): MutationSelectionForest {
            require(type in schema.mutationNamespaceTypes()) { "${type.name} is not a mutation namespace type" }
            // Java callers can write through a read-only Kotlin List, which would change which effects run.
            val members = Collections.unmodifiableList(selections.toList())
            SelectionForest.requireSupportedSize(members.size)
            require(members.all { it.key.field.containingDef == type }) { "Mutation selections must belong to ${type.name}" }
            require(members.map { it.responseKey }.toSet().size == members.size) { "Mutation response keys must be unique" }
            return MutationSelectionForestImpl(type, members)
        }
    }
}

/** Namespace edges are structural, rather than tenant resolver applications. */
fun ViaductSchema.ObjectField.isMutationNamespaceField(): Boolean =
    !hasAppliedDirective("resolver") &&
        (type.baseTypeDef as? ViaductSchema.Object)?.hasAppliedDirective("namespaceType") == true &&
        type.unwrapList() == null

/** The mutation root and namespace types reachable before crossing an active field. */
fun ViaductSchema.mutationNamespaceTypes(): Set<ViaductSchema.Object> {
    val result = linkedSetOf<ViaductSchema.Object>()

    fun visit(type: ViaductSchema.Object) {
        if (!result.add(type)) return
        type.fields.filter { it.isMutationNamespaceField() }.forEach { visit(it.type.baseTypeDef as ViaductSchema.Object) }
    }
    mutationTypeDef?.let(::visit)
    return result
}

private class MutationSelectionForestImpl(
    override val type: ViaductSchema.Object,
    private val members: List<MutationSelection>,
) : MutationSelectionForest {
    override fun orderedSelections(): List<MutationSelection> = members
}

/** One response-key-preserving member of a [MutationSelectionForest]. */
sealed interface MutationSelection {
    val responseKey: String

    /** The alias-free grounded field coordinate, which members with distinct response keys may share. */
    val key: ObjectEngineResult.GroundKey

    /** A structural namespace field, whose subselections continue the ordered traversal. */
    sealed interface Namespace : MutationSelection {
        val subselections: MutationSelectionForest

        companion object {
            fun of(
                responseKey: String,
                key: ObjectEngineResult.GroundKey,
                subselections: MutationSelectionForest,
            ): Namespace {
                requireResponseKey(responseKey)
                require(key.field.isMutationNamespaceField() && key.field.type.baseTypeDef == subselections.type) {
                    "Mutation subselections must follow a namespace field"
                }
                return MutationNamespaceSelectionImpl(responseKey, key, subselections)
            }
        }
    }

    /** An active mutation field, whose subselections are ordinary demand on the payload it returns. */
    sealed interface Field : MutationSelection {
        val subselections: SelectionForest

        companion object {
            fun of(
                responseKey: String,
                key: ObjectEngineResult.GroundKey,
                subselections: SelectionForest,
            ): Field {
                requireResponseKey(responseKey)
                require(!key.field.isMutationNamespaceField()) { "Mutation namespace fields require mutation subselections" }
                require(key.field.type.baseTypeDef is ViaductSchema.CompositeTypeDef || subselections.isEmpty()) {
                    "Leaf mutation selections cannot have subselections"
                }
                return MutationFieldSelectionImpl(responseKey, key, subselections)
            }
        }
    }
}

private fun requireResponseKey(responseKey: String) {
    require(responseKey.isNotEmpty()) { "Mutation response keys must be nonempty" }
}

private class MutationNamespaceSelectionImpl(
    override val responseKey: String,
    override val key: ObjectEngineResult.GroundKey,
    override val subselections: MutationSelectionForest,
) : MutationSelection.Namespace

private class MutationFieldSelectionImpl(
    override val responseKey: String,
    override val key: ObjectEngineResult.GroundKey,
    override val subselections: SelectionForest,
) : MutationSelection.Field
