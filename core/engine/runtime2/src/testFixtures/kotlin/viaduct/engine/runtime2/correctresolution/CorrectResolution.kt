package viaduct.engine.runtime2.correctresolution

import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.resolution.framework.RootFieldReferenceInvocationObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext

/**
 * Whether this primary Query-rooted result is a correct field-resolution result for [selections].
 *
 * The judgment is plan-independent. Checked client and resolver-input selections must contain the
 * result of every registered field checker and each reached OER's registered type checker.
 * Applicable checker object fragments participate in
 * value-demand closure; checker relations are replayed from raw object and Query inputs; and recorded resolver
 * invocations must receive a valid checked projection reconstructed from the OERs, including the
 * exact applicable field-denial alternative when it precedes object readiness. Checker application
 * counts and read timing remain separate judgments.
 *
 * This judgment is purposefully permissive: as long as the [ObjectEngineResult] conforms
 * to our world assumptions (e.g., regarding schema conformance and resolver conformance),
 * this predicate allows the [ObjectEngineResult] to contain more values than the input
 * [selections] and implicated [viaduct.engine.runtime2.model.registry.FieldResolverDependencies.objectFragment]s require. Other
 * predicates define various degrees of minimality.
 * Agreement with a canonical oracle on the client-selected projection remains a separate proof
 * obligation; whole-result equality would additionally constrain the permitted extra fields.
 *
 * [selections] must be rooted at the reasoning world's canonical Query type. Reapplying a resolver
 * with a nonempty Query fragment also requires its containing orchestration's associated Query OER
 * to be a correct resolution and its owner-local projection to conform to that fragment.
 * A reference target's independent Query execution additionally requires its own root type check.
 * Checker provider variable bindings must agree with the independently reapplied provider relation.
 * Each judged result gets one replay cache shared by demand and conformance checks. Nested Query
 * results get their own caches but retain the same reference witness across the whole judgment.
 * Neither the cache nor the witness is retained by [operation] across separate judgments.
 *
 * This is math, not programming: the Kotlin application syntax here expresses the
 * modeled function relation, not programming-language procedure executions.  These should
 * be reasoned about as inductively-defined relations, not recursive routines.
 */
fun ObjectEngineResult.correctResolution(
    operation: SharedOperationContext<*>,
    selections: ObjectSelectionForest,
): Boolean = ValidatedResolution.create(this, operation, selections) != null

class ValidatedResolution private constructor(
    private val result: ObjectEngineResult,
    private val operation: SharedOperationContext<*>,
    private val references: List<RootFieldReferenceInvocationObservation>,
) {
    fun referenceInvocationsFor(
        result: ObjectEngineResult?,
        operation: SharedOperationContext<*>,
    ): List<RootFieldReferenceInvocationObservation> {
        require(this.result === result && this.operation === operation) {
            "Resolution validation belongs to a different result or operation"
        }
        return references
    }

    companion object {
        fun create(
            result: ObjectEngineResult,
            operation: SharedOperationContext<*>,
            selections: ObjectSelectionForest,
        ): ValidatedResolution? {
            val witness = operation.rootFieldReferenceWitness(result)
            if (!result.correctResolution(operation, selections, witness) || !witness.isComplete()) return null
            return ValidatedResolution(result, operation, witness.validatedObservations())
        }
    }
}

fun ObjectEngineResult.correctResolution(
    operation: SharedOperationContext<*>,
    selections: ObjectSelectionForest,
    rootFieldReferenceWitness: RootFieldReferenceWitness,
    queryOERValidation: QueryOERValidationState = QueryOERValidationState(),
    selectionsAreChecked: Boolean = true,
): Boolean {
    require(selections.type == operation.world.schema.requireQueryTypeDef()) {
        "Correct-resolution selections must be rooted at Query"
    }
    val resolverApplicationCache =
        resolverApplicationCache(this, rootFieldReferenceWitness, queryOERValidation)
    val structurallyValid =
        rootedAndWellTyped(operation.world) &&
            conformsToSelections(operation, selections) &&
            (
                !selectionsAreChecked ||
                    conformsToCheckedSelectionsAt(
                        operation = operation,
                        selections = selections,
                        path = emptyList(),
                        resolverApplicationCache = resolverApplicationCache,
                        typeCheckDemanded = true,
                    )
            )
    return structurallyValid && conformsToResolversAndDemand(operation, resolverApplicationCache)
}
