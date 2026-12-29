package viaduct.engine.runtime2.model.registry

import viaduct.engine.api.CheckerResult
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.isParentField
import viaduct.graphql.schema.ViaductSchema

/** Executes one field checker from its resolved arguments and named materialized input pairs. */
typealias FieldCheckerFunction =
    suspend (
        Arguments.Resolved,
        Map<String, CheckerInput>,
        ResolutionExecutionContext,
    ) -> CheckerResult

/**
 * A field checker supplied by the reasoning world's external resolver registry.
 *
 * [CheckerResolverBase] owns the named fragment-pair mechanics shared by checker kinds. A field
 * checker adds the checked field target and evaluates its function with that field occurrence's
 * arguments.
 */
class FieldCheckerResolver private constructor(
    target: ResolverTarget.FieldCheckerTarget,
    fragmentTemplates: Map<String, ResolverFragmentTemplates>,
    private val queryType: ViaductSchema.Object,
    selectionForestFactory: SelectionForestFactory,
    private val function: FieldCheckerFunction,
) : CheckerResolverBase<ResolverTarget.FieldCheckerTarget>(target, fragmentTemplates, queryType, selectionForestFactory) {
    init {
        require(!target.field.isParentField()) {
            "@parent field ${target.field.containingDef.name}/${target.field.name} cannot have a field checker"
        }
    }

    /** Runs each named provider with this field occurrence's arguments. */
    public override suspend fun provideVariables(arguments: Arguments.Resolved): Map<String, viaduct.engine.runtime2.model.EngineInputData?> = super.provideVariables(arguments)

    suspend operator fun invoke(
        arguments: Arguments.Resolved,
        inputs: Map<String, CheckerInput>,
        executionContext: ResolutionExecutionContext,
    ): CheckerResult = function(arguments, inputs, executionContext)

    /** Returns this checker with every prepared selection created by its world's [selectionForestFactory]. */
    internal fun preparedWith(selectionForestFactory: SelectionForestFactory): FieldCheckerResolver =
        if (this.selectionForestFactory === selectionForestFactory) {
            this
        } else {
            FieldCheckerResolver(target, fragmentTemplates, queryType, selectionForestFactory, function)
        }

    companion object {
        /**
         * Prepares a checker with [selectionForestFactory]. World preparation supplies the world's factory;
         * a checker built before its world uses an isolated one until its registry adopts it.
         */
        fun of(
            field: ViaductSchema.ObjectField,
            queryType: ViaductSchema.Object,
            fragmentTemplates: Map<String, ResolverFragmentTemplates> = emptyMap(),
            selectionForestFactory: SelectionForestFactory = SelectionForestFactory(),
            function: FieldCheckerFunction,
        ): FieldCheckerResolver =
            FieldCheckerResolver(
                target = ResolverTarget.FieldCheckerTarget(field),
                fragmentTemplates = fragmentTemplates,
                queryType = queryType,
                selectionForestFactory = selectionForestFactory,
                function = function,
            )
    }
}
