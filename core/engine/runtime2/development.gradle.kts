val sourceSets = extensions.getByType<SourceSetContainer>()

fun positiveBenchmarkCount(
    property: String,
    defaultCount: Int,
): Provider<Int> =
    providers.gradleProperty(property).orElse(defaultCount.toString()).map { configured ->
        requireNotNull(configured.toIntOrNull()?.takeIf { it > 0 }) {
            "$property must be a positive integer: $configured"
        }
    }

/** Number of JMH clients in the parallel benchmark; -PbenchmarkClientCount defaults to 8 independently of engine workers. */
val benchmarkClientCount = positiveBenchmarkCount("benchmarkClientCount", defaultCount = 8)

/** Fixed initial and maximum heap size for benchmark forks; does not change Gradle's heap. */
val benchmarkHeapSize = "4g"

fun JavaExec.configureBenchmark(defaultCount: Int = 8) {
    group = "benchmark"
    val benchmarkJar = tasks.named<org.gradle.jvm.tasks.Jar>("jmhJar")
    dependsOn(benchmarkJar)
    classpath = files(benchmarkJar.flatMap { it.archiveFile })
    mainClass.set("org.openjdk.jmh.Main")
    inputs.property("benchmarkWorkerCount", positiveBenchmarkCount("benchmarkWorkerCount", defaultCount))
    inputs.property("benchmarkProcessorCount", positiveBenchmarkCount("benchmarkProcessorCount", defaultCount))
    outputs.upToDateWhen { false }
}

fun JavaExec.benchmarkArguments(
    arguments: List<String>,
    additionalJvmArguments: List<String> = emptyList(),
) {
    val configuredInputs = inputs.properties
    val workers = configuredInputs.getValue("benchmarkWorkerCount") as Int
    val processors = configuredInputs.getValue("benchmarkProcessorCount") as Int
    val launcherProcessors = Runtime.getRuntime().availableProcessors()
    val forkArguments = listOf(
        "-Xms$benchmarkHeapSize",
        "-Xmx$benchmarkHeapSize",
        "-XX:+AlwaysPreTouch",
        "-XX:+UseG1GC",
        "-XX:ActiveProcessorCount=$processors",
        "-Dkotlinx.coroutines.scheduler.core.pool.size=$workers",
        "-Dkotlinx.coroutines.scheduler.max.pool.size=$workers",
        "-XX:+UnlockDiagnosticVMOptions",
        "-XX:+DebugNonSafepoints",
    )
    val reportDirectory = layout.buildDirectory.dir("reports/resolver-benchmarks").get().asFile
    reportDirectory.mkdirs()
    val resultFile = java.nio.file.Files.createTempDirectory(reportDirectory.toPath(), "$name-").resolve("results.json")
    val encodedJvmArguments = (forkArguments + additionalJvmArguments).joinToString(" ") { argument ->
        require('"' !in argument) { "JMH JVM arguments cannot contain double quotes." }
        "\"$argument\""
    }
    setArgs(
        arguments + listOf(
            "-foe",
            "true",
            "-rf",
            "json",
            "-rff",
            resultFile.toString(),
            "-jvmArgsAppend",
            encodedJvmArguments,
        ),
    )
    logger.lifecycle(
        "JMH workers={}, processors={}, launcherProcessors={}, heap={}, profiling metadata=true",
        workers,
        processors,
        launcherProcessors,
        benchmarkHeapSize,
    )
    if (workers > launcherProcessors || processors > launcherProcessors) {
        logger.warn(
            "JMH configuration exceeds launcher-visible CPUs: workers={}, processors={}, launcherProcessors={}. Counts are unchanged.",
            workers,
            processors,
            launcherProcessors,
        )
    }
    logger.lifecycle("JMH JSON results: {}", resultFile)
    val launchArguments = listOf(javaLauncher.get().executablePath.asFile.absolutePath) + allJvmArgs +
        listOf("-cp", classpath.asPath, mainClass.get()) + args.orEmpty() + argumentProviders.flatMap { it.asArguments() }
    val directCommand = launchArguments.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
    logger.lifecycle("JMH direct command:\ncd '{}' && {}", workingDir.absolutePath.replace("'", "'\\''"), directCommand)
}

val resolverBenchmarkQueryCount =
    providers.gradleProperty("resolverBenchmarkQueryCount").orElse("100")
val resolverBenchmarkQuerySeed =
    providers.gradleProperty("resolverBenchmarkQuerySeed").orElse("1")
val resolverBenchmarkPrecomputedConstructionDemand =
    providers.gradleProperty("resolverBenchmarkPrecomputedConstructionDemand")
val resolverBenchmarkLoopCount =
    providers.gradleProperty("resolverBenchmarkLoopCount").orElse("1")
val standardViaductBenchmarkEngine =
    providers.gradleProperty("standardViaductBenchmarkEngine").orElse("old,new")
val standardViaductCycleChecker =
    providers.gradleProperty("standardViaductCycleChecker").orElse("deferred")
val standardViaductStrictValidation =
    providers.gradleProperty("standardViaductStrictValidation").map { it.toBooleanStrict() }
val standardViaductProfileOutput =
    providers.gradleProperty("standardViaductProfileOutput")
        .map { configured -> file(configured) }
        .orElse(layout.buildDirectory.file("reports/resolver-benchmarks/standard-viaduct.jfr").map { it.asFile })
val standardViaductWorkloadOutput =
    providers.gradleProperty("standardViaductWorkloadOutput")
        .map { configured -> file(configured) }
        .orElse(layout.buildDirectory.dir("reports/resolver-benchmarks/standard-viaduct-workload").map { it.asFile })
val standardViaductWorkloadEngine =
    providers.gradleProperty("standardViaductWorkloadEngine").orElse("new")
val correctResolutionBenchmarkInputCount =
    providers.gradleProperty("correctResolutionBenchmarkInputCount").orElse("50")
val correctResolutionBenchmarkQuerySeed =
    providers.gradleProperty("correctResolutionBenchmarkQuerySeed").orElse("1")
val correctResolutionBenchmarkLoopCount =
    providers.gradleProperty("correctResolutionBenchmarkLoopCount").orElse("1")
val correctResolutionProfileOutput =
    providers
        .gradleProperty("correctResolutionProfileOutput")
        .map { configured -> file(configured) }
        .orElse(
            layout.buildDirectory
                .file("reports/resolver-benchmarks/correct-resolution.jfr")
                .map { regularFile -> regularFile.asFile },
        )
val propertyTestBenchmarkLoopCount =
    providers.gradleProperty("propertyTestBenchmarkLoopCount").orElse("1")
val propertyTestProfileOutput =
    providers
        .gradleProperty("propertyTestProfileOutput")
        .map { configured -> file(configured) }
        .orElse(
            layout.buildDirectory
                .file("reports/resolver-benchmarks/property-test.jfr")
                .map { regularFile -> regularFile.asFile },
        )
val resolutionOverheadProfileOutput =
    providers
        .gradleProperty("resolutionOverheadProfileOutput")
        .map { configured -> file(configured) }
        .orElse(
            layout.buildDirectory
                .file("reports/resolver-benchmarks/resolution-overhead.jfr")
                .map { regularFile -> regularFile.asFile },
        )
val resolverBenchmarkCorpusSeed =
    providers.gradleProperty("resolverBenchmarkCorpusSeed").orElse("1")
val resolverBenchmarkCorpusSize =
    providers.gradleProperty("resolverBenchmarkCorpusSize").orElse("50:10")
val resolverBenchmarkCorpusDirectory =
    layout.projectDirectory.dir("src/jmh/resources/viaduct/engine/runtime2/benchmark/current-profile")
val resolverBenchmarkQueriesFile =
    resolverBenchmarkCorpusDirectory.file("queries.json")
val resolverBenchmarkRegistryFile =
    resolverBenchmarkCorpusDirectory.file("registry.json.gz")

tasks.register<JavaExec>("generateResolverBenchmarkCorpus") {
    group = "benchmark"
    description = "Searches generated schema/registry pairs and writes the overhead benchmark corpus."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.benchmark.ResolverBenchmarkCorpusSearch")
    maxHeapSize = "4g"
    inputs.property("seed", resolverBenchmarkCorpusSeed)
    inputs.property("size", resolverBenchmarkCorpusSize)
    inputs.property("queryCount", resolverBenchmarkQueryCount)
    inputs.property("querySeed", resolverBenchmarkQuerySeed)
    outputs.dir(resolverBenchmarkCorpusDirectory)
    outputs.upToDateWhen { false }

    doFirst {
        args =
            listOf(
                resolverBenchmarkCorpusDirectory.asFile.absolutePath,
                resolverBenchmarkCorpusSeed.get(),
                resolverBenchmarkCorpusSize.get(),
                resolverBenchmarkQueryCount.get(),
                resolverBenchmarkQuerySeed.get(),
            )
    }
}

tasks.register<JavaExec>("generateResolverBenchmarkQueries") {
    group = "benchmark"
    description = "Snapshots the exact query batch for the resolver overhead benchmarks."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.benchmark.ResolverBenchmarkQueryCorpusWriter")
    inputs.file(resolverBenchmarkCorpusDirectory.file("schema.graphqls"))
    inputs.file(resolverBenchmarkRegistryFile)
    inputs.property("queryCount", resolverBenchmarkQueryCount)
    inputs.property("querySeed", resolverBenchmarkQuerySeed)
    outputs.file(resolverBenchmarkQueriesFile)
    outputs.upToDateWhen { false }

    doFirst {
        args =
            listOf(
                resolverBenchmarkCorpusDirectory.file("schema.graphqls").asFile.absolutePath,
                resolverBenchmarkRegistryFile.asFile.absolutePath,
                resolverBenchmarkQueriesFile.asFile.absolutePath,
                resolverBenchmarkQueryCount.get(),
                resolverBenchmarkQuerySeed.get(),
            )
    }
}

fun registerResolverBenchmarkTask(
    resolver: String,
    benchmark: String,
) {
    val taskName = "${resolver}${benchmark.replaceFirstChar(Char::uppercaseChar)}Benchmark"
    tasks.register<JavaExec>(taskName) {
        group = "benchmark"
        description = "Runs the $benchmark JMH benchmark for $resolver."
        configureBenchmark()
        inputs.property("loopCount", resolverBenchmarkLoopCount)
        inputs.property("precomputedConstructionDemand", resolverBenchmarkPrecomputedConstructionDemand.orElse("false,true"))
        outputs.upToDateWhen { false }
        val statisticsFile =
            layout.buildDirectory.file(
                "reports/resolver-benchmarks/$taskName-statistics.txt",
            )

        doFirst {
            val reportArguments =
                if (benchmark == "overhead") {
                    val reportFile = statisticsFile.get().asFile
                    reportFile.delete()
                    listOf(
                        "-DresolverBenchmarkReportFile=${reportFile.absolutePath}",
                    )
                } else {
                    emptyList()
                }
            benchmarkArguments(
                listOf(
                    "viaduct\\.engine\\.runtime2\\.$resolver\\.ResolverBenchmark\\.$benchmark",
                    "-p",
                    "loopCount=${resolverBenchmarkLoopCount.get()}",
                    "-p",
                    "precomputedConstructionDemand=${resolverBenchmarkPrecomputedConstructionDemand.orElse("true").get()}",
                ),
                reportArguments,
            )
        }
        doLast {
            if (benchmark == "overhead") {
                logger.lifecycle("")
                logger.lifecycle(statisticsFile.get().asFile.readText())
            }
        }
    }
}

listOf("resolution").forEach { resolver ->
    registerResolverBenchmarkTask(resolver, "full")
    registerResolverBenchmarkTask(resolver, "overhead")
}

tasks.register<JavaExec>("standardViaductBenchmark") {
    group = "benchmark"
    description = "Compares both engines through StandardViaduct over the fixed 100-query corpus."
    configureBenchmark()
    inputs.property("engine", standardViaductBenchmarkEngine)
    inputs.property("cycleChecker", standardViaductCycleChecker)
    inputs.property("strictValidation", standardViaductStrictValidation.orElse(true))
    inputs.property("loopCount", resolverBenchmarkLoopCount)
    outputs.upToDateWhen { false }
    doFirst {
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.benchmark\\.StandardViaductBenchmark\\.execute",
                "-p",
                "engine=${standardViaductBenchmarkEngine.get()}",
                "-p",
                "cycleChecker=${standardViaductCycleChecker.get()}",
                "-p",
                "loopCount=${resolverBenchmarkLoopCount.get()}",
            ),
            listOf("-DstandardViaductStrictValidation=${standardViaductStrictValidation.orElse(true).get()}"),
        )
    }
}

fun registerStandardViaductParallelTask(
    taskName: String,
    profile: Boolean = false,
) {
    tasks.register<JavaExec>(taskName) {
        description = if (profile) {
            "Profiles concurrent StandardViaduct requests with JFR."
        } else {
            "Measures StandardViaduct request throughput with concurrent JMH clients."
        }
        configureBenchmark(defaultCount = 16)
        val engine = providers.gradleProperty("standardViaductBenchmarkEngine").orElse("new")
        inputs.property("benchmarkClientCount", benchmarkClientCount)
        inputs.property("engine", engine)
        inputs.property("cycleChecker", "deferred")
        inputs.property("strictValidation", true)
        doFirst {
            val profileArguments = if (profile) {
                val reportDirectory = layout.buildDirectory.dir("reports/resolver-benchmarks").get().asFile
                reportDirectory.mkdirs()
                val recordingDirectory = java.nio.file.Files.createTempDirectory(reportDirectory.toPath(), "$name-jfr-")
                logger.lifecycle("StandardViaduct parallel JFR directory: {}", recordingDirectory)
                listOf("-wi", "1", "-i", "1", "-f", "1", "-prof", "jfr:dir=$recordingDirectory;stackDepth=256")
            } else {
                emptyList()
            }
            benchmarkArguments(
                listOf(
                    "viaduct\\.engine\\.runtime2\\.benchmark\\.StandardViaductParallelBenchmark\\.execute",
                    "-t",
                    benchmarkClientCount.get().toString(),
                    "-p",
                    "engine=${engine.get()}",
                    "-p",
                    "cycleChecker=deferred",
                ) + profileArguments,
                listOf("-DstandardViaductStrictValidation=true"),
            )
        }
    }
}

registerStandardViaductParallelTask("standardViaductParallelBenchmark")
registerStandardViaductParallelTask("standardViaductParallelProfile", profile = true)

tasks.register<JavaExec>("standardViaductWorkloadReport") {
    group = "benchmark"
    description = "Reports client query and response sizes for the adapted StandardViaduct workload."
    val benchmarkJar = tasks.named<org.gradle.jvm.tasks.Jar>("jmhJar")
    dependsOn(benchmarkJar)
    classpath = files(benchmarkJar.flatMap { it.archiveFile })
    mainClass.set("viaduct.engine.runtime2.benchmark.StandardViaductBenchmarkDiagnostics")
    systemProperty("standardViaductStrictValidation", standardViaductStrictValidation.orElse(false).get())
    outputs.upToDateWhen { false }
    doFirst { args = listOf(standardViaductWorkloadOutput.get().absolutePath, standardViaductWorkloadEngine.get()) }
}

tasks.register<JavaExec>("standardViaductProfile") {
    group = "benchmark"
    description = "Profiles a measured StandardViaduct new-engine batch with JFR."
    configureBenchmark()
    outputs.upToDateWhen { false }
    doFirst {
        val profileFile = standardViaductProfileOutput.get().absoluteFile
        profileFile.parentFile.mkdirs()
        profileFile.delete()
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.benchmark\\.StandardViaductBenchmark\\.execute",
                "-p",
                "engine=new",
                "-p",
                "cycleChecker=${standardViaductCycleChecker.get()}",
                "-p",
                "loopCount=${resolverBenchmarkLoopCount.get()}",
                "-wi",
                "1",
                "-i",
                "1",
                "-f",
                "1",
            ),
            listOf(
                "-DstandardViaductProfileOutput=${profileFile.absolutePath}",
                "-DstandardViaductStrictValidation=${standardViaductStrictValidation.orElse(true).get()}",
                "-XX:FlightRecorderOptions=stackdepth=256",
            ),
        )
    }
    doLast { logger.lifecycle("StandardViaduct JFR: ${standardViaductProfileOutput.get().absolutePath}") }
}

tasks.register<JavaExec>("guardedCheckerResolutionBenchmark") {
    group = "benchmark"
    description = "Benchmarks Resolution over guarded resolver demand ending in a field checker."
    configureBenchmark()
    outputs.upToDateWhen { false }

    doFirst {
        benchmarkArguments(listOf("viaduct\\.engine\\.runtime2\\.resolution\\.GuardedCheckerResolutionBenchmark\\.execute"))
    }
}

tasks.register<JavaExec>("resolutionOverheadProfile") {
    group = "benchmark"
    description = "Profiles only a measured Resolution fixed-corpus overhead iteration with JFR."
    configureBenchmark()
    inputs.property("loopCount", resolverBenchmarkLoopCount)
    outputs.upToDateWhen { false }

    doFirst {
        val profileFile = resolutionOverheadProfileOutput.get().absoluteFile
        profileFile.parentFile.mkdirs()
        profileFile.delete()
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.resolution\\.ResolverBenchmark\\.overhead",
                "-p",
                "loopCount=${resolverBenchmarkLoopCount.get()}",
                "-p",
                "precomputedConstructionDemand=${resolverBenchmarkPrecomputedConstructionDemand.orElse("true").get()}",
                "-wi",
                "1",
                "-i",
                "1",
                "-f",
                "1",
            ),
            listOf(
                "-DresolutionOverheadProfileOutput=${profileFile.absolutePath}",
                "-XX:FlightRecorderOptions=stackdepth=256",
            ),
        )
    }

    doLast {
        logger.lifecycle("")
        logger.lifecycle("Resolution overhead JFR: ${resolutionOverheadProfileOutput.get().absolutePath}")
    }
}

tasks.register<JavaExec>("correctResolutionBenchmark") {
    group = "benchmark"
    description = "Benchmarks correctResolution over a prepared fixed corpus."
    configureBenchmark()
    inputs.property("inputCount", correctResolutionBenchmarkInputCount)
    inputs.property("querySeed", correctResolutionBenchmarkQuerySeed)
    inputs.property("loopCount", correctResolutionBenchmarkLoopCount)
    outputs.upToDateWhen { false }

    doFirst {
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.correctresolution\\.CorrectResolutionBenchmark\\.correctResolution",
                "-p",
                "inputCount=${correctResolutionBenchmarkInputCount.get()}",
                "-p",
                "querySeed=${correctResolutionBenchmarkQuerySeed.get()}",
                "-p",
                "loopCount=${correctResolutionBenchmarkLoopCount.get()}",
            ),
        )
    }
}

tasks.register<JavaExec>("correctResolutionProfile") {
    group = "benchmark"
    description = "Profiles only a measured correctResolution iteration with JFR."
    configureBenchmark()
    inputs.property("inputCount", correctResolutionBenchmarkInputCount)
    inputs.property("querySeed", correctResolutionBenchmarkQuerySeed)
    inputs.property("loopCount", correctResolutionBenchmarkLoopCount)
    outputs.upToDateWhen { false }

    doFirst {
        val profileFile = correctResolutionProfileOutput.get().absoluteFile
        profileFile.parentFile.mkdirs()
        profileFile.delete()
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.correctresolution\\.CorrectResolutionBenchmark\\.correctResolution",
                "-p",
                "inputCount=${correctResolutionBenchmarkInputCount.get()}",
                "-p",
                "querySeed=${correctResolutionBenchmarkQuerySeed.get()}",
                "-p",
                "loopCount=${correctResolutionBenchmarkLoopCount.get()}",
                "-wi",
                "1",
                "-i",
                "1",
                "-f",
                "1",
            ),
            listOf(
                "-DcorrectResolutionProfileOutput=${profileFile.absolutePath}",
            ),
        )
    }

    doLast {
        logger.lifecycle("")
        logger.lifecycle("CorrectResolution JFR: ${correctResolutionProfileOutput.get().absolutePath}")
    }
}

tasks.register<JavaExec>("propertyTestBenchmark") {
    group = "benchmark"
    description = "Benchmarks one stored Resolution property-test case and all of its oracles."
    configureBenchmark()
    inputs.property("loopCount", propertyTestBenchmarkLoopCount)
    outputs.upToDateWhen { false }

    doFirst {
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.resolution\\.PropertyTestBenchmark\\.propertyTest",
                "-p",
                "loopCount=${propertyTestBenchmarkLoopCount.get()}",
            ),
        )
    }
}

tasks.register<JavaExec>("propertyTestProfile") {
    group = "benchmark"
    description = "Profiles one measured stored Resolution property-test case with JFR."
    configureBenchmark()
    inputs.property("loopCount", propertyTestBenchmarkLoopCount)
    outputs.upToDateWhen { false }

    doFirst {
        val profileFile = propertyTestProfileOutput.get().absoluteFile
        profileFile.parentFile.mkdirs()
        profileFile.delete()
        benchmarkArguments(
            listOf(
                "viaduct\\.engine\\.runtime2\\.resolution\\.PropertyTestBenchmark\\.propertyTest",
                "-p",
                "loopCount=${propertyTestBenchmarkLoopCount.get()}",
                "-wi",
                "1",
                "-i",
                "1",
                "-f",
                "1",
            ),
            listOf(
                "-DpropertyTestProfileOutput=${profileFile.absolutePath}",
                "-XX:FlightRecorderOptions=stackdepth=256",
            ),
        )
    }

    doLast {
        logger.lifecycle("")
        logger.lifecycle("Property-test JFR: ${propertyTestProfileOutput.get().absolutePath}")
    }
}

val stressResolverNames =
    listOf(
        "resolver23",
        "resolution",
    )

fun resolverStressTestClass(resolverName: String): String =
    if (resolverName == "resolution") {
        "viaduct.engine.runtime2.resolution.ResolverStressTest"
    } else {
        "viaduct.engine.runtime2.resolvers.$resolverName.ResolverStressTest"
    }

val configuredResolutionThreadCount =
    providers
        .gradleProperty("viaduct.resolution.threadcount")
        .orElse(providers.systemProperty("viaduct.resolution.threadcount"))
        .orElse(providers.environmentVariable("viaduct.resolution.threadcount"))

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val resolutionRecording = providers.gradleProperty("resolutionRecording").map { configured ->
        require(configured == "true" || configured == "false") { "resolutionRecording must be true or false" }
        configured.toBoolean()
    }.orElse(false)
    inputs.property("resolutionRecording", resolutionRecording)
    if (resolutionRecording.get()) {
        outputs.doNotCacheIf("Resolution recordings are untracked artifacts") { true }
        systemProperty("viaduct.runtime2.resolutionRecording.directory", layout.buildDirectory.dir("resolution/recordings").get().asFile.absolutePath)
        systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
    }

    providers.gradleProperty("runtime2PrecomputedConstructionDemand").orNull?.let { configured ->
        require(configured == "true" || configured == "false") { "runtime2PrecomputedConstructionDemand must be true or false" }
        systemProperty("viaduct.runtime2.precomputedConstructionDemand", configured)
    }

    val resolutionThreadCount =
        configuredResolutionThreadCount.orElse(
            if (name == "resolutionMultithreadedStress") "100" else "1",
        )
    inputs.property("viaduct.resolution.threadcount", resolutionThreadCount)

    doFirst {
        val configured = resolutionThreadCount.get()
        require(configured.toIntOrNull()?.let { threadCount -> threadCount > 0 } == true) {
            "viaduct.resolution.threadcount must be a positive integer: $configured"
        }
        systemProperty("viaduct.resolution.threadcount", configured)
    }
}

val rfc271ExperimentTags = listOf("Rfc271CoverageExperiment", "Rfc271BatchLineCoverage")

tasks.named<Test>("test") {
    systemProperty("standardViaductStrictValidation", standardViaductStrictValidation.orElse(false).get())
    maxHeapSize = "2g"
    // Pool-sized coverage experiments exceed this heap; run them through rfc271CoverageExperiments.
    useJUnitPlatform { excludeTags(*rfc271ExperimentTags.toTypedArray()) }
    maxParallelForks =
        providers.gradleProperty("runtime2TestForks")
            .map { configured ->
                requireNotNull(configured.toIntOrNull()?.takeIf { it > 0 }) {
                    "runtime2TestForks must be a positive integer: $configured"
                }
            }
            .orElse(
                provider {
                    val runtime = Runtime.getRuntime()
                    val cpuLimit = (runtime.availableProcessors() / 2).coerceAtLeast(1)
                    val totalMemory =
                        (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
                            ?.totalMemorySize ?: Long.MAX_VALUE
                    // Reserve the Gradle heap and budget 2 GiB heap plus 1 GiB native memory per fork.
                    val memoryLimit = ((totalMemory - runtime.maxMemory()).coerceAtLeast(0L) / (3L shl 30)).coerceIn(1L, 4L).toInt()
                    minOf(4, cpuLimit, memoryLimit)
                },
            ).get()
    filter {
        stressResolverNames.forEach { resolverName ->
            excludeTestsMatching(resolverStressTestClass(resolverName))
        }
        excludeTestsMatching("viaduct.engine.runtime2.resolution.ResolverBroadStressTest")
        excludeTestsMatching("viaduct.engine.runtime2.resolution.ResolverBroadStressCampaignTest")
        excludeTestsMatching("viaduct.engine.runtime2.resolution.ResolverMultithreadedStressTest")
    }
}

tasks.register<JavaExec>("materializeGeneratorConfigs") {
    group = "verification"
    description = "Materializes complete Resolution generator-profile JSON files."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath + files(sourceSets["test"].resources.srcDirs)
    mainClass.set("viaduct.engine.runtime2.propertytest.GeneratorConfigMaterializer")
    val outputDirectory =
        providers
            .gradleProperty("generatorConfigOutput")
            .map(::file)
            .orElse(layout.projectDirectory.dir("src/test/resources").asFile)
    doFirst {
        args(outputDirectory.get().absolutePath)
    }
    outputs.dir(
        layout.projectDirectory.dir(
            "src/test/resources/viaduct/engine/runtime2/property-tests/generator-configs",
        ),
    )
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("materializeResolverTestSuites") {
    group = "verification"
    description = "Stores the first generation of resolver property-test suites that have no archive; pass -PresolverTestSuites=\"[--regenerate] <suite-id>...\" to select suites."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].output + configurations["testFixturesRuntimeClasspath"]
    mainClass.set("viaduct.engine.runtime2.propertytest.ResolverTestSuiteMaterializer")
    maxHeapSize = "4g"
    val resourcesRoot = layout.projectDirectory.dir("src/testFixtures/resources")
    outputs.dir(resourcesRoot.dir("viaduct/engine/runtime2/property-tests/suites"))
    outputs.upToDateWhen { false }
    args(listOf(resourcesRoot.asFile.absolutePath) + providers.gradleProperty("resolverTestSuites").orNull.orEmpty().split(' ').filter(String::isNotBlank))
}

tasks.register<JavaExec>("compareResolverTestSuites") {
    group = "verification"
    description = "Measures two resolver test suite candidates' RFC-271 coverage side by side; pass -PresolverSuiteCompare=\"<a> <b> [--json <path>]\"."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.coverage.ResolverTestSuiteComparer")
    maxHeapSize = "4g"
    outputs.upToDateWhen { false }
    args(providers.gradleProperty("resolverSuiteCompare").orElse("").get().split(" ").filter(String::isNotBlank))
}

tasks.register<JavaExec>("diffResolverTestSuites") {
    group = "verification"
    description = "Reports GraphQL-aware changes to stored resolver test suites against a base revision; pass -PresolverSuiteDiff=\"[--base <rev>] [--head <rev> | --worktree] [--suite <suite-id>] [--markdown]\"."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.propertytest.ResolverTestSuiteDiffer")
    outputs.upToDateWhen { false }
    args(listOf(layout.projectDirectory.dir("src/testFixtures/resources").asFile.absolutePath) + providers.gradleProperty("resolverSuiteDiff").orElse("").get().split(" ").filter(String::isNotBlank))
}

tasks.register<JavaExec>("exploreResolverTestSuites") {
    group = "verification"
    description = "Serves the stored resolver test suites in GraphiQL, comparing a base revision with the working tree and running each batch's queries on both engines; pass -PresolverSuiteExplorer=\"[--base <rev>] [--head <rev>] [--port <n>]\"."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.benchmark.ResolverTestSuiteExplorer")
    maxHeapSize = "4g"
    outputs.upToDateWhen { false }
    val resourcesRoot = layout.projectDirectory.dir("src/testFixtures/resources").asFile.absolutePath
    val explorerArgs = providers.gradleProperty("resolverSuiteExplorer").orElse("").get().split(" ").filter(String::isNotBlank)
    args(listOf(resourcesRoot) + explorerArgs)
}

tasks.register<JavaExec>("resolverTestSuiteMaintenance") {
    group = "verification"
    description = "Drops or adds batches in a stored resolver test suite; pass -PresolverSuiteMaintenance=\"drop-using <feature> <suite-id>\", \"drop-using <feature> --all [--dry-run]\", \"add <suite-id> --seed <n> --schemas <S> [--without <feature>]\", or \"add-batch <suite-id> --seed <n> [--batch <pool-batch>]\" (adds one batch generated from a definition's new config)."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.coverage.ResolverTestSuiteMaintenance")
    maxHeapSize = "4g"
    val resourcesRoot = layout.projectDirectory.dir("src/testFixtures/resources")
    outputs.dir(resourcesRoot.dir("viaduct/engine/runtime2/property-tests/suites"))
    outputs.upToDateWhen { false }
    args(listOf(resourcesRoot.asFile.absolutePath) + providers.gradleProperty("resolverSuiteMaintenance").orElse("").get().split(" ").filter(String::isNotBlank))
}

val propertyTestLauncherJar =
    tasks.register<Jar>("propertyTestLauncherJar") {
        dependsOn("testFixturesClasses")
        archiveClassifier.set("property-test-launcher")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        from(sourceSets["main"].output)
        from(sourceSets["testFixtures"].output)
        from(sourceSets["test"].resources)
        manifest {
            attributes["Main-Class"] =
                "viaduct.engine.runtime2.propertytest.PropertyTestRoundLauncher"
        }
    }

val propertyTestLauncherScripts =
    tasks.register<CreateStartScripts>("propertyTestLauncherScripts") {
        dependsOn(propertyTestLauncherJar)
        applicationName = "property-test-round"
        mainClass.set("viaduct.engine.runtime2.propertytest.PropertyTestRoundLauncher")
        outputDir = layout.buildDirectory.dir("property-test-launcher/scripts").get().asFile
        classpath =
            files(
                propertyTestLauncherJar,
                configurations["testFixturesRuntimeClasspath"].filter(File::isFile),
            )
        defaultJvmOpts = listOf("-Xmx2g")
    }

tasks.register<Sync>("installPropertyTestRoundLauncher") {
    group = "verification"
    description = "Installs the direct-JVM property-test round launcher."
    dependsOn(propertyTestLauncherScripts)
    into(layout.buildDirectory.dir("install/property-test-round"))
    from(propertyTestLauncherScripts) {
        into("bin")
        filePermissions {
            unix("rwxr-xr-x")
        }
    }
    from(propertyTestLauncherJar)
    from(configurations["testFixturesRuntimeClasspath"].filter(File::isFile))
    eachFile {
        if (relativePath.segments.firstOrNull() != "bin") {
            relativePath = RelativePath(true, "lib", name)
        }
    }
}

val resolverPropertySeed =
    providers
        .gradleProperty("resolverPropertySeed")
        .orElse(providers.systemProperty("resolver.property.seed"))
        .orElse(providers.environmentVariable("RESOLVER_PROPERTY_SEED"))

tasks.named<Test>("test") {
    inputs.property(
        "resolverPropertySeed",
        resolverPropertySeed.orElse("unseeded"),
    )
    outputs.upToDateWhen { resolverPropertySeed.orNull == null }

    doFirst {
        resolverPropertySeed.orNull?.let { configured ->
            configured.toLongOrNull()
                ?: throw GradleException(
                    "Set resolverPropertySeed, resolver.property.seed, or " +
                        "RESOLVER_PROPERTY_SEED to a Long: $configured",
                )
            systemProperty("resolver.property.seed", configured)
            systemProperty("kotest.proptest.default.seed", configured)
        }
    }
}

tasks.register<org.gradle.api.tasks.testing.Test>("rfc271CoverageExperiments") {
    group = "verification"
    description = "Runs the RFC-271 saved-suite coverage experiments excluded from test."
    maxHeapSize = "4g"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags(*rfc271ExperimentTags.toTypedArray()) }
    outputs.upToDateWhen { false }
}

val resolverPropertyReplayMethods =
    mapOf(
        "resolution-broad-stress" to "broad full-feature worlds resolve correctly",
        "resolution-broad-descendant-variables" to "broad full-feature worlds resolve correctly",
        "resolution-broad-nullable-errors" to "broad full-feature worlds resolve correctly",
        "resolution-broad-symbolic-identity" to "broad full-feature worlds resolve correctly",
        "resolution-broad-multiple-owners" to "broad full-feature worlds resolve correctly",
        "resolution-root-field-references" to "root field reference focused randomized worlds resolve correctly",
    )
val resolverPropertyReplayClass = providers.gradleProperty("resolverPropertyClass")
val resolverPropertyReplayImplementation = providers.gradleProperty("resolverPropertyImplementation")
val resolverPropertyShardClass = "viaduct.engine.runtime2.propertytest.ResolverPropertyShard*Test"

fun org.gradle.api.tasks.testing.Test.selectResolverPropertyTests(
    implementation: String,
    profiles: Collection<String> = emptyList(),
) {
    filter.includeTestsMatching(resolverPropertyShardClass)
    systemProperty("resolver.property.implementation", implementation)
    if (profiles.isNotEmpty()) systemProperty("resolver.property.profiles", profiles.joinToString(","))
}

tasks.named<Test>("test") {
    inputs.property("resolverPropertyImplementation", resolverPropertyReplayImplementation.orElse("all"))
    doFirst {
        resolverPropertyReplayImplementation.orNull?.let { implementation ->
            systemProperty("resolver.property.implementation", implementation)
        }
    }
}

val resolverPropertyReplayProfile = providers.gradleProperty("resolverPropertyProfile")
val resolverPropertyReplayCase =
    providers.gradleProperty("resolverPropertyCase").orElse("all")
val resolverPropertyReplaySize = providers.gradleProperty("resolverPropertySize")
val jvmClassNamePattern = Regex("""[A-Za-z_$][A-Za-z0-9_.$]*""")
val resolverDimensionsPattern = Regex("""[1-9][0-9]*:[1-9][0-9]*""")

tasks.register<org.gradle.api.tasks.testing.Test>("resolverPropertyReplay") {
    group = "verification"
    description = "Replays one generated resolver profile or S:Q case."
    maxHeapSize = "2g"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    outputs.upToDateWhen { false }

    doFirst {
        val className = resolverPropertyReplayClass.orNull
        val implementation = resolverPropertyReplayImplementation.orNull
        require(className == null || implementation == null) { "Select resolverPropertyImplementation or resolverPropertyClass, not both" }
        require(className != null || implementation != null) {
            "Set -PresolverPropertyImplementation=<implementation>, or -PresolverPropertyClass=<fully-qualified-class>"
        }
        require(className == null || className.matches(jvmClassNamePattern)) {
            "resolverPropertyClass must be a fully qualified JVM class name: $className"
        }
        val profile = resolverPropertyReplayProfile.orNull ?: throw GradleException("Set -PresolverPropertyProfile=<profile>")
        val seed =
            resolverPropertySeed.orNull
                ?: throw GradleException("Set -PresolverPropertySeed=<long>")
        seed.toLongOrNull()
            ?: throw GradleException("resolverPropertySeed must be a Long: $seed")
        val case = resolverPropertyReplayCase.get()
        require(
            case.equals("all", ignoreCase = true) ||
                case.matches(resolverDimensionsPattern),
        ) {
            "resolverPropertyCase must be all or S:Q with positive integers: $case"
        }
        val size = resolverPropertyReplaySize.orNull
        require(
            size == null ||
                size.matches(resolverDimensionsPattern),
        ) {
            "resolverPropertySize must have S:Q form with positive integers: $size"
        }

        if (implementation == null) {
            val method = resolverPropertyReplayMethods[profile]
                ?: throw GradleException("No class-based replay for profile $profile; use -PresolverPropertyImplementation=<implementation>")
            filter.includeTestsMatching("$className.$method")
        } else {
            selectResolverPropertyTests(implementation)
        }
        systemProperty("resolver.property.seed", seed)
        systemProperty("kotest.proptest.default.seed", seed)
        systemProperty("resolver.property.profile", profile)
        systemProperty("resolver.property.case", case)
        size?.let { systemProperty("resolver.property.size", it) }
    }
}

val resolverTestCase = providers.gradleProperty("resolverTestCase")
val resolverTestCaseMarker = layout.buildDirectory.file("resolver-test-case/ran.txt")

tasks.register<org.gradle.api.tasks.testing.Test>("resolverTestCase") {
    group = "verification"
    description = "Replays one stored resolver test case by its suite/batch/query ID."
    maxHeapSize = "2g"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    outputs.upToDateWhen { false }

    doFirst {
        val testCase =
            resolverTestCase.orNull
                ?: throw GradleException("Set -PresolverTestCase=<suite/batch/query>")
        val className = resolverPropertyReplayClass.orNull
        val implementation = resolverPropertyReplayImplementation.orNull
        require(className == null || implementation == null) { "Select resolverPropertyImplementation or resolverPropertyClass, not both" }
        if (implementation != null) {
            selectResolverPropertyTests(implementation)
        } else if (className == null) {
            listOf(
                resolverPropertyShardClass,
                "*GeneratedTest",
                "*WitnessTest",
                "*MutationTest",
                "*.ResolverStressTest",
                "*.ResolverBroadStressTest",
                "*.ResolverBroadStressCampaignTest",
            ).forEach(filter::includeTestsMatching)
        } else {
            require(className.matches(jvmClassNamePattern)) {
                "resolverPropertyClass must be a fully qualified JVM class name: $className"
            }
            filter.includeTestsMatching(className)
        }
        val marker = resolverTestCaseMarker.get().asFile
        marker.delete()
        marker.parentFile.mkdirs()
        systemProperty("resolver.testCase", testCase)
        systemProperty("resolver.testCase.marker", marker.absolutePath)
    }

    doLast {
        if (!resolverTestCaseMarker.get().asFile.exists()) {
            throw GradleException(
                "No test ran test case ${resolverTestCase.get()}; " +
                    (
                        resolverPropertyReplayImplementation.orNull?.let { "$it does not use its suite" }
                            ?: resolverPropertyReplayClass.orNull?.let { "$it does not use its suite" }
                            ?: "no generated, witness, mutation, or stress test uses its suite"
                    ),
            )
        }
    }
}

fun registerResolverStressTask(resolverName: String) {
    val displayName = resolverName.replaceFirstChar(Char::uppercase)
    val environmentPrefix = resolverName.uppercase()
    val cases =
        providers.environmentVariable("${environmentPrefix}_STRESS_CASES").orElse("10000")
    val seed =
        providers
            .gradleProperty("${resolverName}StressSeed")
            .orElse(providers.systemProperty("$resolverName.stress.seed"))
            .orElse(providers.environmentVariable("${environmentPrefix}_STRESS_SEED"))

    tasks.register<org.gradle.api.tasks.testing.Test>("${resolverName}Stress") {
        group = "verification"
        description = "Replays the stored $displayName deep stress suite, or generates it live from a configured seed."
        maxHeapSize = "2g"
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        useJUnitPlatform()
        filter {
            includeTestsMatching(resolverStressTestClass(resolverName))
        }
        outputs.upToDateWhen { false }
        testLogging {
            showStandardStreams = true
        }

        doFirst {
            seed.orNull?.let { configuredSeed ->
                systemProperty("$resolverName.stress.cases", cases.get())
                systemProperty("$resolverName.stress.seed", configuredSeed)
            }
        }
    }
}

stressResolverNames.forEach(::registerResolverStressTask)

// Keep the field-only entry point and add a default campaign spanning both checker kinds.
val resolver23CheckerStressProfiles =
    mapOf(
        "success" to "resolver23-field-checker-success",
        "denial" to "resolver23-field-checker-denial",
        "mixed" to "resolver23-field-checker-mixed",
        "type-success" to "resolver23-type-checker-success",
        "type-denial" to "resolver23-type-checker-denial",
        "type-mixed" to "resolver23-type-checker-mixed",
    )

fun registerResolver23CheckerStressTask(
    taskName: String,
    propertyStem: String,
    defaultProfile: String
) {
    val systemStem = if (propertyStem == "resolver23FieldCheckerStress") "resolver23.field.checker.stress" else "resolver23.access.checker.stress"
    val environmentStem = if (propertyStem == "resolver23FieldCheckerStress") "RESOLVER23_FIELD_CHECKER_STRESS" else "RESOLVER23_ACCESS_CHECKER_STRESS"

    fun setting(name: String) =
        providers.gradleProperty("$propertyStem$name")
            .orElse(providers.systemProperty("$systemStem.${name.lowercase()}"))
            .orElse(providers.environmentVariable("${environmentStem}_${name.uppercase()}"))
    val seedSetting = setting("Seed")
    val profileSetting = setting("Profile").orElse(defaultProfile)
    val sizeSetting = setting("Size")
    tasks.register<org.gradle.api.tasks.testing.Test>(taskName) {
        group = "verification"
        description = "Replays the stored Resolver23 access-check stress suites (2,500 cases per profile), or generates them live from a configured seed."
        maxHeapSize = "2g"
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        useJUnitPlatform()
        outputs.upToDateWhen { false }
        testLogging { showStandardStreams = true }
        doFirst {
            val selected = profileSetting.get()
            val profiles = if (selected == "all") {
                resolver23CheckerStressProfiles.values
            } else {
                listOf(
                    resolver23CheckerStressProfiles[selected] ?: throw GradleException(
                        "Unknown ${propertyStem}Profile $selected; profiles=all," + resolver23CheckerStressProfiles.keys.joinToString(),
                    )
                )
            }
            selectResolverPropertyTests("resolver23", profiles)
            if (selected == "all") {
                systemProperties.remove("resolver.property.profile")
            } else {
                systemProperty("resolver.property.profile", profiles.single())
            }
            systemProperty("resolver.property.case", "all")
            checkerStressSuites(propertyStem, seedSetting, sizeSetting)
        }
    }
}

registerResolver23CheckerStressTask("resolver23FieldCheckerStress", "resolver23FieldCheckerStress", "success")
registerResolver23CheckerStressTask("resolver23AccessCheckerStress", "resolver23AccessCheckerStress", "all")

val resolutionBroadStressSize =
    providers
        .gradleProperty("resolutionBroadStressSize")
        .orElse(providers.systemProperty("resolution.broad.stress.size"))
        .orElse(providers.environmentVariable("RESOLUTION_BROAD_STRESS_SIZE"))
val resolutionBroadStressSeed =
    providers
        .gradleProperty("resolutionBroadStressSeed")
        .orElse(providers.systemProperty("resolution.broad.stress.seed"))
        .orElse(providers.environmentVariable("RESOLUTION_BROAD_STRESS_SEED"))
val resolutionBroadStressProfile =
    providers
        .gradleProperty("resolutionBroadStressProfile")
        .orElse(providers.systemProperty("resolution.broad.stress.profile"))
        .orElse(providers.environmentVariable("RESOLUTION_BROAD_STRESS_PROFILE"))
        .orElse("balanced")
val resolutionBroadStressProfiles =
    mapOf(
        "balanced" to Pair("resolution-broad-stress", "200:10"),
        "descendant-variables" to
            Pair("resolution-broad-descendant-variables", "200:10"),
        "nullable-errors" to Pair("resolution-broad-nullable-errors", "200:10"),
        "symbolic-identity" to Pair("resolution-broad-symbolic-identity", "200:10"),
        "multiple-owners" to Pair("resolution-broad-multiple-owners", "200:10"),
    )

val resolutionParentFocusedSeed =
    providers
        .gradleProperty("resolutionParentFocusedSeed")
        .orElse(providers.systemProperty("resolution.parent.focused.seed"))
        .orElse(providers.environmentVariable("RESOLUTION_PARENT_FOCUSED_SEED"))

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionParentFocused") {
    group = "verification"
    description = "Replays the stored parent-focused Resolution suite in four slices, or generates it live from a configured seed."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching(
            "viaduct.engine.runtime2.resolution.ResolverBroadStressTest." +
                "parent focused randomized worlds resolve correctly",
        )
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }

    doFirst {
        systemProperty("resolver.property.case", "all")
        systemProperty("resolver.property.profile", "resolution-parent-fields")
        resolutionParentFocusedSeed.orNull?.let { seed ->
            seed.toLongOrNull()
                ?: throw GradleException("resolutionParentFocusedSeed must be a Long: $seed")
            systemProperty("resolution.broad.stress.seed", seed)
            systemProperty("resolver.property.seed", seed)
            systemProperty("kotest.proptest.default.seed", seed)
        }
    }
}

val resolutionRootFieldReferenceFocusedSeed =
    providers
        .gradleProperty("resolutionRootFieldReferenceFocusedSeed")
        .orElse(providers.systemProperty("resolution.root.field.reference.focused.seed"))
        .orElse(providers.environmentVariable("RESOLUTION_ROOT_FIELD_REFERENCE_FOCUSED_SEED"))

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionRootFieldReferenceFocused") {
    group = "verification"
    description = "Replays the stored root-field-reference Resolution suite, or generates it live from a configured seed."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching(
            "viaduct.engine.runtime2.resolution.ResolverBroadStressTest." +
                "root field reference focused randomized worlds resolve correctly",
        )
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }

    doFirst {
        systemProperty("resolver.property.case", "all")
        systemProperty("resolver.property.profile", "resolution-root-field-references")
        resolutionRootFieldReferenceFocusedSeed.orNull?.let { seed ->
            seed.toLongOrNull()
                ?: throw GradleException(
                    "resolutionRootFieldReferenceFocusedSeed must be a Long: $seed",
                )
            systemProperty("resolution.broad.stress.seed", seed)
            systemProperty("resolver.property.seed", seed)
            systemProperty("kotest.proptest.default.seed", seed)
        }
    }
}

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionBroadStress") {
    group = "verification"
    description = "Replays a stored broad Resolution suite, or generates a seeded product live."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching(
            "viaduct.engine.runtime2.resolution.ResolverBroadStressTest." +
                "broad full-feature worlds resolve correctly",
        )
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }

    doFirst {
        val profile = resolutionBroadStressProfile.get()
        val profileConfiguration =
            resolutionBroadStressProfiles[profile]
                ?: throw GradleException(
                    "Unknown resolutionBroadStressProfile $profile; profiles=" +
                        resolutionBroadStressProfiles.keys.sorted().joinToString(),
                )
        systemProperty("resolution.broad.stress.profile", profile)
        systemProperty("resolver.property.case", "all")
        systemProperty("resolver.property.profile", profileConfiguration.first)
        val seed = resolutionBroadStressSeed.orNull
        if (seed == null) {
            if (resolutionBroadStressSize.isPresent) {
                throw GradleException("resolutionBroadStressSize generates live; also set -PresolutionBroadStressSeed=<long>")
            }
            return@doFirst
        }
        seed.toLongOrNull()
            ?: throw GradleException("resolutionBroadStressSeed must be a Long: $seed")
        val size = resolutionBroadStressSize.orNull ?: profileConfiguration.second
        require(size.matches(resolverDimensionsPattern)) {
            "resolutionBroadStressSize must have S:Q form with positive integers: $size"
        }
        systemProperty("resolution.broad.stress.size", size)
        systemProperty("resolution.broad.stress.seed", seed)
        systemProperty("resolver.property.size", size)
        systemProperty("resolver.property.seed", seed)
        systemProperty("kotest.proptest.default.seed", seed)
    }
}

val resolutionBroadStressCampaignRound =
    providers
        .gradleProperty("resolutionBroadStressCampaignRound")
        .orElse(providers.systemProperty("resolution.broad.campaign.round"))
val resolutionBroadStressCampaignProfile =
    providers
        .gradleProperty("resolutionBroadStressCampaignProfile")
        .orElse(providers.systemProperty("resolution.broad.campaign.profile"))
val resolutionBroadStressCampaignProfiles = resolutionBroadStressProfiles.keys

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionBroadStressCampaign") {
    group = "verification"
    description = "Runs one recorded five-profile Resolution broad-stress campaign round."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching("viaduct.engine.runtime2.resolution.ResolverBroadStressCampaignTest")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }

    doFirst {
        val round =
            resolutionBroadStressCampaignRound.orNull
                ?: throw GradleException(
                    "Set -PresolutionBroadStressCampaignRound=<1..100>",
                )
        val roundNumber =
            round.toIntOrNull()
                ?: throw GradleException(
                    "resolutionBroadStressCampaignRound must be an integer: $round",
                )
        require(roundNumber in 1..100) {
            "resolutionBroadStressCampaignRound must be in 1..100: $round"
        }
        val profile = resolutionBroadStressCampaignProfile.orNull
        require(profile == null || profile in resolutionBroadStressCampaignProfiles) {
            "Unknown resolutionBroadStressCampaignProfile $profile; profiles=" +
                resolutionBroadStressCampaignProfiles.sorted().joinToString()
        }
        val case = resolverPropertyReplayCase.get()
        require(
            case.equals("all", ignoreCase = true) ||
                case.matches(resolverDimensionsPattern),
        ) {
            "resolverPropertyCase must be all or S:Q with positive integers: $case"
        }
        require(case.equals("all", ignoreCase = true) || profile != null) {
            "Set -PresolutionBroadStressCampaignProfile=<profile> for coordinate replay"
        }

        systemProperty("resolution.broad.campaign.round", round)
        profile?.let {
            systemProperty("resolution.broad.campaign.profile", it)
        }
        systemProperty("resolver.property.case", case)
    }
}

val resolutionMultithreadedStressSize =
    providers
        .gradleProperty("resolutionMultithreadedStressSize")
        .orElse("campaign")
val resolutionMultithreadedStressRounds =
    providers
        .gradleProperty("resolutionMultithreadedStressRounds")
        .orElse("1")

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionMultithreadedStress") {
    group = "verification"
    description = "Runs broad and mixed field/type-checker Resolution profiles on a fixed multithreaded dispatcher."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching("viaduct.engine.runtime2.resolution.ResolverMultithreadedStressTest")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }

    doFirst {
        // The inherited checker contracts replay the type-checker stress suites unless a type-checker stress seed is configured.
        systemProperty("resolver.property.case", "all")
        checkerStressSuites("resolutionTypeCheckerStress")
        systemProperty(
            "resolution.multithreaded.size",
            resolutionMultithreadedStressSize.get(),
        )
        systemProperty(
            "resolution.multithreaded.rounds",
            resolutionMultithreadedStressRounds.get(),
        )
    }
}

// Runtime field checks have their own replayable workload; checker-free broad campaigns stay unchanged.
tasks.register<org.gradle.api.tasks.testing.Test>("resolutionFieldCheckerStress") {
    group = "verification"
    description = "Replays the stored Resolution runtime field-check stress suite, or generates it live from a configured seed, with exact checker application accounting."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()

    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
    doFirst {
        val profile = "resolution-field-checker-" + providers.gradleProperty("resolutionFieldCheckerStressProfile").orElse("success").get()
        selectResolverPropertyTests("resolution", listOf(profile))
        systemProperty("resolver.property.profile", profile)
        systemProperty("resolver.property.case", "all")
        checkerStressSuites("resolutionFieldCheckerStress")
    }
}

tasks.register<org.gradle.api.tasks.testing.Test>("resolutionTypeCheckerStress") {
    group = "verification"
    description = "Replays the stored Resolution runtime type-check stress suites, or generates them live from a configured seed, with exact checker application accounting."
    maxHeapSize = "2g"
    maxParallelForks = 1
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()

    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
    doFirst {
        val selected = providers.gradleProperty("resolutionTypeCheckerStressProfile").orElse("all").get()
        val profiles = if (selected == "all") listOf("success", "denial", "mixed") else listOf(selected)
        val selectedProfiles = profiles.map { suffix -> "resolution-type-checker-$suffix" }
        selectResolverPropertyTests("resolution", selectedProfiles)
        if (selected == "all") {
            systemProperties.remove("resolver.property.profile")
        } else {
            systemProperty("resolver.property.profile", "resolution-type-checker-$selected")
        }
        systemProperty("resolver.property.case", "all")
        checkerStressSuites("resolutionTypeCheckerStress")
    }
}

// A configured <stem>Seed generates live at <stem>Size (default 250:10); otherwise the stored stress suites replay.
fun org.gradle.api.tasks.testing.Test.checkerStressSuites(
    stem: String,
    seedSetting: Provider<String> = providers.gradleProperty("${stem}Seed"),
    size: Provider<String> = providers.gradleProperty("${stem}Size"),
) {
    systemProperty("resolver.testSuite.variant", "stress")
    val seed = seedSetting.orNull
    if (seed == null) {
        if (size.isPresent) {
            throw GradleException("${stem}Size generates live; also set -P${stem}Seed=<long>")
        }
        return
    }
    seed.toLongOrNull() ?: throw GradleException("${stem}Seed must be a Long: $seed")
    systemProperty("resolver.property.seed", seed)
    systemProperty("kotest.proptest.default.seed", seed)
    systemProperty("resolver.property.size", size.orElse("250:10").get())
}

tasks.register<JavaExec>("compareEnginesOnStoredSuites") {
    group = "verification"
    description = "Runs stored resolver suites on both engines and reports where their responses, resolver calls and timings differ."
    dependsOn("testFixturesClasses")
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass.set("viaduct.engine.runtime2.benchmark.StoredSuiteEngineComparison")
    maxHeapSize = "4g"
    val output = providers.gradleProperty("engineComparisonOutput").orElse(layout.buildDirectory.dir("engine-comparison").map { it.asFile.absolutePath })
    val repeats = providers.gradleProperty("engineComparisonRepeats").orElse("5")
    val suites = providers.gradleProperty("engineComparisonSuites").orElse("")
    val skipValidation = providers.gradleProperty("engineComparisonSkipValidation").map(String::toBoolean).orElse(false)
    outputs.upToDateWhen { false }

    doFirst {
        val selected = suites.get().split(',').map(String::trim).filter(String::isNotEmpty)
        val validation = listOfNotNull("--skip-validation".takeIf { skipValidation.get() })
        args = listOf(output.get(), "--repeats", repeats.get()) + validation + selected
    }
}
