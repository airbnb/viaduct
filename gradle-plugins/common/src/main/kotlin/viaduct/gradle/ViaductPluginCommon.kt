package viaduct.gradle

import java.io.File
import java.util.Properties
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileVisitDetails
import org.gradle.api.file.FileVisitor
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.plugins.ide.idea.model.IdeaModel
import org.jetbrains.gradle.ext.settings
import org.jetbrains.gradle.ext.taskTriggers
import viaduct.apiannotations.InternalApi
import viaduct.gradle.shared.BuildFlags
import viaduct.utils.resources.ViaductResourceClaims

@InternalApi
object ViaductPluginCommon {
    fun wireManifestResources(
        project: Project,
        output: FileCollection,
        taskName: String = "generateViaductModuleResources",
    ) {
        project.pluginManager.withPlugin("java") {
            val resourceJar = project.tasks.register(taskName, Jar::class.java) {
                it.archiveClassifier.set(taskName)
                it.setDuplicatesStrategy(org.gradle.api.file.DuplicatesStrategy.FAIL)
                it.from(output) { spec -> spec.into("META-INF") }
                it.setIncludeEmptyDirs(false)
            }
            project.tasks.withType(Jar::class.java).matching { it.name == "jar" || it.name == "shadowJar" }.configureEach {
                it.from(output) { spec -> spec.into("META-INF") }
            }
            project.tasks.named("classes").configure { it.dependsOn(resourceJar) }
            project.configureIdeaIntegration(resourceJar)
            project.extensions.getByType(JavaPluginExtension::class.java).sourceSets.configureEach {
                it.runtimeClasspath += project.files(resourceJar.flatMap { jar -> jar.archiveFile })
            }
        }
    }

    fun validateResourcePaths(task: Sync) {
        val claims = ViaductResourceClaims()
        task.doFirst { claims.clear() }
        task.eachFile { details ->
            claims.claim(details.path, details.file.toString())
        }
    }

    fun schemaArtifactRoot(files: FileCollection): File {
        val roots = mutableSetOf<File>()
        files.asFileTree.visit(object : FileVisitor {
            override fun visitDir(dirDetails: FileVisitDetails) = Unit

            override fun visitFile(fileDetails: FileVisitDetails) {
                var root = fileDetails.file
                repeat(fileDetails.relativePath.segments.size) { root = root.parentFile }
                roots += root
            }
        })
        require(roots.size == 1) { "Expected one central schema artifact root, found $roots" }
        return roots.single()
    }

    fun requireJvmPlugin(project: Project) {
        project.afterEvaluate {
            require(project.configurations.findByName("api") != null && project.configurations.findByName("runtimeOnly") != null) {
                "Viaduct language integration in ${project.path} requires a Java/Kotlin JVM plugin (for example java-library or org.jetbrains.kotlin.jvm)."
            }
        }
    }

    fun manifestJvmArtifactValidator(project: Project): () -> Unit {
        var registered = false
        var evaluated = project.state.executed
        val validate = {
            require(project.extensions.findByType(JavaPluginExtension::class.java)?.sourceSets?.findByName("main") != null) {
                "Viaduct manifest contributions in ${project.path} require a main JVM source set and owning JAR. Apply a JVM plugin."
            }
        }
        if (!evaluated) {
            project.afterEvaluate {
                evaluated = true
                if (registered) validate()
            }
        }
        return {
            registered = true
            if (evaluated) validate()
        }
    }

    @OptIn(viaduct.apiannotations.ExperimentalApi::class)
    fun schemaScopingFiles(
        project: Project,
        topology: ViaductApplicationTopology,
        application: Configuration,
    ): FileCollection {
        val local = project.configurations.dependencyScope("viaductSchemaScopingDependencies")
        val incoming = project.configurations.resolvable("viaductSchemaScopingIn") {
            it.extendsFrom(local.get())
            it.isTransitive = false
            if (topology.applicationProjectPath != project.path) {
                it.extendsFrom(application)
                it.attributes { attributes ->
                    attributes.attribute(ViaductArtifacts.KIND, ViaductArtifacts.SCHEMA_SCOPING)
                    attributes.attribute(org.gradle.api.attributes.Usage.USAGE_ATTRIBUTE, project.objects.named(org.gradle.api.attributes.Usage::class.java, ViaductArtifacts.USAGE))
                }
            }
        }
        if (topology.applicationProjectPath == project.path) {
            project.configurations.matching { it.name == "viaductSchemaScoping" }.all { outgoing ->
                project.dependencies.add(local.name, project.files(outgoing.outgoing.artifacts.files))
            }
        }
        val prepared = project.tasks.register("prepareViaductSchemaScopingManifest", Sync::class.java) { task ->
            task.from(incoming) { it.include("**/*.json") }
            task.into(project.layout.buildDirectory.dir("viaduct/schemaScopingInput"))
            task.setIncludeEmptyDirs(false)
            validateResourcePaths(task)
            task.doLast {
                val manifests = task.destinationDir.walkTopDown().filter { it.isFile && it.extension == "json" }.toList()
                require(manifests.size <= 1) { "Expected at most one schema-scoping manifest, found $manifests" }
                manifests.singleOrNull()?.let { file ->
                    file.inputStream().use { viaduct.scoping.SchemaScopingManifest.parse(it, file.toString()) }
                }
            }
        }
        return project.files(prepared.map { it.destinationDir }).asFileTree.matching { it.include("**/*.json") }
    }

    val VIADUCT_KIND: Attribute<String> =
        Attribute.of("viaduct.kind", String::class.java)

    object Kind {
        const val SCHEMA_PARTITION = "schema-partition"
        const val SCHEMA_BASE_CONTRIBUTION = "schemabase-contribution"
        const val CENTRAL_SCHEMA = "central-schema"
    }

    /** Fixed package for generated Java GRT types. Mirrors the Kotlin convention of a single shared GRT package. */
    const val JAVA_GRT_PACKAGE = "viaduct.java.grts"

    object Configs {
        /** Root/app: dependency bucket for Viaduct module projects used by this application. */
        const val VIADUCT_MODULES = "viaductModules"

        /** Root/app: resolvable configuration that modules add their schema partitions to. */
        const val ALL_SCHEMA_PARTITIONS_INCOMING = "viaductAllSchemaPartitionsIn"

        const val ALL_SCHEMA_CONTRIBUTIONS_INCOMING = "viaductAllSchemaContributionsIn"

        /** Root/app: consumable configuration for the central schema file. */
        const val CENTRAL_SCHEMA_OUTGOING = "viaductCentralSchema"

        /** Module: consumable configuration for a modules schema partition. */
        const val SCHEMA_PARTITION_OUTGOING = "viaductSchemaPartition"

        const val SCHEMA_CONTRIBUTIONS_OUTGOING = "viaductSchemaContributions"

        /** Module: dependency bucket for the Viaduct application project that owns this module. */
        const val VIADUCT_APPLICATION = "viaductApplication"

        /** Module: resolvable configuration for the central schema file. */
        const val CENTRAL_SCHEMA_INCOMING = "viaductCentralSchemaIn"

        /** Module: resolvable configuration for the Kotlin GRT jar. */
        const val GRT_CLASSES_KOTLIN_INCOMING = "viaductKotlinGRTClassesIn"

        /** Module: resolvable configuration for the Java GRT jar. */
        const val GRT_CLASSES_JAVA_INCOMING = "viaductJavaGRTClassesIn"
    }

    /**
     * Reads the plugin version from `viaduct-plugin-version.properties`, which is written at
     * build time by `processResources` and is present both in published JARs and in the
     * compiled-resources directory used by Gradle TestKit's `withPluginClasspath()`.
     */
    fun pluginVersion(pluginClass: Class<*>): String {
        val props = Properties()
        pluginClass.getResourceAsStream("/viaduct-plugin-version.properties")
            ?.use { props.load(it) }
        return requireNotNull(props.getProperty("version")) {
            "viaduct-plugin-version.properties not found or has no 'version' key. This is a packaging bug."
        }
    }

    /**
     * Creates (or retrieves) a resolvable tool-classpath Configuration backed by a single
     * Maven coordinate with [defaultDependencies]. Consumer projects may override the default
     * artifact by adding dependencies to the configuration explicitly.
     *
     * In composite builds Gradle auto-substitutes the coordinate with the local project.
     * In external builds it resolves from whatever repository the consumer has configured.
     */
    fun Project.createOrGetToolClasspath(
        configurationName: String,
        notation: String
    ): Configuration {
        val existing = configurations.findByName(configurationName)
        if (existing != null) return existing
        return configurations.create(configurationName).apply {
            setCanBeConsumed(false)
            setCanBeResolved(true)
            defaultDependencies { deps ->
                deps.add(project.dependencies.create(notation))
            }
        }
    }

    /** Codegen tool classpath: resolves `com.airbnb.viaduct:buildtime`. */
    fun Project.createOrGetCodegenClasspath(pluginVersion: String): Configuration = createOrGetToolClasspath("viaductCodegenClasspath", "com.airbnb.viaduct:buildtime:$pluginVersion")

    /** Java codegen tool classpath: `com.airbnb.viaduct:javaapi-buildtime:$pluginVersion`. */
    fun Project.createOrGetJavaCodegenClasspath(pluginVersion: String): Configuration = createOrGetToolClasspath("viaductJavaCodegenClasspath", "com.airbnb.viaduct:javaapi-buildtime:$pluginVersion")

    /**
     * Compile classpath for the generated Java GRT sources: `com.airbnb.viaduct:javaapi-api:$pluginVersion`.
     * Needed because javac on the generated GRT sources must resolve `JavaInputBase`/`JavaObjectBase`.
     */
    fun Project.createOrGetJavaGRTCompileClasspath(pluginVersion: String): Configuration = createOrGetToolClasspath("viaductJavaGRTCompileClasspath", "com.airbnb.viaduct:javaapi-api:$pluginVersion")

    fun Project.configureIdeaIntegration(generateGRTsTask: TaskProvider<*>) {
        pluginManager.withPlugin("org.jetbrains.gradle.plugin.idea-ext") {
            val ideaExtension = extensions.findByType(IdeaModel::class.java)
            ideaExtension?.project?.settings {
                taskTriggers {
                    beforeSync(generateGRTsTask)
                    beforeBuild(generateGRTsTask)
                }
            }
        }
    }

    /**
     * Default build flags used across Viaduct code generation tasks.
     */
    val DEFAULT_BUILD_FLAGS: Map<String, String> = BuildFlags.DEFAULT

    /**
     * Generates the content for a Viaduct build flags file in .bzl format.
     */
    fun buildFlagFileContent(flags: Map<String, String>): String = BuildFlags.toFileContent(flags)

    fun Project.validateApplicationProjectPlacement(): ViaductApplicationTopology {
        val topology = requireViaductTopology("Viaduct application conventions")
        if (!topology.isApplicationProject(path)) {
            throw GradleException(
                "Project ${prettyPath()} cannot apply 'Viaduct application conventions' " +
                    "because the Viaduct settings topology declares it as a module of application " +
                    "'${topology.applicationProjectPath}', not as an application project.",
            )
        }
        return topology
    }

    fun Project.validateModuleProjectPlacement(requester: String): ViaductApplicationTopology {
        val topology = requireViaductTopology(requester)
        if (!topology.isModuleProject(path)) {
            throw GradleException(
                "Project ${prettyPath()} cannot apply '$requester' because the Viaduct settings " +
                    "topology declares it as an application project, not as a module project. " +
                    "For a self-contained application module, add includeModule { project(\"$path\") } " +
                    "to the includeViaductApplication declaration.",
            )
        }
        return topology
    }

    fun Project.requireModuleLanguageBinding(language: ViaductGRTLanguage) {
        val topology = validateModuleProjectPlacement(language.modulePluginId)
        if (language.settingsPluginId !in topology.enabledPluginIds) {
            throw GradleException(
                "Project ${prettyPath()} requires the Viaduct ${language.configurationPrefix} language binding " +
                    "for application '${topology.applicationProjectPath}'. " +
                    "Add usePlugin(\"${language.settingsPluginId}\") to that application's " +
                    "includeViaductApplication block in settings.gradle.kts.",
            )
        }
    }

    fun Project.requireViaductTopology(requester: String): ViaductApplicationTopology =
        requireViaductTopologyService().topologyFor(path)
            ?: throw GradleException(
                "Project ${prettyPath()} applies '$requester' but is not declared in the Viaduct " +
                    "settings topology. Apply 'com.airbnb.viaduct.settings-gradle-plugin' in " +
                    "settings.gradle.kts and declare the project with includeViaductApplication { ... }.",
            )

    fun Project.requireViaductTopologyModuleProjectPaths(): Set<String> {
        val service = requireViaductTopologyService()
        return service.moduleProjectPaths()
    }

    private fun Project.requireViaductTopologyService(): ViaductTopologyService {
        val registration = gradle.sharedServices.registrations.findByName(ViaductTopologyService.NAME)
            ?: throw GradleException(
                "Viaduct settings topology is required but shared service " +
                    "'${ViaductTopologyService.NAME}' is not registered. Apply " +
                    "'com.airbnb.viaduct.settings-gradle-plugin' in settings.gradle.kts and declare " +
                    "the Viaduct application topology with includeViaductApplication { ... }.",
            )

        return registration.service.get() as ViaductTopologyService
    }

    fun Project.prettyPath(): String = if (path == ":") ": (root)" else path
}
