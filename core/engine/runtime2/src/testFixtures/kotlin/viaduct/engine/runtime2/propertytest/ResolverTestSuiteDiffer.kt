package viaduct.engine.runtime2.propertytest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/** Reports how the stored resolver test suites changed between two revisions, comparing their GraphQL and registry content rather than archive bytes. */
object ResolverTestSuiteDiffer {
    private const val USAGE =
        "Usage: ResolverTestSuiteDiffer <resources-root> [--base <rev>] [--head <rev> | --worktree] [--suite <suite-id>]... [--markdown] [--output <path>]\n" +
            "       ResolverTestSuiteDiffer [<resources-root>] --textconv <archive>\n" +
            "  --base defaults to the merge base of the head with origin/master (or origin/main); --head defaults to HEAD.\n" +
            "  --suite prints that suite's batch and schema drill-down; --markdown prints a summary with every suite's drill-down for a PR comment."

    @JvmStatic
    fun main(args: Array<String>) {
        val options = DifferOptions.parse(args.toList())
        val output =
            options.textconv?.let { archive -> textconv(Files.readAllBytes(workspaceRelativePath(archive))) }
                ?: run {
                    val revisions = SuiteRevisions.open(workspaceRelativePath(requireNotNull(options.resourcesRoot) { USAGE }))
                    val head = if (options.worktree) null else options.head ?: "HEAD"
                    val base = revisions.mergeBase(options.base ?: revisions.defaultBase(), head ?: "HEAD")
                    val diffs = revisions.changedSuiteIds(base, head).map { suiteId -> revisions.diff(suiteId, base, head) }
                    val unknown = options.suites - diffs.map(SuiteDiff::id).toSet()
                    require(unknown.isEmpty()) { "Suites $unknown did not change between ${options.base ?: base} and ${head ?: "the working tree"}" }
                    val labels = RevisionLabels.of(options.base, base, head)
                    if (options.markdown) renderMarkdown(labels, diffs) else renderText(labels, diffs, options.suites)
                }
        options.output?.let { path ->
            val resolved = workspaceRelativePath(path)
            resolved.toAbsolutePath().parent?.let(Files::createDirectories)
            Files.writeString(resolved, output)
            println("wrote $resolved")
        } ?: print(output)
    }

    data class DifferOptions(
        val resourcesRoot: String? = null,
        val base: String? = null,
        val head: String? = null,
        val worktree: Boolean = false,
        val suites: Set<String> = emptySet(),
        val markdown: Boolean = false,
        val output: String? = null,
        val textconv: String? = null,
    ) {
        companion object {
            fun parse(args: List<String>): DifferOptions {
                var options = DifferOptions()
                val remaining = args.iterator()

                fun value(option: String): String = if (remaining.hasNext()) remaining.next() else throw IllegalArgumentException("$option needs a value\n$USAGE")
                while (remaining.hasNext()) {
                    options =
                        when (val arg = remaining.next()) {
                            "--base" -> options.copy(base = value(arg))
                            "--head" -> options.copy(head = value(arg))
                            "--worktree" -> options.copy(worktree = true)
                            "--suite" -> options.copy(suites = options.suites + value(arg))
                            "--markdown" -> options.copy(markdown = true)
                            "--output" -> options.copy(output = value(arg))
                            "--textconv" -> options.copy(textconv = value(arg))
                            else -> {
                                require(!arg.startsWith("--") && options.resourcesRoot == null) { "Unexpected argument $arg\n$USAGE" }
                                options.copy(resourcesRoot = arg)
                            }
                        }
                }
                require(!(options.worktree && options.head != null)) { "--worktree and --head are exclusive\n$USAGE" }
                return options
            }
        }
    }
}

data class RevisionLabels(
    val base: String,
    val head: String,
) {
    companion object {
        fun of(
            requestedBase: String?,
            mergeBase: String,
            head: String?,
        ): RevisionLabels = RevisionLabels(requestedBase ?: "merge base ${mergeBase.take(12)}", head ?: "working tree")
    }
}

/** Reads suite archives at git revisions, or from the working tree when the revision is null. */
class SuiteRevisions private constructor(
    private val repository: Path,
    private val resourcesRoot: Path,
) {
    private val resourcesPath: String = repository.relativize(resourcesRoot).joinToString("/")
    private val suitesPath: String = "$resourcesPath/$RESOLVER_TEST_SUITES_RESOURCE_ROOT"

    fun defaultBase(): String =
        DEFAULT_BASES.firstOrNull { candidate -> git("rev-parse", "--verify", "--quiet", "$candidate^{commit}", allowFailure = true) != null }
            ?: throw IllegalArgumentException("Neither ${DEFAULT_BASES.joinToString(" nor ")} exists; pass --base")

    fun mergeBase(
        base: String,
        head: String,
    ): String = text("merge-base", base, head).trim()

    fun changedSuiteIds(
        base: String,
        head: String?,
    ): List<String> {
        val changed =
            if (head == null) {
                paths("diff", "-z", "--name-only", base, "--", suitesPath) + paths("ls-files", "-z", "--others", "--exclude-standard", "--", suitesPath)
            } else {
                paths("diff", "-z", "--name-only", base, head, "--", suitesPath)
            }
        return suiteIdsOf(changed)
    }

    fun suiteIds(revision: String?): List<String> {
        val names =
            if (revision == null) {
                val suites = resourcesRoot.resolve(RESOLVER_TEST_SUITES_RESOURCE_ROOT)
                if (Files.isDirectory(suites)) Files.list(suites).use { files -> files.map { file -> file.fileName.toString() }.toList() } else emptyList()
            } else {
                paths("ls-tree", "-z", "--name-only", revision, "--", "$suitesPath/")
            }
        return suiteIdsOf(names)
    }

    private fun suiteIdsOf(paths: List<String>): List<String> = paths.filter { path -> path.endsWith(".zip") }.map(::suiteId).distinct().sorted()

    fun diff(
        suiteId: String,
        base: String,
        head: String?,
    ): SuiteDiff = ResolverTestSuiteDiff.diff(suiteId, read(suiteId, base)?.let(::StoredSuiteContent), read(suiteId, head)?.let(::StoredSuiteContent))

    fun read(
        suiteId: String,
        revision: String?,
    ): Map<String, ByteArray>? {
        val readPart: (String) -> ByteArray? =
            if (revision == null) {
                { resource -> resourcesRoot.resolve(resource).takeIf(Files::exists)?.let(Files::readAllBytes) }
            } else {
                { resource -> git("cat-file", "blob", "$revision:$resourcesPath/$resource", allowFailure = true) }
            }
        val firstPart = suiteArchiveResource(suiteId)
        val first = readPart(firstPart) ?: return null
        return readResolverTestSuiteParts(suiteId) { resource -> if (resource == firstPart) first else readPart(resource) }
    }

    private fun paths(vararg args: String): List<String> = text(*args).split('\u0000').filter(String::isNotEmpty)

    private fun text(vararg args: String): String = requireNotNull(git(*args)).decodeToString()

    private fun git(
        vararg args: String,
        allowFailure: Boolean = false,
    ): ByteArray? = runGit(repository, args.toList(), allowFailure)

    companion object {
        private val DEFAULT_BASES = listOf("origin/master", "origin/main")

        fun open(resourcesRoot: Path): SuiteRevisions {
            val real = resourcesRoot.toRealPath()
            val repository = Path.of(requireNotNull(runGit(real, listOf("rev-parse", "--show-toplevel"))).decodeToString().trim()).toRealPath()
            return SuiteRevisions(repository, real)
        }

        fun suiteId(path: String): String = path.substringAfterLast('/').removeSuffix(".zip").replace(PART_SUFFIX, "")

        private val PART_SUFFIX = Regex("""\.part\d+$""")
    }
}

private fun runGit(
    directory: Path,
    args: List<String>,
    allowFailure: Boolean = false,
): ByteArray? {
    val process =
        ProcessBuilder(listOf("git", "-C", directory.toString()) + args)
            .redirectError(if (allowFailure) ProcessBuilder.Redirect.DISCARD else ProcessBuilder.Redirect.INHERIT)
            .start()
    val output = process.inputStream.use { stream -> stream.readAllBytes() }
    val exit = process.waitFor()
    return when {
        exit == 0 -> output
        allowFailure -> null
        else -> throw IllegalStateException("git ${args.joinToString(" ")} exited with $exit")
    }
}

internal val STATUS_LABELS =
    mapOf(
        SuiteStatus.ADDED to "added",
        SuiteStatus.REMOVED to "removed",
        SuiteStatus.CHANGED to "changed",
        SuiteStatus.FORMAT_ONLY to "format only",
    )

private val SUMMARY_COLUMNS = listOf("suite", "status", "batches", "schemas", "types", "fields", "queries", "registry", "generations")

private fun SuiteDiff.summaryRow(): List<String> = listOf(id, STATUS_LABELS.getValue(status), "$batches", "$schemas", "$types", "$fields", "$queries", "$registry", "$generations")

private const val SUMMARY_LEGEND =
    "Counts are +added -removed ~changed. Types and fields compare the schemas of batches stored on both sides; queries and registry entries include those of added and removed batches."

fun renderText(
    labels: RevisionLabels,
    diffs: List<SuiteDiff>,
    selected: Set<String> = emptySet(),
): String =
    buildString {
        appendLine("Resolver test suite changes: ${labels.base} -> ${labels.head}")
        if (diffs.isEmpty()) {
            appendLine("No suite archives changed.")
            return@buildString
        }
        val rows = listOf(SUMMARY_COLUMNS) + diffs.map(SuiteDiff::summaryRow)
        val widths = SUMMARY_COLUMNS.indices.map { column -> rows.maxOf { row -> row[column].length } }
        rows.forEach { row -> appendLine(row.mapIndexed { column, cell -> cell.padEnd(widths[column]) }.joinToString("  ").trimEnd()) }
        appendLine()
        appendLine(SUMMARY_LEGEND)
        diffs.filter { diff -> diff.id in selected }.forEach { diff ->
            appendLine()
            append(renderDrillDown(diff))
        }
    }

// GitHub rejects comments over 65,536 characters.
private const val MARKDOWN_BUDGET = 60_000

fun renderMarkdown(
    labels: RevisionLabels,
    diffs: List<SuiteDiff>,
): String =
    buildString {
        appendLine("### Resolver test suite changes")
        appendLine()
        appendLine("`${labels.base}` → `${labels.head}`: ${diffs.size} suite archive${if (diffs.size == 1) "" else "s"} changed")
        if (diffs.isEmpty()) return@buildString
        appendLine()
        appendLine(SUMMARY_COLUMNS.joinToString(" | ", "| ", " |"))
        appendLine(SUMMARY_COLUMNS.joinToString(" | ", "| ", " |") { "---" })
        diffs.forEach { diff -> appendLine(diff.summaryRow().mapIndexed { column, cell -> if (column == 0) "`$cell`" else cell }.joinToString(" | ", "| ", " |")) }
        appendLine()
        appendLine(SUMMARY_LEGEND)
        val shown = diffs.filter { diff -> diff.status != SuiteStatus.FORMAT_ONLY }
        val truncated = mutableListOf<String>()
        shown.forEachIndexed { index, diff ->
            val opening = "\n<details><summary><code>${diff.id}</code>: ${STATUS_LABELS.getValue(diff.status)}</summary>\n\n```diff\n"
            val closing = "```\n</details>\n"
            // Later suites keep an even share of what remains, so one large suite cannot crowd out the rest.
            val share = (MARKDOWN_BUDGET - length) / (shown.size - index) - opening.length - closing.length - TRUNCATION_NOTE_BYTES
            val body = renderDrillDown(diff, registryEntries = false).replace("```", "'''")
            append(opening)
            if (body.length <= share) {
                append(body)
            } else {
                val kept = body.take(maxOf(share, 0)).substringBeforeLast('\n', "")
                append(if (kept.isEmpty()) "" else "$kept\n")
                appendLine("... ${body.lines().size - kept.lines().size} more lines")
                truncated += diff.id
            }
            append(closing)
        }
        if (truncated.isNotEmpty()) {
            appendLine()
            appendLine("Drill-downs truncated for length: ${truncated.joinToString { id -> "`$id`" }}; run `diff_resolver_test_suites --suite <id>` for the full diff.")
        }
    }

private const val TRUNCATION_NOTE_BYTES = 40

/** [registryEntries] lists the registry entries each changed batch adds, removes, or changes. */
fun renderDrillDown(
    diff: SuiteDiff,
    registryEntries: Boolean = true,
): String =
    buildString {
        appendLine("== ${diff.id}: ${STATUS_LABELS.getValue(diff.status)}")
        if (diff.status == SuiteStatus.FORMAT_ONLY) {
            appendLine("The archives differ only in formatting, ordering, or content hashes.")
            return@buildString
        }
        if (diff.settings.isNotEmpty()) {
            appendLine("settings:")
            diff.settings.forEach { setting -> appendLine("  ~ $setting") }
        }
        if (diff.batchDiffs.isNotEmpty()) {
            appendLine("batches:")
            diff.batchDiffs.forEach { batch ->
                appendLine("  ${batch.kind.symbol} ${batch.id}  ${batch.describe()}")
                if (registryEntries && batch.kind == ChangeKind.CHANGED) batch.registry.forEach { entry -> appendLine("      ${entry.kind.symbol} ${entry.key}") }
            }
        }
        if (diff.schemaDiffs.isNotEmpty()) appendLine("schemas:")
        diff.schemaDiffs.forEach { pair ->
            val batches = if (pair.batchIds.isEmpty()) "no batch" else pair.batchIds.joinToString()
            val title =
                when {
                    pair.base == null -> "added schema ($batches)"
                    pair.head == null -> "removed schema ($batches)"
                    else -> "changed schema ($batches)"
                }
            appendLine("--- $title")
            unifiedDiff(pair.base?.text?.lines().orEmpty().dropLastWhile(String::isEmpty), pair.head?.text?.lines().orEmpty().dropLastWhile(String::isEmpty))
                .forEach(::appendLine)
        }
    }

internal fun BatchDiff.describe(): String =
    buildList {
        when {
            schema != null -> add("schema $baseSchemaId -> $headSchemaId (types ${schema.types}, fields ${schema.fields})")
            kind != ChangeKind.CHANGED -> add("schema ${headSchemaId ?: baseSchemaId}")
        }
        if (schemaMetadataChanged) add("schema metadata changed")
        if (provenanceChanged) add("generation or pool batch changed")
        if (!queries.isEmpty()) add("queries $queries")
        registry.counts().takeUnless(ChangeCounts::isEmpty)?.let { counts -> add("registry $counts") }
    }.joinToString("; ")

/** A line diff of [base] to [head] with [context] unchanged lines around each change, each run of shown lines starting with `@@`. */
fun unifiedDiff(
    base: List<String>,
    head: List<String>,
    context: Int = 3,
): List<String> {
    val common = Array(base.size + 1) { IntArray(head.size + 1) }
    for (i in base.indices.reversed()) {
        for (j in head.indices.reversed()) {
            common[i][j] = if (base[i] == head[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
    }
    val lines = mutableListOf<String>()
    var i = 0
    var j = 0
    while (i < base.size || j < head.size) {
        when {
            i < base.size && j < head.size && base[i] == head[j] -> lines += " ${base[i++]}".also { j++ }
            i < base.size && (j == head.size || common[i + 1][j] >= common[i][j + 1]) -> lines += "-${base[i++]}"
            else -> lines += "+${head[j++]}"
        }
    }
    val changed = lines.indices.filter { index -> !lines[index].startsWith(" ") }
    val shown = BooleanArray(lines.size)
    for (index in changed) {
        for (near in maxOf(0, index - context)..minOf(lines.lastIndex, index + context)) shown[near] = true
    }
    return lines.indices.filter { index -> shown[index] }.flatMap { index -> if (index == 0 || !shown[index - 1]) listOf("@@", lines[index]) else listOf(lines[index]) }
}

/** One archive part as sorted, normalized text, for a git `textconv` diff driver; parts are read independently, so entries are not joined across parts. */
fun textconv(archive: ByteArray): String =
    buildString {
        val entries = readResolverTestSuiteArchive(archive)
        entries.keys.sorted().forEach { name ->
            val bytes = entries.getValue(name)
            appendLine("=== $name")
            when {
                name == MANIFEST_ENTRY -> appendLine(prettyJson(sortedManifest(jsonMapper.readTree(bytes))))
                name.endsWith(".graphqls.gz") -> append(CanonicalSchema.parse(gunzipText(bytes)).text)
                name.endsWith(".json.gz") -> appendShard(jsonMapper.readTree(gunzipText(bytes)))
                else -> appendLine("(${bytes.size} bytes)")
            }
        }
    }

private fun StringBuilder.appendShard(shard: JsonNode) {
    shard.fields().asSequence().filter { (name, _) -> name !in setOf("registry", "queries") }.sortedBy { (name, _) -> name }.forEach { (name, value) ->
        appendLine("$name: ${compactJson(value)}")
    }
    registryEntries(shard.path("registry")).forEach { (key, value) -> appendLine("registry $key: ${compactJson(value)}") }
    queryEntries(shard.path("queries")).values.forEach { query ->
        appendLine("query:")
        query.path("source").asText().lines().forEach { line -> appendLine("  $line") }
        val rest = (query.deepCopy<JsonNode>() as ObjectNode).apply { remove("source") }
        appendLine("  ${compactJson(rest)}")
    }
}

private fun sortedManifest(manifest: JsonNode): JsonNode =
    (manifest.deepCopy<JsonNode>() as ObjectNode).apply {
        listOf("generations", "schemas", "batches").forEach { collection ->
            get(collection)?.takeIf(JsonNode::isArray)?.let { items ->
                set<JsonNode>(collection, arrayNode().addAll(items.sortedBy { item -> item.path("id").asText() }))
            }
        }
    }
