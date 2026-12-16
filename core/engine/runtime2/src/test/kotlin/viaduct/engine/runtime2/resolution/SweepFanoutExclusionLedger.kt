package viaduct.engine.runtime2.resolution

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** A disk-backed record of the schema batches a sweep excluded, so a rerun or resumed sweep keeps excluding them. */
internal class SweepFanoutExclusionLedger(val path: Path) {
    private val schemaIdByBatchId = linkedMapOf<String, String>().apply {
        if (Files.exists(path)) {
            Files.readAllLines(path).filter(String::isNotBlank).forEach { line ->
                val (batchId, schemaId) = line.split('\t', limit = 2).also { require(it.size == 2) }
                put(batchId, schemaId)
            }
        }
    }

    fun batchIds(): Set<String> = schemaIdByBatchId.keys.toSet()

    fun record(
        batchId: String,
        schemaId: String
    ): Boolean {
        require(batchId.isNotBlank() && schemaId.isNotBlank())
        require(listOf(batchId, schemaId).none { '\t' in it || '\n' in it || '\r' in it })
        if (schemaIdByBatchId.containsKey(batchId)) return false
        val updated = schemaIdByBatchId + (batchId to schemaId)
        Files.createDirectories(path.parent)
        val temporary = path.resolveSibling("${path.fileName}.tmp")
        Files.write(temporary, updated.toSortedMap().map { (id, schema) -> "$id\t$schema" })
        try {
            Files.move(
                temporary,
                path,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary,
                path,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        schemaIdByBatchId[batchId] = schemaId
        return true
    }

    companion object {
        fun forCurrentTest(): SweepFanoutExclusionLedger {
            val outputDirectory =
                System.getenv("TEST_UNDECLARED_OUTPUTS_DIR")?.takeIf(String::isNotBlank)?.let(Path::of)
                    ?: Files.createTempDirectory("resolver-config-sweep-")
            return SweepFanoutExclusionLedger(outputDirectory.resolve("fanout-excluded-schema-ids.txt"))
        }
    }
}
