package viaduct.engine.api

/**
 * Context for evaluating a [CheckerResult].
 */
data class CheckerResultContext(
    /**
     * Directives applied to the field being read by resolver code or completed for the response, if available.
     */
    val fieldDirectives: FieldDirectives? = null,
    /**
     * The local context of the operation being completed, or null for resolver reads and operations
     * without one. The engine does not interpret it. The code that starts an operation can use it to
     * mark, for example, an internal operation, and check for that mark here.
     */
    val operationLocalContext: Any? = null,
)
