package viaduct.engine.runtime2.coverage

import java.security.MessageDigest
import java.util.IdentityHashMap
import viaduct.apiannotations.VisibleForTest
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.ResolverType
import viaduct.engine.runtime2.arbitrary.ResolutionWitnessBoundExceededException
import viaduct.engine.runtime2.arbitrary.ResolutionWitnessBounds
import viaduct.engine.runtime2.arbitrary.resolutionFingerprint
import viaduct.engine.runtime2.contract.ResolverResolutionObservation
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.correctresolution.sourceSuppliedResolverOccurrences
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.decodeNodeReferenceId
import viaduct.engine.runtime2.model.fieldExpressions
import viaduct.engine.runtime2.model.registry.CheckerResolverBase
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.render
import viaduct.engine.runtime2.model.usedVariables
import viaduct.engine.runtime2.propertytest.PropertyTestJson
import viaduct.engine.runtime2.resolution.framework.FailedCheck
import viaduct.engine.runtime2.resolution.framework.ResolverProviderReadObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.groundedArguments
import viaduct.graphql.schema.ViaductSchema

/** Extract after correctness checks. Non-invocation alone is never evidence of source supply. */
suspend fun ResolverResolutionObservation.coverageRows(
    execution: CoverageExecution,
    bounds: ResolutionWitnessBounds = ResolutionWitnessBounds(),
): List<ResolverCoverageRow> = coverageRecords(execution, bounds).occurrences

suspend fun ResolverResolutionObservation.coverageRecords(
    execution: CoverageExecution,
    bounds: ResolutionWitnessBounds = ResolutionWitnessBounds(),
): ResolverCoverageRecords = ResolverCoverageExtractor(this, execution, bounds).extract()

private class ResolverCoverageExtractor(
    private val observation: ResolverResolutionObservation,
    private val execution: CoverageExecution,
    private val bounds: ResolutionWitnessBounds,
) {
    private val operation = observation.operation
    private val fragmentProfiles = mutableMapOf<ViaductSchema.ObjectField, ObjectFragmentProfile>()

    suspend fun extract(): ResolverCoverageRecords {
        val discoveredRoots = collectRoots()
        val collectedFields = collectFields(discoveredRoots)
        val roots = orderRoots(discoveredRoots)
        val rootOrder = IdentityHashMap<CoverageRoot, Int>().apply {
            roots.forEachIndexed { index, root -> put(root, index) }
        }
        val fields = collectedFields.sortedBy { rootOrder.getValue(it.root) }
        val rootsByResult = IdentityHashMap<ObjectEngineResult, CoverageRoot>().apply {
            roots.forEach { put(it.result, it) }
        }
        val paths = CoveragePathEncoder(operation, fields)
        val queryObserver = operation.resolutionObserver as? CorrectnessResolverObserver
            ?: error("RFC-271 coverage requires checker invocation observations")
        val supplied =
            roots.filter(CoverageRoot::hasValidatedSourceProvenance)
                .flatMapTo(mutableSetOf()) { it.result.sourceSuppliedResolverOccurrences(operation) }
        // Query-fragment roots are partial inputs checked in their owner resolver's context, so
        // they cannot be checked as complete standalone results. A registered field that was
        // activated there, had valid arguments, and has no recorded invocation was supplied by
        // the source object in that validated fragment.
        val appliedOccurrences = observation.appliedResolverOccurrences
        if (appliedOccurrences != null) {
            fields.filter { field ->
                CoverageRootKind.QUERY_FRAGMENT in field.root.kinds &&
                    field.key.field in operation.world.resolverRegistry &&
                    field.key.groundedArguments(operation) != Arguments.Error &&
                    ResolverOccurrenceId.at(field.root.result, field.path) !in appliedOccurrences
            }.mapTo(supplied) { field -> ResolverOccurrenceId.at(field.root.result, field.path) }
        }
        val occurrencesByIdentity = fields.associate { field ->
            ResolverOccurrenceId.at(field.root.result, field.path) to occurrenceRow(
                field,
                supplied,
                paths,
                queryObserver,
            )
        }
        val csvOccurrences = occurrencesByIdentity.values.toList()
        val occurrences = csvOccurrences.filter { it.occurrenceKind != CoverageOccurrenceKind.PASSIVE_FIELD }
        val observedCheckers = queryObserver.allCheckerInvocations()
        observedCheckers.forEach { checker ->
            val checkedName =
                when (val target = checker.checkedTarget) {
                    is ResolverTarget.FieldCheckerTarget -> "${target.field.containingDef.name}.${target.field.name}"
                    is ResolverTarget.TypeCheckerTarget -> target.type.name
                    else -> target.toString()
                }
            val represented =
                when (val target = checker.checkedTarget) {
                    is ResolverTarget.FieldCheckerTarget -> fields.any {
                        it.root.result === checker.logicalQueryRoot && it.path == checker.occurrencePath && it.key.field == target.field
                    }
                    is ResolverTarget.TypeCheckerTarget -> fields.any {
                        it.root.result === checker.logicalQueryRoot && it.path.dropLast(1) == checker.occurrencePath && it.owner.type == target.type
                    }
                    else -> false
                }
            check(represented) {
                "Observed ${checker.checkerKind} on $checkedName at ${checker.occurrencePath} " +
                    "has no activated field occurrence row in the RFC-271 coverage CSV"
            }
        }
        val checkerOccurrences = observedCheckers.map { checker ->
            val checkerId = ResolverOccurrenceId.at(checker.logicalQueryRoot, checker.occurrencePath)
            val root = requireNotNull(rootsByResult[checker.logicalQueryRoot]) { "Checker invocation root was not recorded" }
            val checkerResolver =
                when (val target = checker.checkedTarget) {
                    is ResolverTarget.FieldCheckerTarget -> requireNotNull(operation.world.resolverRegistry.fieldChecker(target.field))
                    is ResolverTarget.TypeCheckerTarget -> requireNotNull(operation.world.resolverRegistry.typeChecker(target.type))
                    else -> error("Unsupported checker target: $target")
                }
            val definitions = checkerResolver.variables.values
            CheckerCoverageOccurrence(
                execution = execution,
                occurrenceId = paths.id(checkerId),
                occurrencePath = paths.path(root, checker.occurrencePath),
                checkerKind = checker.checkerKind,
                checkedCoordinate =
                    when (checker.checkedTarget) {
                        is ResolverTarget.FieldCheckerTarget -> "${checker.checkedCoordinate.containingDef.name}.${checker.checkedCoordinate.name}"
                        is ResolverTarget.TypeCheckerTarget -> checker.checkedType.name
                        else -> error("Unsupported checker target: ${checker.checkedTarget}")
                    },
                variableBindingSources = definitions.resolverVariableBindingSources(),
                maxArgumentPathDepth = definitions.filterIsInstance<VariableDefinition.FromArgument>().maxOfOrNull { it.inputPath.size } ?: 0,
                correspondingResolverRole = occurrencesByIdentity[checkerId]?.resolutionRole,
            )
        }
        val dependencies = dependencyRows(rootsByResult, paths)
        return ResolverCoverageRecords(occurrences, dependencies, checkerOccurrences, csvOccurrences, ownerCoordinates = paths.ownerCoordinates())
    }

    /** Prefer the more specific query-fragment label when one result appears in both collections. */
    private fun collectRoots(): List<CoverageRoot> {
        val roots = mutableListOf<CoverageRoot>()
        val byResult = IdentityHashMap<ObjectEngineResult, CoverageRoot>()

        fun addRoot(
            result: ObjectEngineResult,
            kind: CoverageRootKind,
            stableKey: String = "",
        ) {
            val role = CoverageRootRole(kind, stableKey)
            val existing = byResult[result]
            if (existing != null) {
                existing.addRole(role)
                return
            }
            val root = CoverageRoot(result).apply { addRole(role) }
            roots += root
            byResult[result] = root
        }

        addRoot(observation.result, CoverageRootKind.OPERATION_RESULT)
        val queryObserver =
            operation.resolutionObserver as? CorrectnessResolverObserver
                ?: error("RFC-271 coverage requires a CorrectnessResolverObserver to record query-fragment roots")
        queryObserver.allQueryOERs().keys.forEach { result -> addRoot(result, CoverageRootKind.QUERY_OER) }
        queryObserver.allQueryFragmentResults().values.flatten().forEach { result ->
            addRoot(result, CoverageRootKind.QUERY_FRAGMENT)
        }
        observation.providerReadObservations.forEach { read ->
            addRoot(read.provider.root, CoverageRootKind.PROVIDER, stableOccurrenceKey(read.provider.path, read.provider.field))
            addRoot(read.consumer.root, CoverageRootKind.CONSUMER, stableOccurrenceKey(read.consumer.path, read.consumer.field))
        }
        return roots
    }

    private fun orderRoots(roots: List<CoverageRoot>): List<CoverageRoot> {
        val orderedRoots = roots.sortedWith(compareBy(CoverageRoot::stableSortPriority, CoverageRoot::stableSortKey, CoverageRoot::stableSignature))
        val nextIndexByKind = mutableMapOf<CoverageRootKind, Int>()
        orderedRoots.forEach { root ->
            root.kinds.sortedBy(CoverageRootKind::priority).forEach { kind ->
                if (kind != CoverageRootKind.OPERATION_RESULT) {
                    val nextIndex = (nextIndexByKind[kind] ?: 0) + 1
                    root.setIndex(kind, nextIndex)
                    nextIndexByKind[kind] = nextIndex
                }
            }
        }
        return orderedRoots
    }

    private fun stableOccurrenceKey(
        path: List<PathComponent>,
        field: ViaductSchema.ObjectField,
    ): String =
        PropertyTestJson.write(
            mapOf(
                "path" to path.map(::stablePathComponent),
                "field" to "${field.containingDef.name}.${field.name}",
            ),
        ).trimEnd()

    private fun stableProviderReadKey(
        read: ResolverProviderReadObservation,
        rootsByResult: IdentityHashMap<ObjectEngineResult, CoverageRoot>,
    ): String =
        PropertyTestJson.write(
            listOf(
                mapOf(
                    "root" to rootsByResult.getValue(read.provider.root).signatureDigest,
                    "occurrence" to stableOccurrenceKey(read.provider.path, read.provider.field),
                ),
                mapOf(
                    "root" to rootsByResult.getValue(read.consumer.root).signatureDigest,
                    "occurrence" to stableOccurrenceKey(read.consumer.path, read.consumer.field),
                ),
                read.variableName,
                read.providerFragment.name,
                read.outcome.name,
            ),
        ).trimEnd()

    private fun providerReadsInStableOrder(rootsByResult: IdentityHashMap<ObjectEngineResult, CoverageRoot>): List<ResolverProviderReadObservation> =
        observation.providerReadObservations
            .map { it to stableProviderReadKey(it, rootsByResult) }
            .sortedBy { it.second }
            .map { it.first }

    private fun stablePathComponent(component: PathComponent): Map<String, Any?> =
        when (component) {
            is ListEngineResult.Index -> mapOf("index" to component.index)
            is ObjectEngineResult.ObjectKey -> mapOf(
                "field" to "${component.field.containingDef.name}.${component.field.name}",
                "arguments" to component.arguments.resolutionFingerprint(component.field).value,
                "responseKey" to (component as? ObjectEngineResult.MutationKey)?.responseKey,
            )
        }

    private fun stableCellKey(
        path: List<PathComponent>,
        outputKind: String,
    ): String =
        PropertyTestJson.write(
            mapOf("path" to path.map(::stablePathComponent), "output" to outputKind),
        ).trimEnd()

    private suspend fun collectFields(roots: List<CoverageRoot>): List<CoverageField> {
        val fields = mutableListOf<CoverageField>()
        var visited = 0

        suspend fun visit(
            root: CoverageRoot,
            value: EngineResult?,
            path: List<PathComponent>,
        ) {
            if (++visited > bounds.maxResultNodes) {
                throw ResolutionWitnessBoundExceededException("coverage-result-node", bounds.maxResultNodes)
            }
            when (value) {
                is ObjectEngineResult -> value.keys.sortedWith(
                    compareBy(
                        { it.field.name },
                        { it.arguments.resolutionFingerprint(it.field).value },
                        { (it as? ObjectEngineResult.MutationKey)?.responseKey.orEmpty() },
                    )
                ).forEach { key ->
                    val fieldPath = path + key
                    val cell = value.getCell(key)
                    if (!cell.fetchActivated()) {
                        root.addSortSegment(stableCellKey(fieldPath, "inactive"))
                        return@forEach
                    }
                    check(cell.value.isCompleted) { "Coverage requires a completed execution" }
                    val child = cell.value.get()
                    root.addSortSegment(stableCellKey(fieldPath, child.outputKind().name))
                    if (isCoverageOccurrence(root, value, fieldPath, key.field)) {
                        fields += CoverageField(root, key, fieldPath, child, value)
                    }
                    if (key !is ObjectEngineResult.ParentKey) visit(root, child, fieldPath)
                }
                is ListEngineResult -> value.forEachIndexed { index, cell ->
                    val elementPath = path + ListEngineResult.Index.of(index)
                    if (cell.fetchActivated()) {
                        check(cell.value.isCompleted) { "Coverage requires a completed execution" }
                        val child = cell.value.get()
                        root.addSortSegment(stableCellKey(elementPath, child.outputKind().name))
                        visit(root, child, elementPath)
                    } else {
                        root.addSortSegment(stableCellKey(elementPath, "inactive"))
                    }
                }
            }
        }

        roots.forEach { visit(it, it.result, emptyList()) }
        return fields
    }

    private fun isCoverageOccurrence(
        root: CoverageRoot,
        owner: ObjectEngineResult,
        path: List<PathComponent>,
        field: ViaductSchema.ObjectField,
    ): Boolean {
        val registry = operation.world.resolverRegistry
        return field in registry ||
            registry.fieldChecker(field) != null ||
            registry.typeChecker(owner.type)
                ?.isApplicable(root.result, path.dropLast(1), operation.engineExecutionContext) == true
    }

    private suspend fun occurrenceRow(
        occurrence: CoverageField,
        supplied: Set<ResolverOccurrenceId>,
        paths: CoveragePathEncoder,
        queryObserver: CorrectnessResolverObserver,
    ): ResolverCoverageRow {
        val key = occurrence.key
        val occurrenceId = ResolverOccurrenceId.at(occurrence.root.result, occurrence.path)
        val arguments = key.groundedArguments(operation)
        val hasValueResolver = key.field in operation.world.resolverRegistry
        val nodeIdentity =
            if (key.field.containingDef.name == "Query" && key.field.name == "node") {
                (arguments as? Arguments.Resolved)?.fieldValues?.get("id") as? String
            } else {
                null
            }?.let { encodedId -> decodeNodeReferenceId(key.field, encodedId) }
        val resolver = if (hasValueResolver) operation.world.resolverRegistry.resolver(key.field).declaredDependencies else null
        val sources = resolver?.variables?.values.orEmpty()
        val ownerPath = occurrence.path.dropLast(1)
        val fieldChecker = operation.world.resolverRegistry.fieldChecker(key.field)
        val typeChecker = operation.world.resolverRegistry.typeChecker(occurrence.owner.type)
        val checkerInvocations = queryObserver.allCheckerInvocations()
        val fieldCheckerInvocationCount = checkerInvocations.count {
            it.checkerKind == viaduct.engine.runtime2.resolution.framework.CheckerKind.FIELD &&
                it.checkedTarget == ResolverTarget.FieldCheckerTarget(key.field) &&
                it.logicalQueryRoot === occurrence.root.result && it.occurrencePath == occurrence.path
        }
        val typeCheckerInvocationCount = checkerInvocations.count {
            it.checkerKind == viaduct.engine.runtime2.resolution.framework.CheckerKind.TYPE &&
                it.checkedTarget == ResolverTarget.TypeCheckerTarget(occurrence.owner.type) &&
                it.logicalQueryRoot === occurrence.root.result && it.occurrencePath == ownerPath
        }
        val typeCheckerApplicable = typeChecker?.isApplicable(occurrence.root.result, ownerPath, operation.engineExecutionContext) == true
        val containingObjectId = ResolverOccurrenceId.at(occurrence.root.result, ownerPath)
        val fieldCheckCoverage =
            fieldChecker?.let {
                checkerCoverage(it, occurrence.owner, containingObjectId, queryObserver, fieldCheckerInvocationCount > 0, includeObjectCount = true)
            }
        val typeCheckCoverage =
            typeChecker?.takeIf { typeCheckerApplicable }?.let {
                checkerCoverage(it, occurrence.owner, containingObjectId, queryObserver, typeCheckerInvocationCount > 0, includeObjectCount = false)
            }
        val role = when {
            !hasValueResolver -> ResolutionRole.UNKNOWN
            occurrenceId in observation.appliedResolverOccurrences.orEmpty() -> ResolutionRole.INVOKED
            arguments == Arguments.Error -> ResolutionRole.ARGUMENT_ERROR_NOT_INVOKED
            occurrenceId in supplied -> ResolutionRole.SOURCE_SUPPLIED
            else -> ResolutionRole.UNKNOWN
        }

        return ResolverCoverageRow(
            runId = execution.runId,
            executionId = execution.executionId,
            batchId = execution.test.batchId,
            schemaId = execution.test.schemaId,
            registryId = execution.test.registryId,
            queryId = execution.test.queryId,
            occurrenceId = paths.id(occurrenceId),
            containingObjectOccurrenceId = paths.id(ResolverOccurrenceId.at(occurrence.root.result, ownerPath)),
            resultPath = paths.path(occurrence.root, occurrence.path),
            fieldCoordinate = "${key.field.containingDef.name}.${key.field.name}",
            resolverName = when {
                nodeIdentity != null -> nodeIdentity.type.name
                hasValueResolver -> "${key.field.containingDef.name}.${key.field.name}"
                else -> ""
            },
            resolverType = if (nodeIdentity != null) ResolverType.NODE else ResolverType.FIELD,
            resolutionRole = role,
            locus = when {
                ownerPath.isEmpty() -> ResolverLocus.QUERY_ROOT
                ownerPath.last() is ListEngineResult.Index -> ResolverLocus.LIST_ELEMENT_OBJECT
                else -> ResolverLocus.OTHER_OBJECT
            },
            stampClass = if (key.arguments.usedVariables().isEmpty()) StampClass.VARIABLE_FREE else StampClass.OCCURRENCE_STAMPED,
            listAncestorCount = ownerPath.count { it is ListEngineResult.Index },
            variableBindingSources = sources.resolverVariableBindingSources(),
            maxProviderPathDepth = sources.filterIsInstance<VariableDefinition.FromField>().maxProviderPathDepth(),
            maxArgumentPathDepth = sources.filterIsInstance<VariableDefinition.FromArgument>().maxOfOrNull { it.inputPath.size } ?: 0,
            argumentState = arguments.argumentState(),
            declaredOutputShape = key.field.declaredOutputShape(),
            outputKind = occurrence.value.outputKind(),
            objectFragment = resolver?.let {
                fragmentProfiles.getOrPut(key.field) { ObjectFragmentProfile.of(it.objectFragment, operation.world.resolverRegistry) }.shapeIn(occurrence.owner)
            } ?: ObjectFragmentShape.EMPTY,
            occurrenceKind = when {
                nodeIdentity != null -> CoverageOccurrenceKind.NODE
                hasValueResolver -> CoverageOccurrenceKind.FIELD
                else -> CoverageOccurrenceKind.PASSIVE_FIELD
            },
            hasFieldCheck = fieldChecker != null,
            fieldCheckInvoked = fieldCheckerInvocationCount > 0,
            fieldCheckInvocationCount = fieldCheckerInvocationCount,
            fieldCheckResult = checkerResultKind(occurrence.owner.getCell(key).fieldCheckerResult, fieldChecker != null),
            hasTypeCheck = typeCheckerApplicable,
            typeCheckInvoked = typeCheckerInvocationCount > 0,
            typeCheckInvocationCount = typeCheckerInvocationCount,
            typeCheckResult = checkerResultKind(occurrence.owner.typeCheckerResult, typeCheckerApplicable),
            fieldCheckCoverage = fieldCheckCoverage,
            typeCheckCoverage = typeCheckCoverage,
        )
    }

    private suspend fun checkerCoverage(
        checker: CheckerResolverBase<*>,
        owner: ObjectEngineResult,
        ownerId: ResolverOccurrenceId,
        queryObserver: CorrectnessResolverObserver,
        invoked: Boolean,
        includeObjectCount: Boolean,
    ): CheckerFragmentCoverage {
        val variables = checker.variables.values
        val registry = operation.world.resolverRegistry
        val objectProfiles =
            checker.instantiateObjectMaterializationSelections(ownerId).values.map { selections ->
                ObjectFragmentProfile.of(SelectionForestFactory().constructionSelections(selections), registry)
            }
        val queryProfiles =
            checker.instantiateQueryMaterializationSelections(ownerId).values.map { selections ->
                ObjectFragmentProfile.of(SelectionForestFactory().constructionSelections(selections), registry)
            }
        val queryRoots = if (invoked) queryObserver.queryFragmentResults(checker.target, ownerId) else emptyList()
        val objectFailedReads = measureFailedResolverReads(objectProfiles, listOf(owner), invoked)
        val queryFailedReads = measureFailedResolverReads(queryProfiles, queryRoots, invoked)
        val objectShape = objectProfiles.map(ObjectFragmentProfile::staticShape).maxShape().copy(failedResolverReads = objectFailedReads ?: 0)
        val queryShape = queryProfiles.map(ObjectFragmentProfile::staticShape).maxShape().copy(failedResolverReads = queryFailedReads ?: 0)
        return CheckerFragmentCoverage(
            variableBindingSources = variables.resolverVariableBindingSources(),
            maxProviderPathDepth = variables.filterIsInstance<VariableDefinition.FromField>().maxProviderPathDepth(),
            maxArgumentPathDepth =
                if (checker.target is ResolverTarget.TypeCheckerTarget) {
                    null
                } else {
                    variables.filterIsInstance<VariableDefinition.FromArgument>().maxOfOrNull { it.inputPath.size } ?: 0
                },
            objectFragmentCount = if (includeObjectCount) objectProfiles.count { it.staticShape.selections > 0 } else 0,
            objectFragment = objectShape,
            queryFragment = queryShape,
            objectFragmentFailedResolverReads = objectFailedReads,
            queryFragmentFailedResolverReads = queryFailedReads,
        )
    }

    private suspend fun measureFailedResolverReads(
        profiles: List<ObjectFragmentProfile>,
        roots: List<ObjectEngineResult>,
        invoked: Boolean,
    ): Int? {
        if (profiles.none(ObjectFragmentProfile::hasDirectResolverReads)) return 0
        if (!invoked || roots.isEmpty()) return null
        val measurements =
            profiles.flatMap { profile ->
                if (!profile.hasDirectResolverReads) {
                    listOf(0)
                } else {
                    roots.map { root -> profile.failedResolverReadsIn(root) }
                }
            }
        return measurements.takeIf { values -> values.all { it != null } }?.filterNotNull()?.maxOrNull()
    }

    private fun List<ObjectFragmentShape>.maxShape(): ObjectFragmentShape {
        if (isEmpty()) return ObjectFragmentShape.EMPTY
        return ObjectFragmentShape(
            selections = maxOf { it.selections },
            depth = maxOf { it.depth },
            resolverFields = maxOf { it.resolverFields },
            nestedResolverFields = maxOf { it.nestedResolverFields },
            listTraversals = maxOf { it.listTraversals },
            typeConditionedSelections = maxOf { it.typeConditionedSelections },
            parentTraversals = 0,
            failedResolverReads = maxOf { it.failedResolverReads },
        )
    }

    private fun checkerResultKind(
        promise: Promise<CheckerResult?>,
        applicable: Boolean
    ): CheckerResultKind? {
        if (!promise.isCompleted) {
            check(!applicable) { "Coverage requires a completed result for every applicable checker" }
            return null
        }
        return try {
            when (promise.get()) {
                null -> null
                CheckerResult.Success -> CheckerResultKind.SUCCESS
                is FailedCheck -> CheckerResultKind.EXCEPTION
                is CheckerResult.Error -> CheckerResultKind.ERROR
            }
        } catch (_: Exception) {
            CheckerResultKind.EXCEPTION
        }
    }

    private suspend fun dependencyRows(
        rootsByResult: IdentityHashMap<ObjectEngineResult, CoverageRoot>,
        paths: CoveragePathEncoder,
    ): List<ResolverDependencyRow> {
        fun rootFor(result: ObjectEngineResult): CoverageRoot = requireNotNull(rootsByResult[result]) { "Provider read used a result root that was not recorded" }

        return providerReadsInStableOrder(rootsByResult)
            .map { read ->
                val provider = read.provider
                val consumer = read.consumer
                val providerRoot = rootFor(provider.root)
                val consumerRoot = rootFor(consumer.root)
                ResolverDependencyRow(
                    execution = execution,
                    provider = ResolverDependencyOccurrence(
                        occurrenceId = paths.id(ResolverOccurrenceId.at(providerRoot.result, provider.path)),
                        fieldCoordinate = "${provider.field.containingDef.name}.${provider.field.name}",
                        occurrenceCoordinate = paths.path(providerRoot, provider.path),
                    ),
                    providerSource = read.providerFragment.variableBindingSource(),
                    providerOutcome = read.outcome,
                    consumer = ResolverDependencyOccurrence(
                        occurrenceId = paths.id(ResolverOccurrenceId.at(consumerRoot.result, consumer.path)),
                        fieldCoordinate = "${consumer.field.containingDef.name}.${consumer.field.name}",
                        occurrenceCoordinate = paths.path(consumerRoot, consumer.path),
                    ),
                    variableName = read.variableName,
                )
            }
    }
}

private class CoveragePathEncoder(
    private val operation: SharedOperationContext<*>,
    occurrences: List<CoverageField>,
) {
    private val ids = linkedMapOf<ResolverOccurrenceId, String>()
    private val coordinates = linkedMapOf<ResolverOccurrenceId, String>()
    private val occurrencesById = occurrences.associateBy { ResolverOccurrenceId.at(it.root.result, it.path) }
    private val coordinatesInProgress = mutableSetOf<ResolverOccurrenceId>()
    private val ownersByDigest = linkedMapOf<String, String>()

    init {
        occurrencesById.keys.forEach(::id)
        occurrencesById.keys.forEach(::coordinateFor)
    }

    fun id(occurrence: ResolverOccurrenceId): String = ids.getOrPut(occurrence) { "occurrence-${ids.size + 1}" }

    private fun coordinateFor(occurrence: ResolverOccurrenceId): String? {
        coordinates[occurrence]?.let { return it }
        val field = occurrencesById[occurrence] ?: return null
        if (!coordinatesInProgress.add(occurrence)) return null
        return try {
            coordinate(field.root, field.path).also { coordinates[occurrence] = it }
        } finally {
            coordinatesInProgress.remove(occurrence)
        }
    }

    fun path(
        root: CoverageRoot,
        path: List<PathComponent>,
    ): String = encodePath(root.label, path)

    fun coordinate(
        root: CoverageRoot,
        path: List<PathComponent>,
    ): String = encodePath(root.stableLabel, path)

    private fun encodePath(
        rootLabel: String,
        path: List<PathComponent>,
    ): String =
        PropertyTestJson.write(
            mapOf(
                "root" to rootLabel,
                "path" to path.map { component ->
                    when (component) {
                        is ListEngineResult.Index -> mapOf("index" to component.index)
                        is ObjectEngineResult.ObjectKey -> mapOf(
                            "field" to "${component.field.containingDef.name}.${component.field.name}",
                            "arguments" to component.groundedArguments(operation).resolutionFingerprint(component.field).value,
                            "expressions" to if (component.arguments == Arguments.Error) "ERROR" else expression(component.arguments.fieldExpressions()),
                            "responseKey" to (component as? ObjectEngineResult.MutationKey)?.responseKey,
                        )
                    }
                },
            )
        ).trimEnd()

    /**
     * Identifies an owner by a digest of its coordinate rather than embedding the coordinate itself.
     * An owner's coordinate already contains the coordinates of its own owners, so embedding it
     * grew exponentially with the depth of an owner chain (and re-escaped the JSON at every level),
     * which overran Jackson's maximum string length on deep generated schemas.
     */
    private fun digest(coordinate: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(coordinate.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
        val previous = ownersByDigest.putIfAbsent(digest, coordinate)
        check(previous == null || previous == coordinate) { "Owner coordinate digest $digest collides for distinct coordinates" }
        return digest
    }

    /** Maps each owner digest written into a coordinate back to the coordinate it stands for, so a digest can be resolved when diagnosing a failure. */
    fun ownerCoordinates(): Map<String, String> = ownersByDigest.toMap()

    private fun expression(value: Any?): Any? =
        when (value) {
            is Arguments.Variable -> mapOf(
                "variable" to value.variableName,
                "target" to value.target.render(),
                "owner" to value.instanceId?.resolverOccurrenceId?.let(::coordinateFor)?.let(::digest),
            )
            is Map<*, *> -> value.entries.associate { it.key.toString() to expression(it.value) }
            is List<*> -> value.map(::expression)
            null -> null
            else -> value.toString()
        }
}

private enum class CoverageRootKind(
    val prefix: String,
    val priority: Int,
) {
    OPERATION_RESULT("result", 0),
    QUERY_FRAGMENT("queryFragment", 1),
    QUERY_OER("queryOer", 2),
    PROVIDER("providerRoot", 3),
    CONSUMER("consumerRoot", 4),
}

private data class CoverageRootRole(val kind: CoverageRootKind, val stableKey: String)

private class CoverageRoot(
    val result: ObjectEngineResult,
) {
    private val roles = linkedMapOf<CoverageRootKind, MutableSet<String>>()
    private val indices = mutableMapOf<CoverageRootKind, Int>()
    private val sortSegments = mutableListOf<String>()

    private var cachedSortKey: String? = null
    private var cachedSignature: String? = null
    private var cachedSignatureDigest: String? = null

    fun addRole(role: CoverageRootRole) {
        roles.getOrPut(role.kind) { linkedSetOf() } += role.stableKey
        cachedSortKey = null
    }

    fun setIndex(
        kind: CoverageRootKind,
        index: Int,
    ) {
        indices[kind] = index
    }

    fun addSortSegment(segment: String) {
        sortSegments += segment
        cachedSignature = null
        cachedSignatureDigest = null
    }

    val kinds: Set<CoverageRootKind> get() = roles.keys
    val stableLabel: String get() = kinds.sortedBy(CoverageRootKind::priority).joinToString("+") { it.prefix }
    val stableSortPriority: Int get() = roles.keys.minOf(CoverageRootKind::priority)

    /** Every cell under the root, so it grows with the root's result tree; built once because the root sort and every provider read use it. */
    val stableSignature: String
        get() = cachedSignature ?: sortSegments.joinToString("\u0000").also { cachedSignature = it }

    /**
     * A fixed-size stand-in for [stableSignature]. A provider-read key names two roots, and embedding their
     * signatures made each key as large as a result tree: a batch with a root of 1.7 MB and 972 reads held
     * about 3.6 GB of keys until they were sorted.
     */
    val signatureDigest: String
        get() = cachedSignatureDigest ?: MessageDigest.getInstance(
            "SHA-256"
        ).digest(stableSignature.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.also { cachedSignatureDigest = it }

    val stableSortKey: String
        get() = cachedSortKey ?: roles.flatMap { (kind, stableKeys) -> stableKeys.map { "${kind.priority}:$it" } }
            .sorted()
            .joinToString("\u0000")
            .also { cachedSortKey = it }

    val label: String
        get() =
            roles.keys.sortedBy(CoverageRootKind::priority).joinToString("+") { kind ->
                if (kind == CoverageRootKind.OPERATION_RESULT) kind.prefix else "${kind.prefix}-${requireNotNull(indices[kind])}"
            }

    fun hasValidatedSourceProvenance(): Boolean {
        return CoverageRootKind.OPERATION_RESULT in roles
    }
}

private data class CoverageField(
    val root: CoverageRoot,
    val key: ObjectEngineResult.ObjectKey,
    val path: List<PathComponent>,
    val value: EngineResult?,
    val owner: ObjectEngineResult,
)

private fun Arguments.argumentState(): ArgumentState =
    when {
        this == Arguments.Error -> ArgumentState.ERROR
        this is Arguments.Resolved && fieldValues.isEmpty() -> ArgumentState.NONE
        this is Arguments.Resolved && fieldValues.values.any(::containsNull) -> ArgumentState.CONTAINS_NULL
        else -> ArgumentState.RESOLVED
    }

private fun ViaductSchema.ObjectField.declaredOutputShape(): DeclaredOutputShape =
    when {
        type.isList -> DeclaredOutputShape.LIST
        type.baseTypeDef is ViaductSchema.CompositeTypeDef -> DeclaredOutputShape.OBJECT
        else -> DeclaredOutputShape.SCALAR
    }

internal fun EngineResult?.failedOutput(): Boolean = outputKind().let { it == OutputKind.NULL || it == OutputKind.ERROR }

private fun EngineResult?.outputKind(): OutputKind =
    when (this) {
        null -> OutputKind.NULL
        is ErrorEngineResult -> OutputKind.ERROR
        is ObjectEngineResult -> OutputKind.OBJECT
        is ListEngineResult -> OutputKind.LIST
        else -> OutputKind.SCALAR
    }

private fun ProviderFragment.variableBindingSource(): ResolverVariableBindingSource =
    when (this) {
        ProviderFragment.OBJECT -> ResolverVariableBindingSource.OBJECT_FIELD
        ProviderFragment.QUERY -> ResolverVariableBindingSource.QUERY_FIELD
    }

private fun containsNull(value: Any?): Boolean =
    when (value) {
        null -> true
        is Map<*, *> -> value.values.any(::containsNull)
        is List<*> -> value.any(::containsNull)
        else -> false
    }

@VisibleForTest
fun Iterable<VariableDefinition>.resolverVariableBindingSources(): Set<ResolverVariableBindingSource> =
    mapTo(linkedSetOf()) { source ->
        when (source) {
            VariableDefinition.FromProvider -> ResolverVariableBindingSource.PROVIDER
            is VariableDefinition.FromArgument -> ResolverVariableBindingSource.ARGUMENT
            is VariableDefinition.FromField -> source.providerFragment.variableBindingSource()
        }
    }

@VisibleForTest
fun Iterable<VariableDefinition.FromField>.maxProviderPathDepth(): Int? = maxOfOrNull { it.path.size }
