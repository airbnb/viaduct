package viaduct.engine.runtime2.propertytest

import viaduct.engine.runtime2.arbitrary.ResolverTestBatch

/** A feature a stored batch's schema or registry uses, so removing it from the engine names the batches to drop without replaying them. */
enum class StoredBatchFeature(
    val id: String,
    val uses: (ResolverTestBatch) -> Boolean,
) {
    ABSTRACT_TYPE_RESOLVER_FRAGMENTS("abstract-type-resolver-fragments", { it.registry.features.hasAbstractResolverFragment }),
    ABSTRACT_TYPES("abstract-types", { it.schema.features.hasInterfaces || it.schema.features.hasUnions }),
    LIST_OUTPUTS("list-outputs", { it.schema.features.hasOutputLists }),
    PARENT_READING_INPUTS("parent-reading-inputs", { it.registry.parentSelectingFragmentOwnerFields.isNotEmpty() || it.registry.parentReadingResolverInputOwnerFields.isNotEmpty() }),
    ;

    companion object {
        fun byId(id: String): StoredBatchFeature = requireNotNull(entries.singleOrNull { it.id == id }) { "Unknown stored batch feature $id; known features: ${entries.joinToString { it.id }}" }
    }
}

/** The IDs of the stored batches that use [feature], read from their shards. */
fun ResolverTestSuite.batchesUsing(feature: StoredBatchFeature): List<String> = batches.map(ResolverTestSuiteBatch::id).filter { batchId -> feature.uses(loadShard(batchId)) }
