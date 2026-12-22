@file:Suppress("MemberVisibilityCanBePrivate")

package viaduct.bootstrap

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.IOException
import java.io.InputStream

/**
 * Stable `apiName` wire value for the default tenant API — the one this engine ships and generates for
 * unless a caller says otherwise.
 *
 * Declared here because it is part of [ExecutionRegistryConfigFile]'s wire format and because engine
 * code legitimately needs to recognize its own default API at runtime (see
 * `RemoteResolverSelection`). It is *not* a registry of every tenant API: `apiName` is deliberately an
 * open string so any other tenant API — including ones built outside this engine — declares its own
 * name in its own module. Do not add names here.
 *
 * Producers that do not depend on this module mirror this literal instead: the `api_name` attr default
 * in the Bazel rule, and the Gradle plugin/build-logic constants — the latter can depend on this module
 * now and should be pointed here.
 */
const val KOTLIN_API_NAME = "kotlin"

enum class InjectionStrategy {
    SE_DEFINED,
    NONE,
}

/**
 * Data model for module index JSON emitted by build tooling (KSP) and consumed by codegen and the engine at runtime.
 *
 * The bootstrapper reads manifests under `META-INF/viaduct/execution-manifest/module/`.
 * Gradle's module plugins place them in a `resolvers/` contribution directory.
 *
 * Identified by the pair `<`[tenantName]`, `[apiName]`>`; [executorFactory] selects how a config is
 * materialized but does not identify it. See [ConfigKey] and
 * `projects/viaduct/oss/impldocs/execution-registry-bootstrap.md`.
 *
 * This is generated build metadata regenerated on every build, not a durable or cross-version wire
 * protocol; see the "Lifecycle and compatibility" section of that doc.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ExecutionRegistryConfigFile(
    /**
     * Version of this wire format, checked by [parse].
     *
     * Defaults to [CURRENT_VERSION] so producers don't need their own copy of the literal — and
     * can't silently drift from it. This exists so a config produced by a stale build (e.g. one
     * that predates a Gradle/Bazel plugin upgrade that changed this shape) fails fast and legibly
     * at parse time instead of being silently misinterpreted downstream.
     */
    val version: String = CURRENT_VERSION,
    /**
     * FQN of the ExecutorFactory implementation used to interpret this config's entries.
     *
     * This is the value side of the configuration map: it determines how [nodes] and [fields] are
     * turned into executors. It is *not* part of the configuration's identity — see [apiName].
     */
    val executorFactory: String,
    /**
     * Slash-separated tenant module name associated with this registry file.
     *
     * The tenant-module half of the `<tenantName, apiName>` configuration key. Nullable only for
     * wire compatibility; `ModuleConfigSource.from` rejects sources that omit it.
     */
    val tenantName: String? = null,
    /**
     * Stable name of the tenant API implementation that produced this config; [KOTLIN_API_NAME] is the
     * engine's default, and every other API declares its own name in its own module.
     *
     * The tenant-API half of the `<tenantName, apiName>` configuration key. This is an open string
     * rather than a closed engine enum so a tenant API built outside this engine can declare its own
     * stable name without an engine change. A tenant may contribute one config per API implementation
     * when those implementations are compatible; such configs differ in this field.
     *
     * Existing producer names are Java identifiers such as `kotlin`, `java`, and `builtin_query_node`.
     * Third-party Gradle plugins use their versionless marker coordinate,
     * `<plugin-id>:<plugin-id>.gradle.plugin`.
     *
     * Nullable only for wire compatibility; `ModuleConfigSource.from` rejects sources that omit it
     * or leave it blank.
     */
    val apiName: String? = null,
    val nodes: List<NodeEntryConfig> = emptyList(),
    val fields: List<FieldEntryConfig> = emptyList(),
    /** FQN of the class annotated with @TenantBootstrapper, or null if none was declared. */
    val bootstrapClass: String? = null,
    /** @GraphQLFragment definitions, carried to runtime to resolve spreads in ctx.query/ctx.mutation strings. */
    val namedFragments: List<String> = emptyList(),
    /** Selects the executor factory's injector. Omission preserves service-defined injection. */
    val injectionStrategy: InjectionStrategy = InjectionStrategy.SE_DEFINED,
) {
    init {
        if (injectionStrategy == InjectionStrategy.NONE) {
            require(bootstrapClass == null) { "injectionStrategy NONE requires bootstrapClass to be omitted or null" }
            require(version == CURRENT_VERSION) { "injectionStrategy NONE requires execution registry version '$CURRENT_VERSION'" }
        }
    }

    companion object {
        /**
         * Current wire-format version for this class. Every producer (KSP-driven assembly, the
         * classic emitter, built-in synthetic configs) should stamp [version] with this constant
         * rather than keeping its own copy. Version 1 is accepted for service-defined injection.
         */
        const val CURRENT_VERSION = "2"

        private const val SERVICE_INJECTION_VERSION = "1"
        private val pluginIdPattern = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")
        private val objectMapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)

        fun requireValidApiName(apiName: String) {
            val isJavaIdentifier = apiName.isNotEmpty() &&
                Character.isJavaIdentifierStart(apiName.first()) && apiName.all(Character::isJavaIdentifierPart)
            val pluginId = apiName.substringBefore(':')
            require(isJavaIdentifier || (pluginIdPattern.matches(pluginId) && apiName == "$pluginId:$pluginId.gradle.plugin")) {
                "apiName must be a valid Java identifier or a versionless Gradle plugin marker coordinate " +
                    "(<plugin-id>:<plugin-id>.gradle.plugin), but was '$apiName'"
            }
        }

        /**
         * Parses one registry config from [inputStream], which this function does not close.
         *
         * Takes a plain [InputStream] rather than an engine-side source abstraction so that this
         * model stays usable from build tooling that has no engine on its classpath.
         *
         * @throws IOException if the stream cannot be read or its JSON cannot be decoded into a config.
         * @throws IllegalArgumentException if the config is absent or its version is unsupported or required but missing.
         */
        fun parse(inputStream: InputStream): ExecutionRegistryConfigFile {
            val document = objectMapper.readTree(inputStream)
            val config = requireNotNull(objectMapper.treeToValue(document, ExecutionRegistryConfigFile::class.java)) {
                "Execution registry config file must contain a JSON object"
            }
            // A v1 reader defaults a missing version and ignores injectionStrategy.
            require(config.injectionStrategy != InjectionStrategy.NONE || document.hasNonNull("version")) {
                "injectionStrategy NONE requires an explicit execution registry version '$CURRENT_VERSION'"
            }
            require(config.version == CURRENT_VERSION || config.version == SERVICE_INJECTION_VERSION) {
                "Execution registry config file version '${config.version}' is not supported by this " +
                    "engine (expected '$CURRENT_VERSION' or service-only '$SERVICE_INJECTION_VERSION'). " +
                    "Regenerate it by re-running the Gradle/Bazel task that assembles it with a compatible Viaduct plugin."
            }
            return config
        }

        fun toJson(config: ExecutionRegistryConfigFile): String = objectMapper.writeValueAsString(config)
    }
}

data class NodeEntryConfig(
    val typeName: String,
    @get:JsonProperty("isBatching") val isBatching: Boolean,
    @get:JsonProperty("isSelective") val isSelective: Boolean,
    /**
     * A string used as a prefix for metrics tags and log-message labels.
     * This string is intended to give developers and operators strong guidance to the specific code implementation of a
     * given executor.
     */
    val attribution: String,
    /**
     * Tenant-API-specific data for this node entry. The engine does not interpret this map;
     * the tenant's ExecutorFactory reads it at bootstrap time.
     */
    val tenantAPIData: Map<String, Any?>,
)

data class FieldEntryConfig(
    val typeName: String,
    val fieldName: String,
    @get:JsonProperty("isBatching") val isBatching: Boolean,
    @get:JsonProperty("isSelective") val isSelective: Boolean,
    /**
     * A string used as a prefix for metrics tags and log-message labels.
     * This string is intended to give developers and operators strong guidance to the specific code implementation of a
     * given executor.
     */
    val attribution: String,
    /**
     * Required object-level selections needed to resolve this field, expressed as a raw fragment string.
     * Optional: many resolvers need no required selections.
     */
    val objectSelections: SelectionsBlockConfig? = null,
    /**
     * Required query-level selections needed to resolve this field (e.g., viewer or other root context).
     * Optional and independent of objectSelections.
     */
    val querySelections: SelectionsBlockConfig? = null,
    /**
     * Tenant-API-specific data for this field entry. The engine does not interpret this map;
     * the tenant's ExecutorFactory reads it at bootstrap time.
     */
    val tenantAPIData: Map<String, Any?>,
)

data class SelectionsBlockConfig(
    /**
     * Raw GraphQL fragment string (e.g., `fragment _ on Type { ... }`).
     * Parsed without schema during executor construction; schema validation happens later as an explicit step.
     */
    val selections: String,
    /**
     * Variables required by `selections` (e.g., for @include/@skip), with tenant-API-specific sourcing rules.
     */
    val variablesProviders: List<VariableProviderEntryConfig> = emptyList(),
)

data class VariableProviderEntryConfig(
    /**
     * Map of variable name -> encoded type expression used by Viaduct (e.g., `Boolean!` encoded as `! Boolean`).
     *
     * Example:
     *   { "includeDetails": "! Boolean" }
     */
    val providedVariables: Map<String, String>,
    /**
     * Tenant-API-specific variable source description.
     *
     * This matches the JSON shape:
     *   "providerVariablesAPIData": { "type": "...", "path": "..." }
     */
    val providerVariablesAPIData: ProviderVariablesAPIData,
)

/**
 * Sealed model for variable providers. The JSON encoding uses a discriminator field:
 *   { "type": "fromArgument" | "fromObjectField", "path": "<...>" }
 */
data class ProviderVariablesAPIData(
    val type: String,
    val path: String
)
