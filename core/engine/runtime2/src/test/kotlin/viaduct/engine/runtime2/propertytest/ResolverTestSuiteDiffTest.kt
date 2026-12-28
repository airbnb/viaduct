package viaduct.engine.runtime2.propertytest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

class ResolverTestSuiteDiffTest {
    private val stored: Map<String, ByteArray> = readResolverTestSuiteParts(SUITE, PropertyTestJson::readResourceBytesOrNull)

    @Test
    fun `reordered and reformatted content is reported as format only`() {
        val diff = ResolverTestSuiteDiff.diff(SUITE, StoredSuiteContent(stored), StoredSuiteContent(reformatted(stored, rehash = true)))

        assertEquals(SuiteStatus.FORMAT_ONLY, diff.status)
        assertEquals(emptyList(), diff.batchDiffs)
        assertEquals(ChangeCounts(), diff.schemas)
        assertEquals(ChangeCounts(), diff.queries)
        assertEquals(ChangeCounts(), diff.registry)
        assertContains(renderDrillDown(diff), "differ only in formatting")
    }

    @Test
    fun `schema, registry, and query changes are counted against the batch that makes them`() {
        val batchId = manifest(stored).path("batches").first().path("id").asText()
        val diff = ResolverTestSuiteDiff.diff(SUITE, StoredSuiteContent(stored), StoredSuiteContent(semanticallyChanged(stored, batchId)))

        assertEquals(SuiteStatus.CHANGED, diff.status)
        assertEquals(ChangeCounts(changed = 1), diff.batches)
        assertEquals(ChangeCounts(added = 1, removed = 1), diff.schemas)
        assertEquals(ChangeCounts(changed = 1), diff.types)
        assertEquals(ChangeCounts(added = 1), diff.fields)
        assertEquals(ChangeCounts(removed = 1), diff.queries)
        assertEquals(ChangeCounts(changed = 1), diff.registry)
        val batch = diff.batchDiffs.single()
        assertEquals(batchId, batch.id)
        assertEquals(SchemaChanges(ChangeCounts(changed = 1), ChangeCounts(added = 1)), batch.schema)
        assertFalse(batch.provenanceChanged)
        val drillDown = renderDrillDown(diff)
        assertContains(drillDown, "--- changed schema ($batchId)")
        assertContains(drillDown, "+  $ADDED_FIELD")
        assertContains(drillDown, "      ~ ${batch.registry.single().key}")
    }

    @Test
    fun `a suite stored on one side only lists every batch as added or removed`() {
        val content = StoredSuiteContent(stored)
        val added = ResolverTestSuiteDiff.diff(SUITE, null, content)
        val removed = ResolverTestSuiteDiff.diff(SUITE, content, null)

        assertEquals(SuiteStatus.ADDED, added.status)
        assertEquals(ChangeCounts(added = content.batches.size), added.batches)
        assertEquals(ChangeCounts(added = content.schemaIds().map(content::schema).toSet().size), added.schemas)
        assertEquals(SuiteStatus.REMOVED, removed.status)
        assertEquals(ChangeCounts(removed = content.batches.size), removed.batches)
        assertTrue(removed.schemaDiffs.all { pair -> pair.head == null })
    }

    @Test
    fun `canonical schemas ignore definition, field, argument, and interface order`() {
        val schema =
            CanonicalSchema.parse(
                """
                interface B { id: ID }
                interface A { id: ID }
                type T implements B & A { y(b: Int, a: String = "x"): Int x: [T!] }
                """.trimIndent(),
            )
        val reordered = CanonicalSchema.parse("type T implements A & B {\n  x: [T!]\n  y(a: String = \"x\", b: Int): Int\n}\ninterface A {\n id: ID\n}\ninterface B { id: ID }")
        val changed = CanonicalSchema.parse("type T implements A & B { x: [T] y(a: String = \"x\", b: Int): Int }\ninterface A { id: ID }\ninterface B { id: ID }")

        assertEquals(schema, reordered)
        assertEquals(schema.text, reordered.text)
        assertEquals(SchemaChanges(ChangeCounts(changed = 1), ChangeCounts(changed = 1)), SchemaChanges.of(schema, changed))
        assertContains(schema.text, "type T implements A & B {\n  x: [T!]\n  y(a: String = \"x\", b: Int): Int\n}")
    }

    @Test
    fun `query sources are compared after normalizing their formatting`() {
        val queries = mapper.readTree("""[{"source": "fragment F on Query {\n  a\n  b(x: 1)\n}", "selectionDepth": 1}]""")
        val reformatted = mapper.readTree("""[{"selectionDepth": 1, "source": "fragment F on Query { a b(x:1) }"}]""")
        val reordered = mapper.readTree("""[{"selectionDepth": 1, "source": "fragment F on Query { b(x:1) a }"}]""")

        assertEquals(queryEntries(queries), queryEntries(reformatted))
        assertNotEquals(queryEntries(queries), queryEntries(reordered))
        assertEquals("not graphql", normalizeGraphQl("  not graphql "))
    }

    @Test
    fun `textconv renders reordered archives identically`() {
        assertEquals(textconv(zip(stored)), textconv(zip(reformatted(stored, rehash = false))))
    }

    @Test
    fun `unified diff shows changes with surrounding context`() {
        val base = ('a'..'p').map(Char::toString)
        val head = base.map { line -> if (line == "e") "E" else line } + "q"

        assertEquals(listOf("@@", " b", " c", " d", "-e", "+E", " f", " g", " h", "@@", " n", " o", " p", "+q"), unifiedDiff(base, head))
        assertEquals(listOf("@@", "-a", " b", " c", " d"), unifiedDiff(base, base.drop(1)))
        assertEquals(emptyList(), unifiedDiff(base, base))
    }

    @Test
    fun `summaries render as a text table and as markdown with drill-downs`() {
        val batchId = manifest(stored).path("batches").first().path("id").asText()
        val diffs =
            listOf(
                ResolverTestSuiteDiff.diff(SUITE, StoredSuiteContent(stored), StoredSuiteContent(semanticallyChanged(stored, batchId))),
                ResolverTestSuiteDiff.diff("unchanged", StoredSuiteContent(stored), StoredSuiteContent(reformatted(stored, rehash = true))),
            )
        val labels = RevisionLabels("base", "head")

        val text = renderText(labels, diffs, setOf(SUITE))
        assertContains(text, "node       changed      +0 -0 ~1")
        assertContains(text, "unchanged  format only")
        assertContains(text, "== $SUITE: changed")
        assertFalse(text.contains("== unchanged"))
        val markdown = renderMarkdown(labels, diffs)
        assertContains(markdown, "| `node` | changed | +0 -0 ~1 |")
        assertContains(markdown, "<details><summary><code>node</code>: changed</summary>")
        assertFalse(markdown.contains("<code>unchanged</code>"))
        assertContains(renderText(labels, emptyList()), "No suite archives changed.")
    }

    @Test
    fun `markdown truncates long drill-downs to fit a PR comment instead of omitting them`() {
        val added = ResolverTestSuiteDiff.diff(SUITE, null, StoredSuiteContent(stored))
        val diffs = (1..40).map { copy -> added.copy(id = "suite-$copy") }

        val markdown = renderMarkdown(RevisionLabels("base", "head"), diffs)

        assertTrue(markdown.length < 65_536, "markdown is ${markdown.length} characters")
        diffs.forEach { diff -> assertContains(markdown, "<summary><code>${diff.id}</code>: added</summary>") }
        assertContains(markdown, "more lines\n```\n</details>")
        assertContains(markdown, "Drill-downs truncated for length: `suite-1`")
        assertFalse(markdown.contains("field resolver"), "markdown leaves registry entries to the local drill-down")
    }

    @Test
    fun `options parse revisions, repeated suites, and textconv`() {
        assertEquals(
            ResolverTestSuiteDiffer.DifferOptions(resourcesRoot = "root", base = "b", suites = setOf("x", "y"), markdown = true),
            ResolverTestSuiteDiffer.DifferOptions.parse(listOf("root", "--base", "b", "--suite", "x", "--suite", "y", "--markdown")),
        )
        assertEquals("archive.zip", ResolverTestSuiteDiffer.DifferOptions.parse(listOf("root", "--textconv", "archive.zip")).textconv)
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteDiffer.DifferOptions.parse(listOf("--worktree", "--head", "HEAD")) }
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteDiffer.DifferOptions.parse(listOf("--base")) }
        assertFailsWith<IllegalArgumentException> { ResolverTestSuiteDiffer.DifferOptions.parse(listOf("root", "other")) }
        assertEquals("resolution-broad", SuiteRevisions.suiteId("a/b/resolution-broad.part2.zip"))
        assertEquals("node", SuiteRevisions.suiteId("node.zip"))
    }

    @Test
    fun `revisions list only suites whose archives changed, including working-tree changes`(
        @TempDir repository: Path,
    ) {
        assumeTrue(gitAvailable(), "git is not installed")
        val resources = repository.resolve("resources")
        val suites = Files.createDirectories(resources.resolve(RESOLVER_TEST_SUITES_RESOURCE_ROOT))
        git(repository, "init", "--quiet")
        Files.write(suites.resolve("$SUITE.zip"), zip(stored))
        Files.write(suites.resolve("steady.zip"), zip(stored))
        commit(repository, "base")
        val batchId = manifest(stored).path("batches").first().path("id").asText()
        Files.write(suites.resolve("$SUITE.zip"), zip(semanticallyChanged(stored, batchId)))
        Files.write(suites.resolve("reformatted.zip"), zip(stored))
        commit(repository, "head")
        Files.write(suites.resolve("reformatted.zip"), zip(reformatted(stored, rehash = true)))
        Files.write(suites.resolve("untracked.zip"), zip(stored))

        val revisions = SuiteRevisions.open(resources)
        val base = revisions.mergeBase("HEAD~1", "HEAD")
        assertEquals(listOf(SUITE, "reformatted"), revisions.changedSuiteIds(base, "HEAD"))
        assertEquals(SuiteStatus.CHANGED, revisions.diff(SUITE, base, "HEAD").status)
        assertEquals(SuiteStatus.ADDED, revisions.diff("reformatted", base, "HEAD").status)
        assertEquals(listOf("reformatted", "untracked"), revisions.changedSuiteIds("HEAD", null))
        assertEquals(SuiteStatus.FORMAT_ONLY, revisions.diff("reformatted", "HEAD", null).status)
        assertEquals(null, revisions.read("untracked", "HEAD"))
    }

    private fun reformatted(
        entries: Map<String, ByteArray>,
        rehash: Boolean,
    ): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        entries.keys.reversed().forEach { name ->
            result[name] =
                when {
                    name == MANIFEST_ENTRY ->
                        manifest(entries).also { manifest ->
                            val batches = (manifest.path("batches") as ArrayNode).reversed()
                            if (rehash) batches.forEach { batch -> (batch as ObjectNode).put("shardSha256", "rehashed") }
                            manifest.set<JsonNode>("batches", mapper.createArrayNode().addAll(batches))
                        }.let(mapper::writeValueAsBytes)
                    name.endsWith(".graphqls.gz") -> gzip(reformattedSdl(gunzipText(entries.getValue(name))))
                    else ->
                        shard(entries, name).also { shard ->
                            val registry = shard.path("registry") as ObjectNode
                            registry.set<JsonNode>("fieldResolvers", mapper.createArrayNode().addAll((registry.path("fieldResolvers") as ArrayNode).reversed()))
                            val queries = (shard.path("queries") as ArrayNode).reversed()
                            queries.forEach { query -> (query as ObjectNode).put("source", query.path("source").asText().replace("\n  ", "\n      ")) }
                            shard.set<JsonNode>("queries", mapper.createArrayNode().addAll(queries))
                        }.let { shard -> gzip(mapper.writeValueAsString(shard)) }
                }
        }
        return result
    }

    private fun reformattedSdl(sdl: String): String =
        sdl.trim().split("\n\n").reversed().joinToString("\n\n\n") { block ->
            val lines = block.lines()
            if (lines.size < 3) block else (listOf(lines.first()) + lines.subList(1, lines.lastIndex).reversed().map { line -> "    ${line.trim()}" } + lines.last()).joinToString("\n")
        }

    private fun semanticallyChanged(
        entries: Map<String, ByteArray>,
        batchId: String,
    ): Map<String, ByteArray> {
        val result = entries.toMutableMap()
        val manifest = manifest(entries)
        val batch = manifest.path("batches").first { batch -> batch.path("id").asText() == batchId } as ObjectNode
        batch.put("shardSha256", "changed")
        result[MANIFEST_ENTRY] = mapper.writeValueAsBytes(manifest)
        val sdlName = sdlEntry(batch.path("schema").asText())
        val sdl = gunzipText(entries.getValue(sdlName))
        val firstBlockWithFields = requireNotNull(Regex("""(?m)^type \w+[^\n{]*\{\n""").find(sdl)) { "No object type in $sdlName" }
        result[sdlName] = gzip(sdl.replaceRange(firstBlockWithFields.range.last + 1, firstBlockWithFields.range.last + 1, "  $ADDED_FIELD\n"))
        val shard = shard(entries, shardEntry(batchId))
        (shard.path("registry").path("fieldResolvers").first() as ObjectNode).put("program", "CHANGED_PROGRAM")
        (shard.path("queries") as ArrayNode).remove(0)
        result[shardEntry(batchId)] = gzip(mapper.writeValueAsString(shard))
        return result
    }

    private fun manifest(entries: Map<String, ByteArray>): ObjectNode = mapper.readTree(entries.getValue(MANIFEST_ENTRY)) as ObjectNode

    private fun shard(
        entries: Map<String, ByteArray>,
        name: String,
    ): ObjectNode = mapper.readTree(gunzipText(entries.getValue(name))) as ObjectNode

    private fun gitAvailable(): Boolean = runCatching { ProcessBuilder("git", "--version").start().waitFor() == 0 }.getOrDefault(false)

    private fun commit(
        repository: Path,
        message: String,
    ) {
        git(repository, "add", "--all")
        git(repository, "-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "commit", "--quiet", "--message", message)
    }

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
        private const val ADDED_FIELD = "addedField: Int"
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
