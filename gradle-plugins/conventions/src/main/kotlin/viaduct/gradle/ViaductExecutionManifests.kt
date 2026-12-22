package viaduct.gradle

import viaduct.apiannotations.StableApi
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.KOTLIN_API_NAME
import viaduct.gradle.task.AssembleTenantModuleConfigFileTask
import viaduct.graphql.schema.SchemaProvenance
import viaduct.utils.resources.ViaductResourcePaths

@StableApi
object ViaductExecutionManifests {
    const val APPLICATION_OWNER = "viaduct.application"

    fun moduleOwner(layout: ViaductModulePackageLayout): String = SchemaProvenance.moduleNameFromId(ViaductModulePluginSupport.schemaModuleId(layout))

    fun apiName(pluginId: String): String {
        ViaductResourcePaths.requireId(pluginId)
        require(!pluginId.equals(ViaductResourcePaths.FRAMEWORK, true)) { "Reserved framework producer: $pluginId" }
        val apiName = when (pluginId) {
            ViaductResourcePaths.KOTLIN_GENERATOR -> KOTLIN_API_NAME
            ViaductResourcePaths.JAVA_GENERATOR -> AssembleTenantModuleConfigFileTask.JAVA_API_NAME
            else -> "$pluginId:$pluginId.gradle.plugin"
        }
        ExecutionRegistryConfigFile.requireValidApiName(apiName)
        return apiName
    }
}
