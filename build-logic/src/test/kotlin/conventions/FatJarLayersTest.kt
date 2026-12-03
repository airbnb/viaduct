package conventions

import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FatJarLayersTest {
    @Test
    fun `count the classes outside the allowed packages`(
        @TempDir dir: Path
    ) {
        val jar = dir.resolve("fat.jar").toFile()
        ZipOutputStream(jar.outputStream()).use { zip ->
            listOf(
                "Root.class",
                "kotlin/Unit.class",
                "kotlinx/coroutines/Job.class",
                "kotlinx/coroutines/Deferred.class",
                "viaduct/shaded/guava/Lists.class",
                "META-INF/versions/11/org/stray/Stray.class",
                "module-info.class",
                "META-INF/versions/9/module-info.class",
                "META-INF/services/Some.class",
                "org/stray/readme.txt",
            ).forEach {
                zip.putNextEntry(ZipEntry(it))
                zip.closeEntry()
            }
        }

        assertEquals(
            mapOf("" to 1, "kotlinx.coroutines" to 2, "org.stray" to 1),
            unexpectedPackages(jar, listOf("viaduct", "kotlin"))
        )
    }

    @Test
    fun `count the unrelocated third-party classes that name a shaded package`(
        @TempDir dir: Path
    ) {
        val jar = dir.resolve("fat.jar").toFile()
        ZipOutputStream(jar.outputStream()).use { zip ->
            mapOf(
                "graphql/ExecutionInput.class" to "()Lviaduct/shaded/dataloader/DataLoaderRegistry;",
                "graphql/schema/GraphQLSchema.class" to "Lgraphql/schema/GraphQLType;",
                "kotlin/reflect/JvmAnnotationNames.class" to "viaduct.shaded.jspecify.annotations.Nullable",
                "META-INF/versions/9/graphql/Versioned.class" to "Lviaduct/shaded/dataloader/DataLoader;",
                "viaduct/codegen/Gen.class" to "Lviaduct/shaded/guava/Lists;",
                "viaduct/shaded/guava/Lists.class" to "Lviaduct/shaded/guava/Sets;",
                "org/stray/Stray.class" to "Lviaduct/shaded/guava/Lists;",
            ).forEach { (name, constant) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(constant.toByteArray())
                zip.closeEntry()
            }
        }

        assertEquals(
            mapOf("graphql" to 2, "kotlin.reflect" to 1),
            classesNamingShadedPackages(jar, listOf("kotlin", "graphql"))
        )
    }
}
