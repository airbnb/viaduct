package viaduct.engine.runtime2.benchmark

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import graphql.language.Field
import graphql.language.FragmentDefinition
import graphql.parser.Parser
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import viaduct.engine.runtime2.propertytest.MANIFEST_ENTRY
import viaduct.engine.runtime2.propertytest.PropertyTestJson
import viaduct.engine.runtime2.propertytest.RESOLVER_TEST_SUITES_RESOURCE_ROOT
import viaduct.engine.runtime2.propertytest.gunzipText
import viaduct.engine.runtime2.propertytest.readResolverTestSuiteParts
import viaduct.engine.runtime2.propertytest.shardEntry

class ResolverTestSuiteExplorerTest {
    private val stored: Map<String, ByteArray> = readResolverTestSuiteParts(SUITE, PropertyTestJson::readResourceBytesOrNull)
    private val firstBatch: String = manifest(stored).path("batches").first().path("id").asText()

    @Test
    fun `suites list changed and unchanged suites with their change counts`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val suites = session.suites()

            assertEquals("HEAD", suites.path("base").asText())
            assertEquals("working tree", suites.path("head").asText())
            assertEquals(
                mapOf("added" to "added", SUITE to "changed", "steady" to "unchanged"),
                suites.path("suites").associate { suite -> suite.path("id").asText() to suite.path("status").asText() },
            )
            val changed = suites.path("suites").first { suite -> suite.path("id").asText() == SUITE }
            assertEquals("+0 -1 ~0", changed.path("counts").path("queries").asText())
            assertTrue(suites.path("suites").first { suite -> suite.path("id").asText() == "steady" }.path("counts").isMissingNode)
        }
    }

    @Test
    fun `a suite lists every batch on either side with how it changed`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val batches = session.suite(SUITE).path("batches")

            assertEquals(manifest(stored).path("batches").size(), batches.size())
            val changed = batches.single { batch -> batch.path("kind").asText() != "unchanged" }
            assertEquals(firstBatch, changed.path("id").asText())
            assertEquals("changed", changed.path("kind").asText())
            assertContains(changed.path("description").asText(), "queries +0 -1 ~0")
            assertTrue(session.suite("added").path("batches").all { batch -> !batch.path("onBase").asBoolean() && batch.path("onHead").asBoolean() })
            assertFailsWith<IllegalArgumentException> { session.suite("missing") }
        }
    }

    @Test
    fun `a batch shows its schema, registry, runnable queries, and changes against the other side`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val base = session.batch(SUITE, firstBatch, SuiteSide.BASE)
            val head = session.batch(SUITE, firstBatch, SuiteSide.HEAD)

            assertContains(base.path("sdl").asText(), "type Query {")
            assertTrue(base.path("registry").size() > 0)
            assertEquals(head.path("queries").size() + 1, base.path("queries").size())
            val query = base.path("queries").first()
            assertTrue(query.path("operation").asText().startsWith("query Stored1 {\n  ...Generated\n}\n\nfragment Generated on Query"))
            val removed = base.path("changes").path("queries").single()
            assertEquals("removed", removed.path("kind").asText())
            assertEquals(base.path("changes"), head.path("changes"))
            assertEquals(0, base.path("changes").path("schemaDiff").size())
            assertNull(session.batch("added", firstBatch, SuiteSide.HEAD).get("changes"))
            assertFailsWith<IllegalArgumentException> { session.batch("added", firstBatch, SuiteSide.BASE) }
            assertFailsWith<IllegalArgumentException> { session.batch(SUITE, "g9-b999", SuiteSide.HEAD) }
        }
    }

    @Test
    fun `queries run on either engine against the batch's generated resolvers`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val batch = session.batch(SUITE, firstBatch, SuiteSide.BASE)
            val source = batch.path("queries").first().path("source").asText()
            val rootFields = rootFieldNames(source).filterNot { name -> name.startsWith("__") }
            val coordinates = batch.path("queries").first().path("coordinates").map { coordinate -> coordinate.asText() }

            assertTrue(rootFields.isNotEmpty(), source)
            assertTrue(rootFields.all { name -> "Query.$name" in coordinates }, "$coordinates")
            assertTrue(coordinates.none { coordinate -> coordinate.endsWith(".__typename") }, "$coordinates")
            BenchmarkEngine.entries.forEach { engine ->
                val introspection = session.execute(SUITE, firstBatch, SuiteSide.BASE, request("{ __schema { queryType { name } } }"), engine)
                val result = session.execute(SUITE, firstBatch, SuiteSide.BASE, request(storedOperation("Stored1", source)), engine, Validation.SKIP)

                assertEquals(mapOf("__schema" to mapOf("queryType" to mapOf("name" to "Query"))), introspection["data"])
                assertTrue("data" in result || "errors" in result, "$engine $result")
                val extensions = result["extensions"] as Map<*, *>
                assertEquals(engine.name.lowercase(), extensions["engine"])
                val calls = (extensions["calls"] as List<*>).map { call -> "$call".substringBefore(' ') }
                assertTrue(rootFields.any { name -> "Query.$name" in calls }, "$engine $calls")
            }
        }
    }

    @Test
    fun `comparing a stored query reports both engines' responses and timings`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val source = session.batch(SUITE, firstBatch, SuiteSide.BASE).path("queries").first().path("source").asText()

            val comparison = session.compare(SUITE, firstBatch, SuiteSide.BASE, storedOperation("Stored1", source), Validation.SKIP, repeats = 2)

            assertTrue(comparison.path("outcome").asText() in Outcome.entries.map(Outcome::name), "$comparison")
            listOf("old", "new").forEach { engine ->
                val run = comparison.path(engine)
                assertTrue(run.path("response").isObject, "$comparison")
                assertTrue(run.path("medianMicros").isNumber, "$comparison")
                assertTrue(run.path("calls").size() > 0, "$comparison")
            }
            if (comparison.path("outcome").asText() == "IDENTICAL") assertEquals(comparison.path("old").path("response"), comparison.path("new").path("response"))
        }
    }

    @Test
    fun `skipping validation runs stored queries the spec rejects, as the property harness does`(
        @TempDir repository: Path,
    ) {
        explorer(repository).use { session ->
            val batch = session.batch(SUITE, firstBatch, SuiteSide.BASE)
            val sources = batch.path("queries").map { query -> query.path("source").asText() }.filter { candidate -> "query1" !in responseKeys(candidate) }

            val validated = sources.map { candidate -> session.execute(SUITE, firstBatch, SuiteSide.BASE, request(storedOperation("Stored", candidate))) }

            assertTrue(validated.any { outcome -> "FieldsConflict" in "${outcome["errors"]}" }, "$validated")
            sources.forEach { candidate ->
                val outcome = session.execute(SUITE, firstBatch, SuiteSide.BASE, request(storedOperation("Stored", candidate)), validation = Validation.SKIP)
                val data = requireNotNull(outcome["data"] as Map<*, *>?) { "$outcome\n$candidate" }
                assertEquals(responseKeys(candidate), data.keys)
                assertTrue(data.values.all { value -> value != null }, "$data")
                val comparison = session.compare(SUITE, firstBatch, SuiteSide.BASE, storedOperation("Stored", candidate), Validation.SKIP, repeats = 0)
                assertTrue(listOf("old", "new").none { engine -> "ValidationError" in comparison.path(engine).path("response").toString() }, "$comparison")
            }
        }
    }

    @Test
    fun `the server serves the page, the JSON API, and GraphQL, and reports bad requests`(
        @TempDir repository: Path,
    ) {
        ResolverTestSuiteExplorerServer(explorer(repository), 0).use { server ->
            val client = HttpClient.newHttpClient()

            fun get(path: String): HttpResponse<String> = client.send(HttpRequest.newBuilder(URI.create("http://localhost:${server.port}$path")).build(), HttpResponse.BodyHandlers.ofString())
            val graphql =
                client.send(
                    HttpRequest
                        .newBuilder(URI.create("http://localhost:${server.port}/graphql?suite=$SUITE&batch=$firstBatch&side=head"))
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(request("{ __typename }"))))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )

            assertContains(get("/").body(), "graphiql")
            assertEquals(3, mapper.readTree(get("/api/suites").body()).path("suites").size())

            fun post(
                path: String,
                query: String,
            ): HttpResponse<String> =
                client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:${server.port}$path")).POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(request(query)))).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            val old = mapper.readTree(post("/graphql?suite=$SUITE&batch=$firstBatch&side=head&engine=old", "{ __typename }").body())
            val comparison = mapper.readTree(post("/api/compare?suite=$SUITE&batch=$firstBatch&side=head&repeats=1", "{ __typename }").body())

            assertEquals(mapOf("__typename" to "Query"), mapper.convertValue(mapper.readTree(graphql.body()).path("data"), Map::class.java))
            assertEquals("old", old.path("extensions").path("engine").asText())
            assertEquals("IDENTICAL", comparison.path("outcome").asText(), "$comparison")
            assertEquals(400, post("/api/compare?suite=$SUITE&batch=$firstBatch&side=head&repeats=x", "{ __typename }").statusCode())
            assertEquals(400, post("/graphql?suite=$SUITE&batch=$firstBatch&side=head&engine=other", "{ __typename }").statusCode())
            assertEquals(400, get("/api/suite?suite=missing").statusCode())
            assertEquals(400, get("/api/batch?suite=$SUITE").statusCode())
            assertEquals(400, get("/graphql?suite=$SUITE&batch=$firstBatch&side=head").statusCode())
            assertEquals(404, get("/elsewhere").statusCode())
        }
    }

    @Test
    fun `options parse revisions and port, and reject unknown flags`() {
        assertEquals(
            ResolverTestSuiteExplorer.ExplorerOptions(resourcesRoot = "root", base = "b", head = "h", port = 9000),
            ResolverTestSuiteExplorer.ExplorerOptions.parse(listOf("--base", "b", "root", "--head", "h", "--port", "9000")),
        )
        assertEquals(ResolverTestSuiteExplorer.DEFAULT_PORT, ResolverTestSuiteExplorer.ExplorerOptions.parse(listOf("root")).port)
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteExplorer.ExplorerOptions.parse(listOf("root", "--worktree")) }
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteExplorer.ExplorerOptions.parse(listOf("root", "--port", "x")) }
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteExplorer.ExplorerOptions.parse(emptyList()) }
    }

    @Test
    fun `only query fragments are wrapped in an operation`() {
        assertEquals("query Q {\n  ...F\n}\n\nfragment F on Query { a }", storedOperation("Q", "fragment F on Query { a }"))
        assertEquals("fragment F on Object0 { a }", storedOperation("Q", "fragment F on Object0 { a }"))
        assertEquals("{ a }", storedOperation("Q", "{ a }"))
    }

    // Base commit stores the suite and a steady copy; the working tree drops one query from the first batch and adds a suite.
    private fun explorer(repository: Path): ResolverTestSuiteExplorerSession {
        assumeTrue(gitAvailable(), "git is not installed")
        val resources = repository.resolve("resources")
        val suites = Files.createDirectories(resources.resolve(RESOLVER_TEST_SUITES_RESOURCE_ROOT))
        git(repository, "init", "--quiet")
        Files.write(suites.resolve("$SUITE.zip"), zip(stored))
        Files.write(suites.resolve("steady.zip"), zip(stored))
        git(repository, "add", "--all")
        git(repository, "-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "commit", "--quiet", "--message", "base")
        Files.write(suites.resolve("$SUITE.zip"), zip(withoutFirstQuery(stored, firstBatch)))
        Files.write(suites.resolve("added.zip"), zip(stored))
        return ResolverTestSuiteExplorerSession.open(resources, base = "HEAD", head = null)
    }

    private fun withoutFirstQuery(
        entries: Map<String, ByteArray>,
        batchId: String,
    ): Map<String, ByteArray> {
        val shard = mapper.readTree(gunzipText(entries.getValue(shardEntry(batchId)))) as ObjectNode
        (shard.path("queries") as ArrayNode).remove(0)
        val manifest = manifest(entries) as ObjectNode
        val batch = manifest.path("batches").first { batch -> batch.path("id").asText() == batchId } as ObjectNode
        (batch.path("queries") as ArrayNode).remove(0)
        batch.put("shardSha256", "changed")
        return entries + mapOf(shardEntry(batchId) to gzip(mapper.writeValueAsString(shard)), MANIFEST_ENTRY to mapper.writeValueAsBytes(manifest))
    }

    private fun rootFieldNames(fragmentSource: String): Set<String> =
        Parser.parse(fragmentSource).getFirstDefinitionOfType(FragmentDefinition::class.java).get().selectionSet.selections
            .filterIsInstance<Field>().mapTo(linkedSetOf()) { field -> field.name }

    private fun responseKeys(fragmentSource: String): Set<String> =
        Parser.parse(fragmentSource).getFirstDefinitionOfType(FragmentDefinition::class.java).get().selectionSet.selections
            .filterIsInstance<Field>().mapTo(linkedSetOf()) { field -> field.alias ?: field.name }

    private fun request(query: String): JsonNode = mapper.createObjectNode().put("query", query)

    private fun manifest(entries: Map<String, ByteArray>): JsonNode = mapper.readTree(entries.getValue(MANIFEST_ENTRY))

    private fun gitAvailable(): Boolean = runCatching { ProcessBuilder("git", "--version").start().waitFor() == 0 }.getOrDefault(false)

    private fun git(
        repository: Path,
        vararg args: String,
    ) {
        val process = ProcessBuilder(listOf("git", "-C", repository.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.use { stream -> stream.readAllBytes().decodeToString() }
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    companion object {
        private const val SUITE = "node"
        private val mapper = JsonMapper()

        private fun gzip(text: String): ByteArray =
            ByteArrayOutputStream().use { output ->
                GZIPOutputStream(output).use { gzip -> gzip.write(text.toByteArray()) }
                output.toByteArray()
            }

        private fun zip(entries: Map<String, ByteArray>): ByteArray =
            ByteArrayOutputStream().use { output ->
                ZipOutputStream(output).use { zip ->
                    entries.forEach { (name, bytes) ->
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
                output.toByteArray()
            }
    }
}
