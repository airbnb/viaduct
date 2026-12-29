package viaduct.engine.runtime2.model

/**
 * Construction demand at the root of one operation: an ordinary [SelectionForest] for a query or
 * subscription, or an ordered [MutationSelectionForest] for a mutation.
 *
 * This tag declares no members because the two representations share no operations. Code that knows
 * its domain uses the narrower type; only operation boundaries accept either and dispatch on it.
 */
sealed interface OperationSelections
