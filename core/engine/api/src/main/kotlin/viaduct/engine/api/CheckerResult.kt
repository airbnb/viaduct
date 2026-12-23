package viaduct.engine.api

/**
 * Represents the result of CheckerExecutor.execute, which will be stored into the checker slot
 * of the OER. This is an SPI to be implemented by implementors of Viaduct Tenant APIs.
 *
 * There are two flavors of results: successes, and errors. Successes are simple to understand, but
 * there's a subtlety to errors. In particular, we check errors in two different contexts: when
 * we're populating the output of an operation, and when we read a value from a resolver.
 * By default, [CheckerResult.Error] results cause an error when populating the result of an operation.
 * The engine allows policies that bypass checks in some circumstances, with a separate decision
 * for each context: [Error.isErrorForCompletion] and [Error.isErrorForResolver].
 *
 * The Viaduct engine allows access checks to be placed on types _and_ fields.  Where checks are
 * placed on both, and they both fail, then the engine needs to understand how to combine those
 * two failures into a final [CheckerResult] for the field. The [combine] function is used for
 * that purpose.
 */
sealed interface CheckerResult {
    /**
     * Returns [this] if [this] is an error, null otherwise.
     * Convience function, e.g., `result.asError?.let { throw it.error }`.
     */
    val asError: CheckerResult.Error?

    /**
     * The interface that needs to be implemented by Viaduct API implementations.
     */
    interface Error : CheckerResult {
        /** Error associated with this result. */
        val error: Exception

        /**
         * Returns a boolean indicating whether this error should be treated as an error
         * given [CheckerResultContext].
         *
         * @param ctx Contextual information about the field this checker is applied to.
         */
        fun isErrorForResolver(ctx: CheckerResultContext): Boolean

        /**
         * Returns a boolean indicating whether this error should be treated as an error when
         * populating the result of an operation. The default enforces the error.
         *
         * Only `runtime2` consults this function. When field and type checkers both fail, it is
         * called on their [combine]d error.
         *
         * @param ctx Contextual information about the field this checker is applied to. When the
         * operation selects the field more than once under one response key, a directive is
         * present only if every occurrence has it.
         */
        fun isErrorForCompletion(ctx: CheckerResultContext): Boolean = true

        /**
         * When both the field and type checkers return errors, the engine calls this function on
         * the type checker's error, passing the field checker's error as [fieldResult]. The
         * returned error alone decides whether access is denied. The default returns the type
         * checker's error.
         *
         * The engine calls this function only when neither checker throws. If a checker throws, the
         * engine denies access itself, no matter what the other checker does. If both throw,
         * `runtime2` reports the type checker's exception and `runtime` reports the field checker's.
         *
         * If this function throws, the engine must fail closed and withhold the value.
         */
        fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this

        override val asError: CheckerResult.Error get() = this
    }

    /**
     * Represents a successful check result that grants access.
     */
    object Success : CheckerResult {
        override val asError: Nothing? get() = null
    }
}

/**
 * Used inside the engine to combine results - only call [CheckerResult.Error]'s API impl
 * if needed, where the error impl is only responsible for combining errors.
 */
fun CheckerResult.combine(fieldResult: CheckerResult) =
    when {
        this is CheckerResult.Success -> fieldResult
        fieldResult is CheckerResult.Success -> this
        else -> this.asError!!.combine(fieldResult.asError!!)
    }
