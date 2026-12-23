package viaduct.engine.runtime2.model

import graphql.GraphQLContext
import graphql.execution.CoercedVariables
import graphql.schema.idl.ScalarInfo
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import viaduct.engine.api.EngineObjectData
import viaduct.graphql.Scalars
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.graphqljava.toGraphQLJavaValue

/**
 * A schema-directed scalar or enum payload shared by the input and output carriers. String
 * represents GraphQL String, ID, and enum values. BackingData admits arbitrary JVM payloads
 * only on output; membership in simple input data still requires the expected schema type.
 */
typealias EngineSimpleData = Any

/** A recursively validated list of nullable engine input values. */
typealias EngineInputListData = List<EngineInputData?>

/** A recursively validated input-object field map. */
typealias EngineInputObjectData = Map<String, EngineInputData?>

/**
 * Canonical engine input data for the expected schema type: input-compatible [EngineSimpleData],
 * [EngineInputListData], or [EngineInputObjectData]. Canonical means scalar values use the engine's
 * expected JVM representation, recursively through lists and input-object fields; for example,
 * Date uses `LocalDate` and DateTime uses `Instant`. External input forms must be converted to these
 * representations before model use. The expected schema type distinguishes JSON scalar containers
 * from input lists and objects.
 */
typealias EngineInputData = Any

/**
 * An optional, fully coerced semantic schema default.
 *
 * [Absent] means that no default is declared. [Present.value] may be null, denoting an explicit
 * GraphQL null; absence and explicit null are distinct. When attached to a field or argument,
 * [Present] is valid for its declaring [ViaductSchema.TypeExpr]. Default values use structural equality.
 */
sealed interface CoercedDefaultValue {
    data object Absent : CoercedDefaultValue

    sealed interface Present : CoercedDefaultValue {
        val value: EngineInputData?
    }

    companion object {
        fun of(value: EngineInputData?): Present = PresentCoercedDefaultValueImpl(value)
    }
}

private data class PresentCoercedDefaultValueImpl(
    override val value: EngineInputData?,
) : CoercedDefaultValue.Present

/**
 * A schema-directed scalar value, [EngineObjectData.Sync], or [EngineOutputListData].
 * JSON objects and arrays are scalar values; BackingData retains its opaque JVM value.
 *
 * String represents GraphQL String, ID, and enum values; the expected schema type disambiguates
 * them. [EngineErrorData] is additionally admitted to the broad output domain. This union is
 * equality-heterogeneous: equality is undefined until an operation narrows values to a homogeneous
 * subset such as input-compatible [EngineSimpleData].
 */
typealias EngineOutputData = Any

/** The structured outcome of asynchronously producing one resolver Query-fragment input. */
sealed interface EngineObjectOrErrorData {
    /** A successfully materialized Query-fragment object. */
    sealed interface Success : EngineObjectOrErrorData {
        val value: EngineObjectData.Sync
    }

    /** An error that prevented Query-fragment materialization. */
    sealed interface Error : EngineObjectOrErrorData {
        val error: EngineErrorData
    }

    companion object {
        fun of(value: EngineObjectData.Sync): Success = SuccessEngineObjectOrErrorDataImpl(value)

        fun of(error: EngineErrorData): Error = ErrorEngineObjectOrErrorDataImpl(error)
    }
}

private data class SuccessEngineObjectOrErrorDataImpl(
    override val value: EngineObjectData.Sync,
) : EngineObjectOrErrorData.Success

private data class ErrorEngineObjectOrErrorDataImpl(
    override val error: EngineErrorData,
) : EngineObjectOrErrorData.Error

/**
 * [EngineOutputData] or [RootFieldReferenceData], including Runtime2-created reference handles.
 *
 * This is the field-resolver codomain. A root-field reference is a symbolic resolver instruction
 * with grounded, variable-free arguments, not engine data supplied as resolver input. List and
 * object positions within resolver output may recursively contain [ResolverOutputData].
 * Object values may use any [EngineObjectData.Sync] implementation with materialized values
 * conforming recursively to this contract. Tenant resolver EODs must not contain field-error
 * markers, either [EngineErrorData] or exceptions, including within lists and nested objects;
 * getters must not throw to model field errors. Runtime2-owned objects use [outputValue] to
 * preserve internal error markers for algorithmic validation and future fine-grained tenant
 * errors. Other implementations are read through [EngineObjectData.Sync.get], which returns
 * successful stored values and nulls or throws [viaduct.errors.UnsetFieldException] for absence.
 */
typealias ResolverOutputData = Any

/** A recursively validated list of nullable engine output values. */
typealias EngineOutputListData = List<EngineOutputData?>

/**
 * The resolver-output error variant.
 *
 * This belongs only to the broad [EngineOutputData] domain. It is distinct from
 * [ErrorEngineResult] and argument-resolution failure. Instances use reference equality and will
 * carry complete causal and attributional metadata.
 */
sealed interface EngineErrorData {
    /** The executor failure represented by this error, when one crossed the adapter boundary. */
    val cause: Throwable?

    /** Whether a checked read created this error to deny access. */
    val isAccessDenial: Boolean

    companion object {
        /** Creates an output error with no metadata. */
        fun of(): EngineErrorData = EngineErrorDataImpl(null)

        /** Reuses a read failure's stored error; otherwise retains the exact [cause]. */
        fun of(cause: Throwable): EngineErrorData = (cause as? EngineErrorDataReadException)?.errorData ?: EngineErrorDataImpl(cause)
    }
}

private class EngineErrorDataImpl(
    override val cause: Throwable?,
    override val isAccessDenial: Boolean = false,
    val reported: AtomicBoolean = AtomicBoolean(),
) : EngineErrorData

/**
 * Creates the error for a checked read that [cause] denies. If [cause] is a read failure, the denial
 * keeps the stored error's cause and shares its report claim, so that failure is still reported once.
 */
internal fun accessDenialOf(cause: Throwable): EngineErrorData {
    val readError = (cause as? EngineErrorDataReadException)?.errorData as EngineErrorDataImpl? ?: return EngineErrorDataImpl(cause, isAccessDenial = true)
    return EngineErrorDataImpl(readError.cause, isAccessDenial = true, reported = readError.reported)
}

internal fun EngineErrorData.claimReport(): Boolean = (this as EngineErrorDataImpl).reported.compareAndSet(false, true)

/** Converts a simple engine result to production-compatible engine input data. */
fun EngineResult.toEngineSimpleData(expectedType: ViaductSchema.SimpleTypeDef): EngineSimpleData =
    toEngineOutputData(expectedType).let { value ->
        when (expectedType) {
            is ViaductSchema.Scalar -> value.toScalarInput(expectedType.name)
            else -> value
        }
    }

/** Recursively copies [value] as [EngineInputData] conforming to [expectedType]. */
internal fun toEngineInputData(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    value: EngineInputData?,
): EngineInputData? {
    if (value == null) {
        if (!expectedType.isNullable) throw ClassCastException()
        return null
    }

    val elementType = expectedType.unwrapList()
    return if (elementType == null) {
        toEngineNamedInputData(expectedType.baseTypeDef, value)
    } else {
        val elements = value.cast<EngineInputListData>()
        toEngineInputListData(expectedType, elements)
    }
}

/** Converts [value] to canonical [EngineSimpleData] conforming to [expectedType]. */
internal fun toEngineSimpleData(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.SimpleTypeDef>,
    value: EngineSimpleData?,
): EngineSimpleData? {
    if (value == null) {
        if (!expectedType.isNullable) throw ClassCastException()
        return null
    }
    if (expectedType.isList) throw ClassCastException()
    return toEngineSimpleData(expectedType.baseTypeDef, value)
}

/** Recursively copies [value] as canonical list data conforming to [expectedType]. */
fun toEngineInputListData(
    expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
    value: EngineInputListData,
): EngineInputListData {
    val elementType = expectedType.unwrapList() ?: throw ClassCastException()
    return value.map { element ->
        toEngineInputData(elementType, element)
    }
}

/** Recursively copies [value] as canonical input-object data conforming to [expectedType]. */
internal fun toEngineInputObjectData(
    expectedType: ViaductSchema.Input,
    value: EngineInputObjectData,
): EngineInputObjectData = toEngineInputFields(expectedType, value)

private fun toEngineNamedInputData(
    expectedType: ViaductSchema.InputTypeDef,
    value: EngineInputData,
): EngineInputData =
    when (expectedType) {
        is ViaductSchema.SimpleTypeDef -> toEngineSimpleData(expectedType, value)
        is ViaductSchema.Input -> {
            val fields = value as? Map<*, *> ?: throw ClassCastException()
            toEngineInputObjectData(expectedType, fields.toStringKeyedMap())
        }
        else -> error("Unsupported input type: ${expectedType.name}")
    }

private fun toEngineSimpleData(
    expectedType: ViaductSchema.SimpleTypeDef,
    value: EngineSimpleData,
): EngineSimpleData =
    when (expectedType) {
        is ViaductSchema.Scalar -> value.toScalarInput(expectedType.name)
        is ViaductSchema.Enum ->
            value.cast<String>().also {
                if (expectedType.value(it) == null) throw ClassCastException()
            }
        else -> error("Unsupported simple type: ${expectedType.name}")
    }

private inline fun <reified T> Any.cast(): T = this as? T ?: throw ClassCastException()

/** Converts simple resolver output to the result representation selected by [expectedType]. */
fun EngineOutputData.toEngineResult(expectedType: ViaductSchema.SimpleTypeDef): EngineResult =
    when (expectedType) {
        is ViaductSchema.Scalar ->
            when (expectedType.name) {
                "ID" -> IDEngineResult.of(cast())
                "JSON" -> JSONEngineResult.of(this)
                "BackingData" -> BackingDataEngineResult.of(this)
                else -> toScalarInput(expectedType.name)
            }
        is ViaductSchema.Enum -> expectedType.requireValue(cast())
        else -> error("Unsupported simple type: ${expectedType.name}")
    }

/** Converts a simple engine result to production-compatible resolver output. */
fun EngineResult.toEngineOutputData(expectedType: ViaductSchema.SimpleTypeDef): EngineOutputData =
    when (expectedType) {
        is ViaductSchema.Scalar -> {
            if (scalarResultTypeNameOrNull() != expectedType.name) throw ClassCastException()
            scalarResultValue()
        }
        is ViaductSchema.Enum -> {
            val value = cast<ViaductSchema.EnumValue>()
            if (value.containingDef != expectedType) throw ClassCastException()
            value.name
        }
        else -> error("Unsupported simple type: ${expectedType.name}")
    }

private fun toEngineInputFields(
    expectedType: ViaductSchema.Input,
    fields: EngineInputObjectData,
): EngineInputObjectData {
    val supplied =
        fields.mapValues { (name, value) ->
            val field = expectedType.field(name) ?: throw ClassCastException()
            toEngineInputData(field.inputType, value)
        }

    return buildMap {
        expectedType.fields.forEach { field ->
            val defaultValue = field.coercedDefaultValue()
            if (defaultValue is CoercedDefaultValue.Present) {
                put(field.name, defaultValue.value)
            }
        }
        putAll(supplied)
        if (!keys.containsAll(expectedType.requiredFieldNames())) throw ClassCastException()
    }
}

internal fun ViaductSchema.Input.requiredFieldNames(): Set<String> =
    fields
        .filterTo(linkedSetOf()) { field ->
            !field.type.isNullable && !field.hasDefault
        }.mapTo(linkedSetOf(), ViaductSchema.Field::name)

internal fun ViaductSchema.Field.requiredArgsArePresentIn(fields: Map<String, *>): Boolean =
    args.all { arg ->
        arg.type.isNullable ||
            arg.hasDefault ||
            fields.containsKey(arg.name)
    }

internal fun ViaductSchema.HasDefaultValue.coercedDefaultValue(): CoercedDefaultValue =
    if (hasDefault) {
        CoercedDefaultValue.of(defaultValue.toEngineInputData(inputType))
    } else {
        CoercedDefaultValue.Absent
    }

private fun ViaductSchema.Literal.toEngineInputData(expectedType: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>): EngineInputData? {
    if (this is ViaductSchema.NullLiteral) {
        require(expectedType.isNullable)
        return null
    }

    val elementType = expectedType.unwrapList()
    if (elementType != null) {
        val elements =
            if (this is ViaductSchema.ListLiteral) {
                this
            } else {
                listOf(this)
            }
        return elements.map { it.toEngineInputData(elementType) }
    }

    return when (val type = expectedType.baseTypeDef) {
        is ViaductSchema.Scalar ->
            requireNotNull(
                scalarCoercers.getValue(type.name).coercing.parseLiteral(
                    toGraphQLJavaValue(),
                    CoercedVariables.emptyVariables(),
                    GraphQLContext.getDefault(),
                    Locale.getDefault(),
                ),
            ).toScalarInput(type.name)
        is ViaductSchema.Enum ->
            (this as ViaductSchema.EnumLit).value.also(type::requireValue)
        is ViaductSchema.Input -> {
            val supplied = this as ViaductSchema.ObjectLiteral
            buildMap {
                type.fields.forEach { field ->
                    val defaultValue = field.coercedDefaultValue()
                    if (defaultValue is CoercedDefaultValue.Present) {
                        put(field.name, defaultValue.value)
                    }
                }
                supplied.forEach { (name, literal) ->
                    val field = type.requireField(name)
                    put(name, literal.toEngineInputData(field.inputType))
                }
                require(keys.containsAll(type.requiredFieldNames()))
            }
        }
        else -> error("Unsupported input type: ${type.name}")
    }
}

private val scalarCoercers =
    (ScalarInfo.GRAPHQL_SPECIFICATION_SCALARS + Scalars.viaductStandardScalars).associateBy { it.name }

private fun Map<*, *>.toStringKeyedMap(): EngineInputObjectData =
    entries.associate { (key, value) ->
        if (key !is String) throw ClassCastException()
        key to value
    }
