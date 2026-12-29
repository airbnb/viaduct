package viaduct.engine.runtime2.model.registry

import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.argumentsOfGround
import viaduct.graphql.schema.ViaductSchema

/** Executes one type checker from its named materialized input pairs. */
typealias TypeCheckerFunction =
    suspend (
        Map<String, CheckerInput>,
        ResolutionExecutionContext,
    ) -> CheckerResult

/**
 * A type checker supplied by the reasoning world's external resolver registry.
 *
 * A type-checker occurrence is owned by its checked concrete object type and has no field argument
 * tuple. Its named fragment pairs may therefore define from-field and provider variables, but not
 * from-argument variables.
 */
class TypeCheckerResolver private constructor(
    target: ResolverTarget.TypeCheckerTarget,
    fragmentTemplates: Map<String, ResolverFragmentTemplates>,
    private val queryType: ViaductSchema.Object,
    selectionForestFactory: SelectionForestFactory,
    private val applicability: (ObjectEngineResult, List<PathComponent>) -> Boolean,
    private val applicabilityForExecution: (EngineExecutionContext?, ObjectEngineResult, List<PathComponent>) -> Boolean,
    private val function: TypeCheckerFunction,
) : CheckerResolverBase<ResolverTarget.TypeCheckerTarget>(target, fragmentTemplates, queryType, selectionForestFactory) {
    /** A pure, total metadata predicate: never read result data or initiate execution here. */
    fun isApplicable(
        root: ObjectEngineResult,
        path: List<PathComponent>,
        executionContext: EngineExecutionContext?,
    ): Boolean = applicability(root, path) && applicabilityForExecution(executionContext, root, path)

    /** Runs each named provider with the type checker's empty argument tuple. */
    suspend fun provideVariables(): Map<String, viaduct.engine.runtime2.model.EngineInputData?> = super.provideVariables(argumentsOfGround(emptyMap()))

    suspend operator fun invoke(
        inputs: Map<String, CheckerInput>,
        executionContext: ResolutionExecutionContext,
    ): CheckerResult = function(inputs, executionContext)

    /** Returns this checker with every prepared selection created by its world's [selectionForestFactory]. */
    internal fun preparedWith(selectionForestFactory: SelectionForestFactory): TypeCheckerResolver =
        if (this.selectionForestFactory === selectionForestFactory) {
            this
        } else {
            TypeCheckerResolver(target, fragmentTemplates, queryType, selectionForestFactory, applicability, applicabilityForExecution, function)
        }

    companion object {
        /**
         * Prepares a checker with [selectionForestFactory]. World preparation supplies the world's factory;
         * a checker built before its world uses an isolated one until its registry adopts it.
         */
        fun of(
            type: ViaductSchema.Object,
            queryType: ViaductSchema.Object,
            fragmentTemplates: Map<String, ResolverFragmentTemplates> = emptyMap(),
            /** Airbnb-only applicability hook; OSS callers should keep the default. */
            isApplicable: (ObjectEngineResult, List<PathComponent>) -> Boolean = { _, _ -> true },
            /** Airbnb-only applicability hook; OSS callers should keep the default. */
            isApplicableForExecution: (EngineExecutionContext?, ObjectEngineResult, List<PathComponent>) -> Boolean = { _, _, _ -> true },
            selectionForestFactory: SelectionForestFactory = SelectionForestFactory(),
            function: TypeCheckerFunction,
        ): TypeCheckerResolver =
            TypeCheckerResolver(
                target = ResolverTarget.TypeCheckerTarget(type),
                fragmentTemplates = fragmentTemplates,
                queryType = queryType,
                selectionForestFactory = selectionForestFactory,
                applicability = isApplicable,
                applicabilityForExecution = isApplicableForExecution,
                function = function,
            )
    }
}
