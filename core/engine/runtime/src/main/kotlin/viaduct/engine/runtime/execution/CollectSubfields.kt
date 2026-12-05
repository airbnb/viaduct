package viaduct.engine.runtime.execution

import graphql.execution.CoercedVariables
import graphql.language.Directive
import graphql.schema.GraphQLObjectType
import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.api.EngineSchema
import viaduct.engine.runtime.execution.QueryPlan.Fragments

/**
 * Spec section 6.3.2, CollectSubfields.
 * Collect subfields in each parent's defer context, union occurrences by response key,
 * and return new defer usages.
 *
 * For example, when collecting the selection set under `user`:
 *
 * ```graphql
 * {
 *   user {
 *     id
 *   }
 *   ... @defer(label: "A") {
 *     user {
 *       name
 *       ... @defer(label: "B") {
 *         bio
 *       }
 *     }
 *   }
 * }
 * ```
 *
 * `id` has no defer context, `name` inherits defer A, and `bio` gets defer B with parent A.
 */
internal fun interface CollectSubfields {
    /**
     * Keeps the first enabled defer from any selection contributing to the same response object.
     * A plain occurrence must not hide an enabled defer in another occurrence of that field.
     */
    operator fun invoke(
        schema: EngineSchema,
        objectType: GraphQLObjectType,
        fields: List<FieldDetails>,
        variables: CoercedVariables,
        fragments: Fragments,
        fieldRssOriginFilteringKillSwitchEnabled: Boolean,
        incrementalExecutionEnabled: Boolean,
    ): CollectFields.Result

    companion object {
        val default: CollectSubfields = default(CollectFields.default)

        fun default(collectFields: CollectFields): CollectSubfields = DefaultCollectSubfields(collectFields)

        fun cached(underlying: CollectSubfields = default): CollectSubfields = CachedCollectSubfields(underlying)
    }
}

private class DefaultCollectSubfields(private val collectFields: CollectFields) : CollectSubfields {
    override fun invoke(
        schema: EngineSchema,
        objectType: GraphQLObjectType,
        fields: List<FieldDetails>,
        variables: CoercedVariables,
        fragments: Fragments,
        fieldRssOriginFilteringKillSwitchEnabled: Boolean,
        incrementalExecutionEnabled: Boolean,
    ): CollectFields.Result {
        val collectedFieldsMap = linkedMapOf<String, MutableSet<FieldDetails>>()
        val newDeferUsages = mutableListOf<DeferUsage>()
        var enabledDefer: Directive? = null
        for ((field, deferUsage) in fields) {
            val selectionSet = field.selectionSet ?: continue
            if (selectionSet.selections.isEmpty()) continue
            val result = collectFields(
                schema,
                selectionSet,
                variables,
                objectType,
                fragments,
                fieldRssOriginFilteringKillSwitchEnabled,
                incrementalExecutionEnabled,
                deferUsage,
            )
            // A fragment must be collected for each parent occurrence because it may inherit different defer contexts.
            // Each parent gets fresh visitation state, so user { ...F } user { ...F } can collect the same field twice.
            // Deduplicate equal field/defer-context pairs across those results, preserving encounter order;
            // occurrences in different defer contexts remain distinct.
            for ((responseName, subfields) in result.collectedFieldsMap) {
                collectedFieldsMap
                    .getOrPut(responseName) { linkedSetOf() }
                    .addAll(subfields.occurrences)
            }
            newDeferUsages.addAll(result.newDeferUsages)
            if (enabledDefer == null) enabledDefer = result.enabledDefer
        }
        return CollectFields.Result(
            collectedFieldsMap.mapValues { (_, fields) ->
                CollectedField(fields.toList(), schema.schema)
            },
            newDeferUsages,
            enabledDefer,
        )
    }
}

private class CachedCollectSubfields(private val underlying: CollectSubfields) : CollectSubfields {
    private val results = ConcurrentHashMap<Key, CollectFields.Result>()

    override fun invoke(
        schema: EngineSchema,
        objectType: GraphQLObjectType,
        fields: List<FieldDetails>,
        variables: CoercedVariables,
        fragments: Fragments,
        fieldRssOriginFilteringKillSwitchEnabled: Boolean,
        incrementalExecutionEnabled: Boolean,
    ): CollectFields.Result {
        val key = Key(
            schema,
            objectType,
            fields,
            variables,
            fragments,
            fieldRssOriginFilteringKillSwitchEnabled,
            incrementalExecutionEnabled,
        )
        return results.computeIfAbsent(key) {
            underlying(
                schema,
                objectType,
                fields,
                variables,
                fragments,
                fieldRssOriginFilteringKillSwitchEnabled,
                incrementalExecutionEnabled,
            )
        }
    }

    // Traversal reuses these inputs across list items. Identity avoids hashing field occurrences and variable values.
    private class Key(
        val schema: EngineSchema,
        val objectType: GraphQLObjectType,
        val fields: List<FieldDetails>,
        val variables: CoercedVariables,
        val fragments: Fragments,
        val fieldRssOriginFilteringKillSwitchEnabled: Boolean,
        val incrementalExecutionEnabled: Boolean,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Key &&
                schema === other.schema &&
                objectType === other.objectType &&
                fields === other.fields &&
                variables === other.variables &&
                fragments === other.fragments &&
                fieldRssOriginFilteringKillSwitchEnabled == other.fieldRssOriginFilteringKillSwitchEnabled &&
                incrementalExecutionEnabled == other.incrementalExecutionEnabled

        override fun hashCode(): Int {
            var hash = System.identityHashCode(schema)
            hash = 31 * hash + System.identityHashCode(objectType)
            hash = 31 * hash + System.identityHashCode(fields)
            hash = 31 * hash + System.identityHashCode(variables)
            hash = 31 * hash + System.identityHashCode(fragments)
            hash = 31 * hash + fieldRssOriginFilteringKillSwitchEnabled.hashCode()
            return 31 * hash + incrementalExecutionEnabled.hashCode()
        }
    }
}
