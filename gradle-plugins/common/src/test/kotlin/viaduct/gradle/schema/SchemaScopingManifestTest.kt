package viaduct.gradle.schema

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.apiannotations.ExperimentalApi
import viaduct.scoping.SchemaScoping

@OptIn(ExperimentalApi::class)
class SchemaScopingManifestTest {
    @Test
    fun `public decoder returns the shared scope model`() {
        val model = SchemaScoping(setOf("internal", "public"), mapOf("publicApi" to setOf("public")))
        val encoded = viaduct.scoping.SchemaScopingManifest.encode(model)
        assertEquals(model, SchemaScopingManifest.parse(encoded))
    }

    @Test
    fun `malformed duplicate unsupported and unscoped manifests identify the resource`() {
        listOf("{", "{\"version\":\"2\"}", "{\"version\":\"1\",\"version\":\"1\"}", "{\"version\":\"1\"}").forEach { text ->
            val error = assertThrows(IllegalArgumentException::class.java) { SchemaScopingManifest.parse(text) }
            assertTrue("schema-scoping manifest" in error.message.orEmpty())
        }
    }
}
