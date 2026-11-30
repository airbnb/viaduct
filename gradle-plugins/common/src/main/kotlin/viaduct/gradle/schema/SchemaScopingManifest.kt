package viaduct.gradle.schema

import viaduct.apiannotations.ExperimentalApi
import viaduct.scoping.SchemaScoping

@ExperimentalApi
object SchemaScopingManifest {
    fun parse(text: String): SchemaScoping = text.byteInputStream().use { viaduct.scoping.SchemaScopingManifest.parse(it, "schema-scoping manifest") }
}
