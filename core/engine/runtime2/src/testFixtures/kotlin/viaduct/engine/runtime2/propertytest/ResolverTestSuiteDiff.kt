package viaduct.engine.runtime2.propertytest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import graphql.language.AstPrinter
import graphql.language.Definition
import graphql.language.Directive
import graphql.language.DirectiveDefinition
import graphql.language.EnumTypeDefinition
import graphql.language.FieldDefinition
import graphql.language.InputObjectTypeDefinition
import graphql.language.InputValueDefinition
import graphql.language.InterfaceTypeDefinition
import graphql.language.NamedNode
import graphql.language.ObjectTypeDefinition
import graphql.language.SDLExtensionDefinition
import graphql.language.ScalarTypeDefinition
import graphql.language.SchemaDefinition
import graphql.language.Type
import graphql.language.UnionTypeDefinition
import graphql.parser.InvalidSyntaxException
import graphql.parser.Parser
import graphql.parser.ParserEnvironment
import graphql.parser.ParserOptions
import java.util.TreeMap

enum class ChangeKind(val symbol: String) {
    ADDED("+"),
    REMOVED("-"),
    CHANGED("~"),
}

data class ChangeCounts(
    val added: Int = 0,
    val removed: Int = 0,
    val changed: Int = 0,
) {
    operator fun plus(other: ChangeCounts): ChangeCounts = ChangeCounts(added + other.added, removed + other.removed, changed + other.changed)

    fun isEmpty(): Boolean = added == 0 && removed == 0 && changed == 0

    override fun toString(): String = if (isEmpty()) "-" else "+$added -$removed ~$changed"
}

data class KeyedChange(
    val kind: ChangeKind,
    val key: String,
)

fun <V> keyedChanges(
    base: Map<String, V>,
    head: Map<String, V>,
): List<KeyedChange> =
    (base.keys + head.keys).sorted().mapNotNull { key ->
        when {
            key !in base -> ChangeKind.ADDED
            key !in head -> ChangeKind.REMOVED
            base[key] != head[key] -> ChangeKind.CHANGED
            else -> null
        }?.let { kind -> KeyedChange(kind, key) }
    }

fun List<KeyedChange>.counts(): ChangeCounts =
    ChangeCounts(
        added = count { change -> change.kind == ChangeKind.ADDED },
        removed = count { change -> change.kind == ChangeKind.REMOVED },
        changed = count { change -> change.kind == ChangeKind.CHANGED },
    )

/** A type, directive, or schema definition whose members are keyed by name, so member order is not significant. */
data class CanonicalSchemaType(
    val header: String,
    val members: Map<String, String>,
) {
    fun render(): String = if (members.isEmpty()) header else "$header {\n" + members.values.joinToString("") { member -> "  $member\n" } + "}"
}

/** An SDL reduced to its definitions: descriptions, formatting, and the order of types, fields, arguments, interfaces, and union members are dropped. */
class CanonicalSchema(val types: Map<String, CanonicalSchemaType>) {
    val text: String by lazy { types.values.joinToString("\n\n", postfix = "\n") { type -> type.render() } }

    override fun equals(other: Any?): Boolean = other is CanonicalSchema && types == other.types

    override fun hashCode(): Int = types.hashCode()

    companion object {
        fun parse(sdl: String): CanonicalSchema {
            val types = TreeMap<String, CanonicalSchemaType>()
            parseGraphQl(sdl).definitions.forEach { definition ->
                val (key, type) = canonicalType(definition)
                types[uniqueKey(types, key)] = type
            }
            return CanonicalSchema(types)
        }

        private fun canonicalType(definition: Definition<*>): Pair<String, CanonicalSchemaType> {
            val extend = if (definition is SDLExtensionDefinition) "extend " else ""

            fun named(type: CanonicalSchemaType): Pair<String, CanonicalSchemaType> = "$extend${(definition as NamedNode<*>).name}" to type
            return when (definition) {
                is ObjectTypeDefinition ->
                    named(
                        CanonicalSchemaType(
                            "${extend}type ${definition.name}${implements(definition.implements)}${directives(definition.directives)}",
                            definition.fieldDefinitions.members(),
                        ),
                    )
                is InterfaceTypeDefinition ->
                    named(
                        CanonicalSchemaType(
                            "${extend}interface ${definition.name}${implements(definition.implements)}${directives(definition.directives)}",
                            definition.fieldDefinitions.members(),
                        ),
                    )
                is UnionTypeDefinition ->
                    named(
                        CanonicalSchemaType(
                            "${extend}union ${definition.name}${directives(definition.directives)} = " + definition.memberTypes.map(AstPrinter::printAst).sorted().joinToString(" | "),
                            emptyMap(),
                        ),
                    )
                is EnumTypeDefinition ->
                    named(
                        CanonicalSchemaType(
                            "${extend}enum ${definition.name}${directives(definition.directives)}",
                            definition.enumValueDefinitions.associateTo(TreeMap()) { value -> value.name to value.name + directives(value.directives) },
                        ),
                    )
                is InputObjectTypeDefinition ->
                    named(
                        CanonicalSchemaType(
                            "${extend}input ${definition.name}${directives(definition.directives)}",
                            definition.inputValueDefinitions.associateTo(TreeMap()) { value -> value.name to inputValue(value) },
                        ),
                    )
                is ScalarTypeDefinition -> named(CanonicalSchemaType("${extend}scalar ${definition.name}${directives(definition.directives)}", emptyMap()))
                is DirectiveDefinition ->
                    "@${definition.name}" to
                        CanonicalSchemaType(
                            "directive @${definition.name}${arguments(definition.inputValueDefinitions)}" +
                                (if (definition.isRepeatable) " repeatable" else "") +
                                " on " + definition.directiveLocations.map { location -> location.name }.sorted().joinToString(" | "),
                            emptyMap(),
                        )
                is SchemaDefinition ->
                    "${extend}schema" to
                        CanonicalSchemaType(
                            "${extend}schema${directives(definition.directives)}",
                            definition.operationTypeDefinitions.associateTo(TreeMap()) { operation -> operation.name to "${operation.name}: ${AstPrinter.printAst(operation.typeName)}" },
                        )
                else -> AstPrinter.printAst(definition).let { printed -> printed to CanonicalSchemaType(printed, emptyMap()) }
            }
        }

        private fun List<FieldDefinition>.members(): Map<String, String> = associateTo(TreeMap()) { field -> field.name to field(field) }

        private fun field(field: FieldDefinition): String = "${field.name}${arguments(field.inputValueDefinitions)}: ${AstPrinter.printAst(field.type)}${directives(field.directives)}"

        private fun arguments(arguments: List<InputValueDefinition>): String =
            if (arguments.isEmpty()) "" else arguments.sortedBy(InputValueDefinition::getName).joinToString(", ", "(", ")", transform = ::inputValue)

        private fun inputValue(value: InputValueDefinition): String =
            "${value.name}: ${AstPrinter.printAst(value.type)}" + (value.defaultValue?.let { default -> " = ${AstPrinter.printAst(default)}" } ?: "") + directives(value.directives)

        private fun implements(types: List<Type<*>>): String = if (types.isEmpty()) "" else " implements " + types.map(AstPrinter::printAst).sorted().joinToString(" & ")

        private fun directives(directives: List<Directive>): String = directives.joinToString("") { directive -> " " + AstPrinter.printAst(directive) }
    }
}

data class SchemaChanges(
    val types: ChangeCounts,
    val fields: ChangeCounts,
) {
    companion object {
        fun of(
            base: CanonicalSchema,
            head: CanonicalSchema,
        ): SchemaChanges =
            SchemaChanges(
                types = keyedChanges(base.types, head.types).counts(),
                fields =
                    (base.types.keys + head.types.keys).fold(ChangeCounts()) { total, name ->
                        total + keyedChanges(base.types[name]?.members.orEmpty(), head.types[name]?.members.orEmpty()).counts()
                    },
            )
    }
}

/** A stored batch reduced to its meaning: queries keyed by their normalized source and registry entries keyed by what they resolve. */
data class CanonicalBatch(
    val provenance: JsonNode,
    val schemaId: String,
    val schema: CanonicalSchema,
    val schemaMetadata: JsonNode,
    val registry: Map<String, JsonNode>,
    val queries: Map<String, JsonNode>,
)

/** One side of a suite diff: the merged entries of a suite's archive parts, read without checking them against a definition. */
class StoredSuiteContent(val entries: Map<String, ByteArray>) {
    val manifest: JsonNode = jsonMapper.readTree(requireNotNull(entries[MANIFEST_ENTRY]) { "Resolver test suite archive holds no $MANIFEST_ENTRY" })

    val settings: Map<String, JsonNode> = manifest.fields().asSequence().filter { (name, _) -> name !in MANIFEST_COLLECTIONS }.associate { (name, value) -> name to value }

    val generations: Map<String, JsonNode> = manifest.path("generations").associateBy { generation -> generation.path("id").asText() }

    val batches: Map<String, JsonNode> = manifest.path("batches").associateByTo(linkedMapOf()) { batch -> batch.path("id").asText() }

    private val schemas = mutableMapOf<String, CanonicalSchema>()
    private val canonicalBatches = mutableMapOf<String, CanonicalBatch>()

    @Synchronized
    fun schema(schemaId: String): CanonicalSchema = schemas.getOrPut(schemaId) { CanonicalSchema.parse(gunzipText(entry(sdlEntry(schemaId)))) }

    fun schemaIds(): Set<String> = manifest.path("schemas").mapTo(linkedSetOf()) { schema -> schema.path("id").asText() }

    @Synchronized
    fun batch(batchId: String): CanonicalBatch = canonicalBatches.getOrPut(batchId) { readBatch(batchId) }

    private fun readBatch(batchId: String): CanonicalBatch {
        val stored = batches.getValue(batchId)
        val shard = jsonMapper.readTree(gunzipText(entry(shardEntry(batchId))))
        val schemaId = stored.path("schema").asText()
        return CanonicalBatch(
            provenance = jsonMapper.createObjectNode().put("generation", stored.path("generation").asText()).put("poolBatch", stored.path("poolBatch").asText()),
            schemaId = schemaId,
            schema = schema(schemaId),
            schemaMetadata = shard.path("schema"),
            registry = registryEntries(shard.path("registry")),
            queries = queryEntries(shard.path("queries")),
        )
    }

    private fun entry(name: String): ByteArray = requireNotNull(entries[name]) { "Resolver test suite ${settings["id"]?.asText()} archive holds no entry $name" }

    companion object {
        private val MANIFEST_COLLECTIONS = setOf("generations", "schemas", "batches")
    }
}

enum class SuiteStatus {
    ADDED,
    REMOVED,
    CHANGED,
    FORMAT_ONLY,
}

data class BatchDiff(
    val id: String,
    val kind: ChangeKind,
    val baseSchemaId: String?,
    val headSchemaId: String?,
    val schema: SchemaChanges?,
    val schemaMetadataChanged: Boolean,
    val provenanceChanged: Boolean,
    val registry: List<KeyedChange>,
    val queries: ChangeCounts,
)

data class SchemaPairDiff(
    val base: CanonicalSchema?,
    val head: CanonicalSchema?,
    val batchIds: List<String>,
)

data class SuiteDiff(
    val id: String,
    val status: SuiteStatus,
    val settings: List<String>,
    val generations: ChangeCounts,
    val batches: ChangeCounts,
    val schemas: ChangeCounts,
    val types: ChangeCounts,
    val fields: ChangeCounts,
    val queries: ChangeCounts,
    val registry: ChangeCounts,
    val batchDiffs: List<BatchDiff>,
    val schemaDiffs: List<SchemaPairDiff>,
)

object ResolverTestSuiteDiff {
    fun diff(
        id: String,
        base: StoredSuiteContent?,
        head: StoredSuiteContent?,
    ): SuiteDiff {
        val baseBatches = base?.batches.orEmpty()
        val headBatches = head?.batches.orEmpty()
        val batchDiffs =
            keyedChanges(baseBatches, headBatches).mapNotNull { change ->
                when (change.kind) {
                    ChangeKind.ADDED -> wholeBatch(change, requireNotNull(head).batch(change.key))
                    ChangeKind.REMOVED -> wholeBatch(change, requireNotNull(base).batch(change.key))
                    ChangeKind.CHANGED -> changedBatch(change.key, requireNotNull(base).batch(change.key), requireNotNull(head).batch(change.key))
                }
            }
        val settings =
            keyedChanges(base?.settings.orEmpty(), head?.settings.orEmpty()).map { change ->
                "${change.key}: ${base?.settings?.get(change.key)?.let(::compactJson) ?: "(none)"} -> ${head?.settings?.get(change.key)?.let(::compactJson) ?: "(none)"}"
            }
        val generations = keyedChanges(base?.generations.orEmpty(), head?.generations.orEmpty()).counts()
        val baseSchemas = base.allSchemas()
        val headSchemas = head.allSchemas()
        val schemaDiffs = schemaDiffs(base, head, batchDiffs, baseSchemas, headSchemas)
        val schemaChanges = schemaDiffs.mapNotNull { pair -> pair.base?.let { baseSchema -> pair.head?.let { headSchema -> SchemaChanges.of(baseSchema, headSchema) } } }
        val status =
            when {
                base == null -> SuiteStatus.ADDED
                head == null -> SuiteStatus.REMOVED
                batchDiffs.isNotEmpty() || settings.isNotEmpty() || !generations.isEmpty() -> SuiteStatus.CHANGED
                else -> SuiteStatus.FORMAT_ONLY
            }
        return SuiteDiff(
            id = id,
            status = status,
            settings = settings,
            generations = generations,
            batches = batchDiffs.map { batch -> KeyedChange(batch.kind, batch.id) }.counts(),
            schemas = ChangeCounts(added = (headSchemas - baseSchemas).size, removed = (baseSchemas - headSchemas).size),
            types = schemaChanges.sumCounts(SchemaChanges::types),
            fields = schemaChanges.sumCounts(SchemaChanges::fields),
            queries = batchDiffs.sumCounts(BatchDiff::queries),
            registry = batchDiffs.sumCounts { batch -> batch.registry.counts() },
            batchDiffs = batchDiffs,
            schemaDiffs = schemaDiffs,
        )
    }

    private fun StoredSuiteContent?.allSchemas(): Set<CanonicalSchema> = this?.let { content -> content.schemaIds().mapTo(mutableSetOf(), content::schema) }.orEmpty()

    private fun <T> List<T>.sumCounts(counts: (T) -> ChangeCounts): ChangeCounts = fold(ChangeCounts()) { total, item -> total + counts(item) }

    private fun wholeBatch(
        change: KeyedChange,
        batch: CanonicalBatch,
    ): BatchDiff {
        val kind = change.kind
        val added = kind == ChangeKind.ADDED
        val registry = batch.registry.keys.sorted().map { key -> KeyedChange(kind, key) }
        val queries = if (added) ChangeCounts(added = batch.queries.size) else ChangeCounts(removed = batch.queries.size)
        return BatchDiff(change.key, kind, batch.schemaId.takeUnless { added }, batch.schemaId.takeIf { added }, null, false, false, registry, queries)
    }

    private fun changedBatch(
        id: String,
        base: CanonicalBatch,
        head: CanonicalBatch,
    ): BatchDiff? {
        val diff =
            BatchDiff(
                id = id,
                kind = ChangeKind.CHANGED,
                baseSchemaId = base.schemaId,
                headSchemaId = head.schemaId,
                schema = SchemaChanges.of(base.schema, head.schema).takeIf { base.schema != head.schema },
                schemaMetadataChanged = base.schemaMetadata != head.schemaMetadata,
                provenanceChanged = base.provenance != head.provenance,
                registry = keyedChanges(base.registry, head.registry),
                queries = keyedChanges(base.queries, head.queries).counts(),
            )
        return diff.takeIf { diff.schema != null || diff.schemaMetadataChanged || diff.provenanceChanged || diff.registry.isNotEmpty() || !diff.queries.isEmpty() }
    }

    // Each distinct schema change once, with the batches that make it; schemas only one side stores are listed whole.
    private fun schemaDiffs(
        base: StoredSuiteContent?,
        head: StoredSuiteContent?,
        batchDiffs: List<BatchDiff>,
        baseSchemas: Set<CanonicalSchema>,
        headSchemas: Set<CanonicalSchema>,
    ): List<SchemaPairDiff> {
        val pairs = linkedMapOf<Pair<CanonicalSchema?, CanonicalSchema?>, MutableList<String>>()
        batchDiffs.forEach { batch ->
            val baseSchema = batch.baseSchemaId?.let { schemaId -> requireNotNull(base).schema(schemaId) }
            val headSchema = batch.headSchemaId?.let { schemaId -> requireNotNull(head).schema(schemaId) }
            val key =
                when {
                    baseSchema != null && headSchema != null -> (baseSchema to headSchema).takeIf { baseSchema != headSchema }
                    baseSchema != null -> (baseSchema to null).takeIf { baseSchema !in headSchemas }
                    else -> (null to headSchema).takeIf { headSchema !in baseSchemas }
                }
            if (key != null) pairs.getOrPut(key, ::mutableListOf) += batch.id
        }
        val shown = pairs.keys.flatMap { (baseSchema, headSchema) -> listOfNotNull(baseSchema, headSchema) }.toSet()
        val unreferenced =
            (baseSchemas - headSchemas - shown).map { schema -> SchemaPairDiff(schema, null, emptyList()) } +
                (headSchemas - baseSchemas - shown).map { schema -> SchemaPairDiff(null, schema, emptyList()) }
        return pairs.map { (key, batchIds) -> SchemaPairDiff(key.first, key.second, batchIds) } + unreferenced
    }
}

/** Keys a registry's entries by what they resolve; an entry kind this does not know is keyed by its own content. */
fun registryEntries(registry: JsonNode): Map<String, JsonNode> {
    val entries = TreeMap<String, JsonNode>()
    registry.fields().asSequence().forEach { (name, value) ->
        if (value.isArray) {
            value.forEach { element -> entries[uniqueKey(entries, registryKey(name, element))] = canonicalJson(element) }
        } else {
            entries[name] = canonicalJson(value)
        }
    }
    return entries
}

private fun registryKey(
    collection: String,
    entry: JsonNode,
): String =
    when (collection) {
        "fieldResolvers" -> "field resolver ${entry.path("coordinate").coordinate()}"
        "nodeResolvers" -> "node resolver ${entry.path("typeName").asText()}"
        "variables" -> "variable ${entry.path("owner").coordinate()} \$${entry.path("variableName").asText()}"
        else -> "$collection ${compactJson(entry)}"
    }

private fun JsonNode.coordinate(): String = "${path("typeName").asText()}.${path("fieldName").asText()}"

/** Keys queries by their normalized source; a source stored twice keeps both copies. */
fun queryEntries(queries: JsonNode): Map<String, JsonNode> {
    val entries = TreeMap<String, JsonNode>()
    queries.forEach { query ->
        val normalized = canonicalJson(query) as ObjectNode
        QUERY_SOURCE_PROPERTIES.forEach { property -> query.get(property)?.takeIf(JsonNode::isTextual)?.let { source -> normalized.put(property, normalizeGraphQl(source.asText())) } }
        entries[uniqueKey(entries, normalized.path("source").asText(compactJson(normalized)))] = normalized
    }
    return entries
}

private val QUERY_SOURCE_PROPERTIES = listOf("source", "permutationEquivalentSource")

fun normalizeGraphQl(source: String): String =
    try {
        AstPrinter.printAst(parseGraphQl(source)).trim()
    } catch (_: InvalidSyntaxException) {
        source.trim()
    }

/** [node] with object properties in name order; array order is kept because it can be significant. */
fun canonicalJson(node: JsonNode): JsonNode =
    when {
        node.isObject ->
            JsonNodeFactory.instance.objectNode().also { sorted ->
                node.fields().asSequence().sortedBy { (name, _) -> name }.forEach { (name, value) -> sorted.set<JsonNode>(name, canonicalJson(value)) }
            }
        node.isArray -> JsonNodeFactory.instance.arrayNode().also { array -> node.forEach { element -> array.add(canonicalJson(element)) } }
        else -> node
    }

fun compactJson(node: JsonNode): String = jsonMapper.writeValueAsString(canonicalJson(node))

fun prettyJson(node: JsonNode): String = jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(canonicalJson(node))

fun gunzipText(bytes: ByteArray): String = gunzip(bytes).decodeToString()

private fun <V> uniqueKey(
    entries: Map<String, V>,
    key: String,
): String = generateSequence(1) { copy -> copy + 1 }.map { copy -> if (copy == 1) key else "$key #$copy" }.first { candidate -> candidate !in entries }

internal fun parseGraphQl(source: String) =
    Parser().parseDocument(
        ParserEnvironment
            .newParserEnvironment()
            .document(source)
            .parserOptions(UNBOUNDED_PARSER_OPTIONS)
            .build(),
    )

private val UNBOUNDED_PARSER_OPTIONS: ParserOptions =
    ParserOptions
        .newParserOptions()
        .captureSourceLocation(false)
        .maxTokens(Int.MAX_VALUE)
        .maxWhitespaceTokens(Int.MAX_VALUE)
        .maxCharacters(Int.MAX_VALUE)
        .maxRuleDepth(Int.MAX_VALUE)
        .build()

internal val jsonMapper: JsonMapper = JsonMapper()
