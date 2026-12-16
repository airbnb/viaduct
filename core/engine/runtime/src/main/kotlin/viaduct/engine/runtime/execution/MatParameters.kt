package viaduct.engine.runtime.execution

import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.runtime.HasResolver
import viaduct.engine.runtime.MatSource
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.mat.KeyTree
import viaduct.engine.runtime.mat.MatLedger
import viaduct.engine.runtime.mat.MatPath
import viaduct.engine.runtime.mat.MatPath.Segment

/**
 * Describes how to execute a resolver for a specific selection shape.
 *
 * @param ledger the ledger responsible for the resolver-owned subtree.
 * @param path the path to the selected object within that subtree.
 * @param requestedShape the exact field keys requested from the owning resolver, rooted at
 *   [ledger].
 * @param parameters the execution parameters used to resolve [requestedShape].
 * @param rootNodeId the intrinsic id when [ledger] is backed by a node reference.
 */
internal data class MatParameters(
    val ledger: MatLedger,
    val path: MatPath,
    val requestedShape: KeyTree,
    val parameters: ExecutionParameters,
    val rootNodeId: String?,
) {
    companion object {
        suspend fun create(
            objectResult: ObjectEngineResultImpl,
            terminalShape: KeyTree,
            terminalParameters: ExecutionParameters,
        ): MatParameters {
            val (source, path) = route(objectResult)
            val covered = if (objectResult.isParentManaged) source.ledger.subtreeAt(path) else null
            return create(source, path, covered, terminalShape, terminalParameters)
        }

        /**
         * Does the work of [create] without suspending. Returns null when parent-managed ownership
         * or coverage needs the suspending path.
         */
        fun createWithoutSuspending(
            objectResult: ObjectEngineResultImpl,
            terminalShape: KeyTree,
            terminalParameters: ExecutionParameters,
        ): MatParameters? {
            val (source, path) = route(objectResult)
            if (objectResult.isParentManaged && source.fieldResolutionPolicy != ResolutionPolicy.PARENT_MANAGED) return null
            val prepared = create(source, path, null, terminalShape, terminalParameters)
            return if (objectResult.isParentManaged && !source.ledger.covers(prepared.requestedShape)) null else prepared
        }

        private val ObjectEngineResultImpl.isParentManaged: Boolean
            get() = checkNotNull(matSource).fieldResolutionPolicy == ResolutionPolicy.PARENT_MANAGED

        /** Finds the ledger that backs [objectResult], and the path to it from that ledger's root. */
        private fun route(objectResult: ObjectEngineResultImpl): Pair<MatSource.Ledger, MatPath> {
            val reversedSegments = mutableListOf<Segment>()
            var current = objectResult
            while (true) {
                when (val source = current.matSource) {
                    is MatSource.Ledger ->
                        return source to MatPath(current.type, reversedSegments.asReversed().toList())
                    is MatSource.Embedded -> {
                        reversedSegments += source.segment
                        current = source.parent
                    }
                    null ->
                        error("MatParameters requires a ledger-backed OER, found no backing at ${current.type.name}")
                }
            }
        }

        /** @param parentManagedCoverage what the ledger covers at [path], for parent-managed objects only. */
        private fun create(
            source: MatSource.Ledger,
            path: MatPath,
            parentManagedCoverage: KeyTree?,
            terminalShape: KeyTree,
            terminalParameters: ExecutionParameters,
        ): MatParameters {
            val readShape =
                if (parentManagedCoverage != null) {
                    terminalShape.filter(
                        FieldOutputSelectionSetFilter(HasResolver.Never) and
                            ParentManagedReadTraversalFilter(parentManagedCoverage),
                    )
                } else {
                    terminalShape.filter { type, key, topLevel ->
                        source.matFilter(type, key, topLevel && path.segments.isEmpty())
                    }
                }
            return createFromLedger(
                ledger = source.ledger,
                path = path,
                terminalShape = readShape.withoutEmptyTypeBranches(),
                terminalParameters = terminalParameters,
                rootNodeId = source.rootNodeId,
            )
        }

        private fun createFromLedger(
            ledger: MatLedger,
            path: MatPath,
            terminalShape: KeyTree,
            terminalParameters: ExecutionParameters,
            rootNodeId: String?,
        ): MatParameters {
            var shape = terminalShape
            if (path.segments.isEmpty()) {
                return MatParameters(
                    ledger = ledger,
                    path = path,
                    requestedShape = shape,
                    parameters = terminalParameters,
                    rootNodeId = rootNodeId,
                )
            }

            var parameters = terminalParameters
            var selectionSet = parameters.selectionSet

            for (index in path.segments.indices.reversed()) {
                val segment = path.segments[index]
                val fieldRoute = parameters.routeFor(segment)
                val parentType = if (index == 0) path.rootType else path.segments[index - 1].type

                shape = shape.wrappedIn(
                    parentType,
                    segment.key,
                )
                selectionSet = selectionSet.wrappedIn(
                    fieldRoute.field,
                    fieldRoute.fieldParameters,
                )
                parameters = fieldRoute.parentParameters.copy(
                    coercedVariables = parameters.coercedVariables,
                    queryPlan = parameters.queryPlan,
                    queryPlanIndex = parameters.queryPlanIndex,
                    selectionSet = selectionSet,
                    // Rebuilding the parent path does not start another Mat, so keep the current depth.
                    matBatchDepth = terminalParameters.matBatchDepth,
                )
            }

            return MatParameters(
                ledger = ledger,
                path = path,
                requestedShape = shape.withoutEmptyTypeBranches(),
                parameters = parameters,
                rootNodeId = rootNodeId,
            )
        }
    }
}

private data class FieldRoute(
    val fieldParameters: ExecutionParameters,
    val parentParameters: ExecutionParameters,
    val field: CollectedField,
)

private fun ExecutionParameters.routeFor(segment: Segment): FieldRoute {
    tailrec fun loop(parameters: ExecutionParameters): FieldRoute {
        val origin = parameters.executionOrigin

        val parentParameters = when (origin) {
            ExecutionOrigin.Root ->
                error("Missing ExecutionParameters for materialized segment $segment")
            is ExecutionOrigin.Field -> origin.parameters
            is ExecutionOrigin.ObjectTraversal -> origin.parameters
            is ExecutionOrigin.ChildQueryPlan -> origin.parameters
        }

        // Object traversal and child-plan frames may carry surrounding field context, but only a
        // Field frame owns the field and the variable scope under which it was collected.
        val field = if (origin is ExecutionOrigin.Field) {
            checkNotNull(parameters.field)
        } else {
            null
        }
        return if (field != null && parameters.matches(segment, field)) {
            FieldRoute(parameters, parentParameters, field)
        } else {
            loop(parentParameters)
        }
    }

    return loop(this)
}

private fun ExecutionParameters.matches(
    segment: Segment,
    field: CollectedField,
): Boolean = FieldExecutionHelpers.buildOERKeyForField(this, field) == segment.key

private fun QueryPlan.SelectionSet.wrappedIn(
    field: CollectedField,
    fieldParameters: ExecutionParameters,
): QueryPlan.SelectionSet {
    // Ancestor variables belong to the frame that originally collected the field. Close them
    // before attaching a terminal selection set from a later plan.
    val closedField = VariableInliner(fieldParameters).shallowInline(field)
    return QueryPlan.SelectionSet(
        fieldParameters.currentObjectEngineResult.type,
        closedField.occurrences.map { it.field.copy(selectionSet = this) },
    )
}
