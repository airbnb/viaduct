package viaduct.gradle

import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import viaduct.apiannotations.StableApi
import viaduct.utils.resources.ViaductResourceClaims
import viaduct.utils.resources.ViaductResourcePaths

@StableApi
val Project.viaductSchemaContributions: ViaductSchemaContributions
    get() = extensions.getByType(ViaductSchemaContributions::class.java)

internal open class DefaultViaductResourceContributions(
    private val project: Project,
    private val assembleTask: TaskProvider<Sync>,
    private val category: String,
    private val owner: String,
    private val pattern: String,
    private val onRegister: () -> Unit = {},
) : ViaductResourceContributions {
    private val declarations = ViaductResourceClaims()

    override fun create(
        pluginId: String,
        name: String
    ): ViaductResourceContribution = declare(pluginId, name, false)

    protected fun declare(
        pluginId: String,
        name: String,
        bundled: Boolean
    ): ViaductResourceContribution {
        ViaductResourcePaths.requireId(pluginId)
        ViaductResourcePaths.requireId(name)
        require(!pluginId.equals(ViaductResourcePaths.FRAMEWORK, true)) { "Reserved framework producer: $pluginId" }
        val scope = if (owner == "plugin") "plugin/$pluginId" else owner
        val origin = if (bundled) "source" else "generated/$pluginId"
        val prefix = "viaduct/$category/$scope/$origin/$name"
        declarations.claim("viaduct/$category/$scope/generated/$pluginId/$name/declaration", "$pluginId:$name")
        return object : ViaductResourceContribution {
            override val outputDirectory: Provider<Directory> = project.layout.buildDirectory.dir("viaduct/contributionOutputs/$prefix")

            override fun from(files: FileCollection) {
                onRegister()
                assembleTask.configure {
                    from(files.asFileTree) {
                        include(pattern)
                        into(prefix)
                        includeEmptyDirs = false
                    }
                }
            }
        }
    }
}

internal class DefaultViaductSchemaContributions(
    project: Project,
    assembleTask: TaskProvider<Sync>,
    moduleId: String,
) : DefaultViaductResourceContributions(project, assembleTask, "schema", "module/$moduleId", "**/*.graphqls"), ViaductSchemaContributions

internal class DefaultViaductPluginSchemaContributions(
    project: Project,
    assembleTask: TaskProvider<Sync>,
) : DefaultViaductResourceContributions(project, assembleTask, "schema", "plugin", "**/*.graphqls"), ViaductPluginSchemaContributions {
    override fun bundled(
        pluginId: String,
        name: String
    ): ViaductResourceContribution = declare(pluginId, name, true)
}
