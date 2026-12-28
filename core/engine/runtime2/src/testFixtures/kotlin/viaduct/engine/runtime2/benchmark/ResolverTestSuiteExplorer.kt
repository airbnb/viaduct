package viaduct.engine.runtime2.benchmark

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import graphql.GraphQLException
import graphql.analysis.QueryTraverser
import graphql.analysis.QueryVisitorFieldEnvironment
import graphql.analysis.QueryVisitorStub
import graphql.schema.GraphQLSchema
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratedTypeCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.propertytest.BatchDiff
import viaduct.engine.runtime2.propertytest.CanonicalBatch
import viaduct.engine.runtime2.propertytest.PropertyTestJson
import viaduct.engine.runtime2.propertytest.ResolverTestShardCodec
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDiff
import viaduct.engine.runtime2.propertytest.RevisionLabels
import viaduct.engine.runtime2.propertytest.STATUS_LABELS
import viaduct.engine.runtime2.propertytest.StoredSuiteContent
import viaduct.engine.runtime2.propertytest.SuiteDiff
import viaduct.engine.runtime2.propertytest.SuiteRevisions
import viaduct.engine.runtime2.propertytest.canonicalJson
import viaduct.engine.runtime2.propertytest.describe
import viaduct.engine.runtime2.propertytest.jsonMapper
import viaduct.engine.runtime2.propertytest.keyedChanges
import viaduct.engine.runtime2.propertytest.parseGraphQl
import viaduct.engine.runtime2.propertytest.sdlEntry
import viaduct.engine.runtime2.propertytest.shardEntry
import viaduct.engine.runtime2.propertytest.unifiedDiff
import viaduct.engine.runtime2.propertytest.workspaceRelativePath

enum class SuiteSide {
    BASE,
    HEAD,
    ;

    fun other(): SuiteSide = if (this == BASE) HEAD else BASE
}

/** Serves stored resolver test suites in GraphiQL, comparing two revisions and running each batch's queries on both engines against its generated resolvers. */
object ResolverTestSuiteExplorer {
    private const val USAGE =
        "Usage: ResolverTestSuiteExplorer <resources-root> [--base <rev>] [--head <rev>] [--port <n>]\n" +
            "  --base defaults to the merge base with origin/master (or origin/main); without --head the working tree is served, including uncommitted archives."

    const val DEFAULT_PORT = 8765

    @JvmStatic
    fun main(args: Array<String>) {
        val options = ExplorerOptions.parse(args.toList())
        val session = ResolverTestSuiteExplorerSession.open(workspaceRelativePath(options.resourcesRoot), options.base, options.head)
        val server = ResolverTestSuiteExplorerServer(session, options.port)
        Runtime.getRuntime().addShutdownHook(Thread(server::close))
        println("Exploring resolver test suites, ${session.labels.base} -> ${session.labels.head}: http://localhost:${server.port}/  (Ctrl-C to stop)")
        Thread.currentThread().join()
    }

    data class ExplorerOptions(
        val resourcesRoot: String,
        val base: String? = null,
        val head: String? = null,
        val port: Int = DEFAULT_PORT,
    ) {
        companion object {
            fun parse(args: List<String>): ExplorerOptions {
                var resourcesRoot: String? = null
                var base: String? = null
                var head: String? = null
                var port = DEFAULT_PORT
                val remaining = args.iterator()

                fun value(option: String): String = if (remaining.hasNext()) remaining.next() else throw IllegalArgumentException("$option needs a value\n$USAGE")
                while (remaining.hasNext()) {
                    when (val arg = remaining.next()) {
                        "--base" -> base = value(arg)
                        "--head" -> head = value(arg)
                        "--port" -> port = requireNotNull(value(arg).toIntOrNull()) { "--port needs a number\n$USAGE" }
                        else -> {
                            require(!arg.startsWith("--") && resourcesRoot == null) { "Unexpected argument $arg\n$USAGE" }
                            resourcesRoot = arg
                        }
                    }
                }
                return ExplorerOptions(requireNotNull(resourcesRoot) { USAGE }, base, head, port)
            }
        }
    }
}

/** The suites at a base revision and a head revision (or the working tree), read lazily and compared by meaning. */
class ResolverTestSuiteExplorerSession(
    private val revisions: SuiteRevisions,
    private val base: String,
    private val head: String?,
    val labels: RevisionLabels,
) : AutoCloseable {
    private val contents = mutableMapOf<Pair<String, SuiteSide>, StoredSuiteContent?>()
    private val diffs = mutableMapOf<String, SuiteDiff>()
    private val changedSuiteIds: Set<String> by lazy { revisions.changedSuiteIds(base, head).toSet() }
    private val engines =
        object : LinkedHashMap<BatchKey, Lazy<StoredBatchEngines>>(MAX_ENGINES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BatchKey, Lazy<StoredBatchEngines>>): Boolean = size > MAX_ENGINES
        }

    fun suites(): ObjectNode =
        mapper.createObjectNode().apply {
            put("base", labels.base)
            put("head", labels.head)
            val suites = putArray("suites")
            (revisions.suiteIds(base) + revisions.suiteIds(head)).toSortedSet().forEach { suiteId ->
                val suite = suites.addObject().put("id", suiteId).put("status", status(suiteId))
                diff(suiteId)?.let { diff ->
                    val counts = suite.putObject("counts")
                    listOf(
                        "batches" to diff.batches,
                        "schemas" to diff.schemas,
                        "types" to diff.types,
                        "fields" to diff.fields,
                        "queries" to diff.queries,
                        "registry" to diff.registry,
                        "generations" to diff.generations,
                    ).forEach { (name, change) -> counts.put(name, "$change") }
                }
            }
        }

    fun suite(suiteId: String): ObjectNode {
        val baseContent = content(suiteId, SuiteSide.BASE)
        val headContent = content(suiteId, SuiteSide.HEAD)
        require(baseContent != null || headContent != null) { "No resolver test suite $suiteId at ${labels.base} or ${labels.head}" }
        val diff = diff(suiteId)
        val batchDiffs = diff?.batchDiffs.orEmpty().associateBy(BatchDiff::id)
        return mapper.createObjectNode().apply {
            put("id", suiteId)
            put("status", status(suiteId))
            diff?.let { putPOJO("settingChanges", it.settings) }
            putSide("base", baseContent)
            putSide("head", headContent)
            val batches = putArray("batches")
            (baseContent?.batches?.keys.orEmpty() + headContent?.batches?.keys.orEmpty()).toSortedSet().forEach { batchId ->
                val change = batchDiffs[batchId]
                batches.addObject().apply {
                    put("id", batchId)
                    put("kind", change?.kind?.name?.lowercase() ?: "unchanged")
                    put("onBase", baseContent?.batches?.containsKey(batchId) == true)
                    put("onHead", headContent?.batches?.containsKey(batchId) == true)
                    change?.let { put("description", it.describe()) }
                }
            }
        }
    }

    fun batch(
        suiteId: String,
        batchId: String,
        side: SuiteSide,
    ): ObjectNode {
        val (content, _) = storedBatch(suiteId, batchId, side)
        val batch = content.batch(batchId)
        val other = content(suiteId, side.other())?.takeIf { batchId in it.batches }?.batch(batchId)
        return mapper.createObjectNode().apply {
            put("suite", suiteId)
            put("batch", batchId)
            put("side", side.name.lowercase())
            put("schemaId", batch.schemaId)
            set<JsonNode>("provenance", batch.provenance)
            content.generations[batch.provenance.path("generation").asText()]?.let { set<JsonNode>("generation", canonicalJson(it)) }
            put("sdl", batch.schema.text)
            set<JsonNode>("schemaMetadata", canonicalJson(batch.schemaMetadata))
            putObject("registry").apply { batch.registry.forEach { (key, value) -> set<JsonNode>(key, value) } }
            val queries = putArray("queries")
            val schema = UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(batch.schema.text))
            batch.queries.values.forEachIndexed { index, query ->
                val name = "Stored${index + 1}"
                val source = query.path("source").asText()
                val operation = storedOperation(name, source)
                queries.addObject().put("name", name).put("source", source).put("operation", operation)
                    .putArray("coordinates").apply { selectedFieldCoordinates(schema, operation).forEach(::add) }
            }
            if (other != null) putChanges(side, batch, other)
        }
    }

    /** Runs a GraphQL [request] on one [engine], with the resolver, node and checker calls it made as the `calls` extension. */
    fun execute(
        suiteId: String,
        batchId: String,
        side: SuiteSide,
        request: JsonNode,
        engine: BenchmarkEngine = BenchmarkEngine.NEW,
        validation: Validation = Validation.VALIDATE,
    ): Map<String, Any?> {
        val query = requireQuery(request)
        require(request.path("variables").let { it.isMissingNode || it.isNull || it.isEmpty }) { "Stored batches take no variables; inline them in the query" }
        val pair = engines(BatchKey(suiteId, batchId, side, validation))
        val (result, calls) = synchronized(pair) { pair.run(engine, query) }
        val response = result.getOrElse { failure -> mapOf("errors" to listOf(mapOf("message" to "${failure.javaClass.simpleName}: ${failure.message}"))) }
        return response + ("extensions" to (response["extensions"] as? Map<*, *>).orEmpty() + mapOf("engine" to engine.name.lowercase(), "calls" to calls))
    }

    /** Runs [operation] on both engines and reports how their responses and calls differ, with each engine's median time over [repeats] further runs. */
    fun compare(
        suiteId: String,
        batchId: String,
        side: SuiteSide,
        operation: String,
        validation: Validation = Validation.VALIDATE,
        repeats: Int = DEFAULT_REPEATS,
    ): JsonNode {
        val pair = engines(BatchKey(suiteId, batchId, side, validation))
        return mapper.valueToTree(synchronized(pair) { pair.compare(operation, repeats) })
    }

    override fun close() {
        synchronized(engines) { engines.clear() }
    }

    private fun engines(key: BatchKey): StoredBatchEngines = synchronized(engines) { engines.getOrPut(key) { lazy { buildEngines(key) } } }.value

    private fun buildEngines(key: BatchKey): StoredBatchEngines {
        val (content, stored) = storedBatch(key.suite, key.batch, key.side)
        val batch =
            ResolverTestShardCodec.decode(
                stored.path("poolBatch").asText(),
                content.entries.getValue(sdlEntry(stored.path("schema").asText())),
                content.entries.getValue(shardEntry(key.batch)),
            )
        val generatorConfig = content.generations[stored.path("generation").asText()]?.path("generatorConfig")
        val settings =
            SuiteSettings.of(
                generatorConfig?.let { node -> PropertyTestJson.mapper.treeToValue(node, GeneratorConfigData::class.java) },
                content.settings["fieldCheckerMode"]?.asText()?.let(GeneratedFieldCheckerMode::valueOf) ?: GeneratedFieldCheckerMode.NONE,
                content.settings["typeCheckerMode"]?.asText()?.let(GeneratedTypeCheckerMode::valueOf) ?: GeneratedTypeCheckerMode.NONE,
            )
        return StoredBatchEngines(batch, settings, validation = key.validation)
    }

    private fun storedBatch(
        suiteId: String,
        batchId: String,
        side: SuiteSide,
    ): Pair<StoredSuiteContent, JsonNode> {
        val content = requireNotNull(content(suiteId, side)) { "Resolver test suite $suiteId is not stored at ${side.label()}" }
        val stored = requireNotNull(content.batches[batchId]) { "Resolver test suite $suiteId holds no batch $batchId at ${side.label()}" }
        return content to stored
    }

    private fun content(
        suiteId: String,
        side: SuiteSide,
    ): StoredSuiteContent? =
        synchronized(contents) {
            contents.getOrPut(suiteId to side) { revisions.read(suiteId, if (side == SuiteSide.BASE) base else head)?.let(::StoredSuiteContent) }
        }

    private fun diff(suiteId: String): SuiteDiff? =
        if (suiteId !in changedSuiteIds) {
            null
        } else {
            synchronized(diffs) { diffs.getOrPut(suiteId) { ResolverTestSuiteDiff.diff(suiteId, content(suiteId, SuiteSide.BASE), content(suiteId, SuiteSide.HEAD)) } }
        }

    private fun status(suiteId: String): String = diff(suiteId)?.status?.let(STATUS_LABELS::getValue) ?: "unchanged"

    private fun SuiteSide.label(): String = if (this == SuiteSide.BASE) labels.base else labels.head

    private fun ObjectNode.putSide(
        name: String,
        content: StoredSuiteContent?,
    ) {
        if (content == null) return
        putObject(name).apply {
            putObject("settings").apply { content.settings.toSortedMap().forEach { (key, value) -> set<JsonNode>(key, canonicalJson(value)) } }
            putObject("generations").apply { content.generations.toSortedMap().forEach { (key, value) -> set<JsonNode>(key, canonicalJson(value)) } }
        }
    }

    private fun ObjectNode.putChanges(
        side: SuiteSide,
        batch: CanonicalBatch,
        other: CanonicalBatch,
    ) {
        val (baseBatch, headBatch) = if (side == SuiteSide.BASE) batch to other else other to batch
        putObject("changes").apply {
            putPOJO("schemaDiff", if (baseBatch.schema == headBatch.schema) emptyList() else unifiedDiff(baseBatch.schema.text.lines(), headBatch.schema.text.lines()))
            val registry = putArray("registry")
            keyedChanges(baseBatch.registry, headBatch.registry).forEach { change ->
                registry.addObject().put("kind", change.kind.name.lowercase()).put("key", change.key).apply {
                    baseBatch.registry[change.key]?.let { set<JsonNode>("base", it) }
                    headBatch.registry[change.key]?.let { set<JsonNode>("head", it) }
                }
            }
            val queries = putArray("queries")
            keyedChanges(baseBatch.queries, headBatch.queries).forEach { change -> queries.addObject().put("kind", change.kind.name.lowercase()).put("source", change.key) }
        }
    }

    private data class BatchKey(
        val suite: String,
        val batch: String,
        val side: SuiteSide,
        val validation: Validation,
    )

    companion object {
        private const val MAX_ENGINES = 8
        const val DEFAULT_REPEATS = 5

        fun open(
            resourcesRoot: Path,
            base: String?,
            head: String?,
        ): ResolverTestSuiteExplorerSession {
            val revisions = SuiteRevisions.open(resourcesRoot)
            val mergeBase = revisions.mergeBase(base ?: revisions.defaultBase(), head ?: "HEAD")
            return ResolverTestSuiteExplorerSession(revisions, mergeBase, head, RevisionLabels.of(base, mergeBase, head))
        }
    }
}

/** Wraps a stored `fragment X on Query` case in an operation GraphiQL can run; other sources are returned unchanged. */
fun storedOperation(
    name: String,
    source: String,
): String = QUERY_FRAGMENT.find(source)?.let { match -> "query $name {\n  ...${match.groupValues[1]}\n}\n\n$source" } ?: source

/** The `Type.field` coordinates [operation] selects in [schema], which name the registry's field resolvers it can reach; empty when it cannot be traversed. */
fun selectedFieldCoordinates(
    schema: GraphQLSchema,
    operation: String,
): List<String> =
    try {
        val coordinates = sortedSetOf<String>()
        QueryTraverser.newQueryTraverser().schema(schema).document(parseGraphQl(operation)).variables(emptyMap()).build().visitPreOrder(
            object : QueryVisitorStub() {
                override fun visitField(environment: QueryVisitorFieldEnvironment) {
                    if (!environment.isTypeNameIntrospectionField) coordinates += "${environment.fieldsContainer.name}.${environment.fieldDefinition.name}"
                }
            },
        )
        coordinates.toList()
    } catch (_: GraphQLException) {
        emptyList()
    }

private val QUERY_FRAGMENT = Regex("""^\s*fragment\s+(\w+)\s+on\s+Query\b""")

/** A loopback HTTP server for the explorer page, its JSON API, and one GraphQL endpoint per suite batch and side. */
class ResolverTestSuiteExplorerServer(
    private val session: ResolverTestSuiteExplorerSession,
    port: Int,
) : AutoCloseable {
    private val executor: ExecutorService = Executors.newFixedThreadPool(THREADS)
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)

    val port: Int get() = server.address.port

    init {
        server.createContext("/", ::handle)
        server.executor = executor
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        session.close()
    }

    @Suppress("TooGenericExceptionCaught") // A failed request reports its error to the page instead of dropping the connection.
    private fun handle(exchange: HttpExchange) {
        exchange.use {
            try {
                val parameters = parameters(exchange.requestURI.rawQuery)

                fun parameter(name: String): String = requireNotNull(parameters[name]) { "Missing query parameter $name" }

                fun side(): SuiteSide = SuiteSide.valueOf(parameter("side").uppercase())

                fun validation(): Validation = parameters["validation"]?.let { value -> Validation.valueOf(value.uppercase()) } ?: Validation.VALIDATE
                when (exchange.requestURI.path) {
                    "/" -> respond(exchange, HTTP_OK, "text/html; charset=utf-8", explorerHtml)
                    "/api/suites" -> respondJson(exchange, HTTP_OK, session.suites())
                    "/api/suite" -> respondJson(exchange, HTTP_OK, session.suite(parameter("suite")))
                    "/api/batch" -> respondJson(exchange, HTTP_OK, session.batch(parameter("suite"), parameter("batch"), side()))
                    "/graphql" -> {
                        val engine = parameters["engine"]?.let { value -> BenchmarkEngine.valueOf(value.uppercase()) } ?: BenchmarkEngine.NEW
                        respondJson(exchange, HTTP_OK, session.execute(parameter("suite"), parameter("batch"), side(), request(exchange), engine, validation()))
                    }
                    "/api/compare" -> {
                        val operation = requireQuery(request(exchange))
                        val repeats = parameters["repeats"]?.let { value -> requireNotNull(value.toIntOrNull()) { "repeats must be a number" } } ?: ResolverTestSuiteExplorerSession.DEFAULT_REPEATS
                        respondJson(exchange, HTTP_OK, session.compare(parameter("suite"), parameter("batch"), side(), operation, validation(), repeats))
                    }
                    else -> respondJson(exchange, HTTP_NOT_FOUND, mapOf("error" to "No such page ${exchange.requestURI.path}"))
                }
            } catch (failure: IllegalArgumentException) {
                respondJson(exchange, HTTP_BAD_REQUEST, mapOf("error" to failure.message))
            } catch (failure: Exception) {
                respondJson(exchange, HTTP_INTERNAL_ERROR, mapOf("error" to (failure.message ?: failure.javaClass.name)))
            }
        }
    }

    private fun request(exchange: HttpExchange): JsonNode {
        require(exchange.requestMethod == "POST") { "GraphQL requests must be POSTed" }
        return exchange.requestBody.use { body -> mapper.readTree(body.readAllBytes()) }
    }

    private fun respondJson(
        exchange: HttpExchange,
        status: Int,
        body: Any,
    ) = respond(exchange, status, "application/json", mapper.writeValueAsString(body))

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { output -> output.write(bytes) }
    }

    private fun parameters(rawQuery: String?): Map<String, String> =
        rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate { pair ->
            val name = pair.substringBefore('=')
            URLDecoder.decode(name, StandardCharsets.UTF_8) to URLDecoder.decode(pair.substringAfter('=', ""), StandardCharsets.UTF_8)
        }

    companion object {
        private const val THREADS = 4
        private const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_INTERNAL_ERROR = 500
        private const val PAGE_RESOURCE = "/viaduct/engine/runtime2/property-tests/suite-explorer.html"

        private val explorerHtml: String by lazy { PropertyTestJson.readResourceBytes(PAGE_RESOURCE, ResolverTestSuiteExplorerServer::class.java.classLoader).decodeToString() }
    }
}

private val mapper = jsonMapper

private fun requireQuery(request: JsonNode): String = request.path("query").takeIf(JsonNode::isTextual)?.asText() ?: throw IllegalArgumentException("A GraphQL request needs a query")
