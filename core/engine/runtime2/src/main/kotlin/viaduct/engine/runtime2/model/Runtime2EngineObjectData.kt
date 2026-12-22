package viaduct.engine.runtime2.model

import graphql.schema.GraphQLObjectType
import kotlinx.coroutines.CancellationException
import viaduct.apiannotations.InternalApi
import viaduct.engine.api.EngineObjectData
import viaduct.errors.DataFailureException
import viaduct.errors.PassthroughException
import viaduct.errors.TenantException
import viaduct.errors.UnsetFieldException
import viaduct.errors.handleAccessorErrors
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.graphqljava.gjDef
import viaduct.utils.collections.HMap

/**
 * One construction-time EOD entry whose selection may be a field name or response alias.
 *
 * The constructed EOD retains the canonical field so aliases and opaque scalar values can be
 * validated without inferring a schema type from their JVM representation.
 */
sealed interface EngineObjectDataEntry {
    val selection: String
    val field: ViaductSchema.ObjectField
    val value: ResolverOutputData?

    companion object {
        fun of(
            selection: String,
            field: ViaductSchema.ObjectField,
            value: ResolverOutputData?,
        ): EngineObjectDataEntry = EngineObjectDataEntryImpl(selection, field, value)
    }
}

/**
 * Constructs a passive object whose selections are canonical argumentless field names.
 *
 * Callers supply values conforming to their fields' output types; construction does not recheck conformance.
 *
 * @param additionalContextForResolver Reserved for Airbnb internal API compatibility; all other callers must leave it null.
 */
fun engineObjectDataOf(
    schemaType: ViaductSchema.Object,
    fields: Map<String, ResolverOutputData?> = emptyMap(),
    additionalContextForResolver: Any? = null,
): EngineObjectData.Sync =
    engineObjectDataOf(
        schemaType = schemaType,
        fields =
            fields.map { (name, value) ->
                val field = schemaType.field(name)
                require(field is ViaductSchema.ObjectField) {
                    "${schemaType.name} has no canonical object field named $name"
                }
                require(field.args.isEmpty()) {
                    "Passive object field ${schemaType.name}/$name must be argumentless"
                }
                EngineObjectDataEntry.of(name, field, value)
            },
        additionalContextForResolver = additionalContextForResolver,
    )

/**
 * Constructs a partial synchronous EOD from schema-associated selection values.
 *
 * Callers supply values conforming to their associated fields' output types without another conformance check.
 * [schemaType] supplies runtime2's canonical lowered definition and the associated Engine API witness.
 * Source-backed objects expose the exact retained source GraphQL-Java object.
 *
 * @param additionalContextForResolver Reserved for Airbnb internal API compatibility; all other callers must leave it null.
 */
fun engineObjectDataOf(
    schemaType: ViaductSchema.Object,
    fields: Iterable<EngineObjectDataEntry>,
    additionalContextForResolver: Any? = null,
): EngineObjectData.Sync = constructEngineObjectData(schemaType, fields, additionalContextForResolver)

/**
 * Constructs tenant-visible resolver input from conforming canonical values without rechecking conformance.
 *
 * @param conditionallyExcludedSelections Response keys `@skip`/`@include` dropped; these are present and read as null without a stored value.
 */
fun materializedEngineObjectDataOf(
    schemaType: ViaductSchema.Object,
    fields: Iterable<EngineObjectDataEntry>,
    conditionallyExcludedSelections: Set<String> = emptySet(),
): EngineObjectData.Sync = constructEngineObjectData(schemaType, fields, conditionallyExcludedSelections = conditionallyExcludedSelections)

private fun constructEngineObjectData(
    schemaType: ViaductSchema.Object,
    fields: Iterable<EngineObjectDataEntry>,
    additionalContextForResolver: Any? = null,
    conditionallyExcludedSelections: Set<String> = emptySet(),
): EngineObjectData.Sync {
    val size = (fields as? Collection<*>)?.size ?: 0
    val values = LinkedHashMap<String, ResolverOutputData?>(size)
    val selectionFields = LinkedHashMap<String, ViaductSchema.ObjectField>(size)
    fields.forEach { entry ->
        require(entry.field.containingDef == schemaType) {
            "${schemaType.name} cannot contain output field " +
                "${entry.field.containingDef.name}/${entry.field.name}"
        }
        require(selectionFields.put(entry.selection, entry.field) == null) {
            "Object ${schemaType.name} contains duplicate string selections"
        }
        values[entry.selection] = entry.value
    }
    return Runtime2EngineObjectDataImpl(
        type = schemaType.engineObjectDataType,
        schemaType = schemaType,
        values = values,
        additionalContextForResolver = additionalContextForResolver,
        selectionFields = selectionFields,
        conditionallyExcludedSelections = conditionallyExcludedSelections,
    )
}

internal val runtime2EngineObjectDataTypeKey =
    HMap.Key.of<GraphQLObjectType>("Runtime2EngineObjectDataType")

private val ViaductSchema.Object.engineObjectDataType: GraphQLObjectType
    get() =
        if (runtime2EngineObjectDataTypeKey in holder) {
            holder[runtime2EngineObjectDataTypeKey]
        } else {
            gjDef
        }

/**
 * The canonical runtime2 schema type retained by this runtime2-owned EOD.
 *
 * Reads without a schema are available only for Runtime2-owned objects.
 */
val EngineObjectData.Sync.schemaType: ViaductSchema.Object
    get() =
        requireNotNull(runtime2SchemaTypeOrNull) {
            "Engine object data for ${type.name} is not owned by runtime2"
        }

/** Opaque parent context reserved for Airbnb internal API compatibility; unrelated resolver code must not use it. */
val EngineObjectData.Sync.additionalContextForResolver: Any?
    get() = (this as? Runtime2EngineObjectData)?.additionalContextForResolver

internal val EngineObjectData.Sync.runtime2SchemaTypeOrNull: ViaductSchema.Object?
    get() = (this as? Runtime2EngineObjectData)?.schemaType

/** Resolves a compliant object's concrete type in the active canonical schema. */
fun EngineObjectData.Sync.schemaType(schema: ViaductSchema): ViaductSchema.Object = schemaTypeOrNull(schema) ?: throw IllegalArgumentException("Resolver output type ${type.name} is not an object")

internal fun EngineObjectData.Sync.schemaTypeOrNull(schema: ViaductSchema): ViaductSchema.Object? = runtime2SchemaTypeOrNull ?: schema.types[type.name] as? ViaductSchema.Object

/** Resolves a compliant object's concrete type within a declared composite output type. */
internal fun EngineObjectData.Sync.schemaType(declaredType: ViaductSchema.CompositeTypeDef): ViaductSchema.Object =
    runtime2SchemaTypeOrNull ?: run {
        declaredType.possibleObjectTypes.singleOrNull { it.name == type.name }
            ?: throw IllegalArgumentException("Resolver output type ${type.name} is not valid for ${declaredType.name}")
    }

/** Reads raw Runtime2 storage or error-free external resolver output through its synchronous getter. */
fun EngineObjectData.Sync.outputValue(selection: String): ResolverOutputData? {
    return when (this) {
        is Runtime2EngineObjectData -> outputValue(selection)
        else -> get(selection)
    }
}

/** Whether this object stores a value for [selection]; a conditionally excluded selection is present without one. */
internal fun EngineObjectData.Sync.hasOutputValue(selection: String): Boolean =
    when (this) {
        is Runtime2EngineObjectData -> hasOutputValue(selection)
        // The presence check keeps an absent selection from paying for an overlay's selection union.
        else -> isPresent(selection) && selection in getSelections()
    }

private data class EngineObjectDataEntryImpl(
    override val selection: String,
    override val field: ViaductSchema.ObjectField,
    override val value: ResolverOutputData?,
) : EngineObjectDataEntry

internal interface Runtime2EngineObjectData : EngineObjectData.Sync {
    val schemaType: ViaductSchema.Object

    /** Reserved for Airbnb internal API compatibility; unrelated code must not populate or consume this context. */
    val additionalContextForResolver: Any?
    val selectionFields: Map<String, ViaductSchema.ObjectField>

    fun outputValue(selection: String): ResolverOutputData?

    fun hasOutputValue(selection: String): Boolean
}

@OptIn(InternalApi::class)
internal open class EngineErrorDataReadException private constructor(
    val errorData: EngineErrorData,
) : RuntimeException(errorData.cause) {
    companion object {
        fun of(errorData: EngineErrorData): EngineErrorDataReadException =
            when (errorData.cause) {
                is PassthroughException, is TenantException, is DataFailureException, is CancellationException -> Attributed(errorData)
                else -> EngineErrorDataReadException(errorData)
            }
    }

    private class Attributed(errorData: EngineErrorData) : EngineErrorDataReadException(errorData), PassthroughException
}

@OptIn(InternalApi::class)
private class Runtime2EngineObjectDataImpl(
    override val type: GraphQLObjectType,
    override val schemaType: ViaductSchema.Object,
    private val values: Map<String, ResolverOutputData?>,
    override val additionalContextForResolver: Any?,
    override val selectionFields: Map<String, ViaductSchema.ObjectField>,
    private val conditionallyExcludedSelections: Set<String>,
) : Runtime2EngineObjectData {
    override suspend fun fetch(selection: String): Any? = handleAccessorErrors("${type.name}.$selection") { get(selection) }

    override suspend fun fetchOrNull(selection: String): Any? = handleAccessorErrors("${type.name}.$selection") { getOrNull(selection) }

    override suspend fun fetchSelections(): Iterable<String> = getSelections()

    override fun get(selection: String): Any? {
        // Raw reads and enumeration stay absent so a reused input never makes a dropped selection source-owned.
        if (selection in conditionallyExcludedSelections) return null
        val value = outputValue(selection)
        value.firstErrorDataOrNull()?.let { errorData ->
            throw EngineErrorDataReadException.of(errorData)
        }
        return value
    }

    override fun outputValue(selection: String): ResolverOutputData? {
        if (!hasOutputValue(selection)) {
            throw UnsetFieldException(
                selection,
                type,
                "The selection is absent from runtime2's partial object data",
            )
        }
        return values[selection]
    }

    override fun hasOutputValue(selection: String): Boolean = selection in values

    override fun getOrNull(selection: String): Any? = if (isPresent(selection)) get(selection) else null

    override fun isPresent(selection: String): Boolean = selection in values || selection in conditionallyExcludedSelections

    override fun getSelections(): Iterable<String> = values.keys

    override fun toString(): String = "type=${type.name} values=$values"
}

private fun ResolverOutputData?.firstErrorDataOrNull(): EngineErrorData? =
    when (this) {
        is EngineErrorData -> this
        is List<*> -> firstNotNullOfOrNull { value -> value.firstErrorDataOrNull() }
        else -> null
    }
