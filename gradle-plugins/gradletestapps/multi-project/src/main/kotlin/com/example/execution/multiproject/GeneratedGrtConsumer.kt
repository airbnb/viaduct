package com.example.execution.multiproject

import viaduct.api.grts.Query
import viaduct.service.BasicViaductFactory
import viaduct.service.api.ExecutionInput

internal class GeneratedGrtConsumer {
    fun roundTrip(query: Query?): Query? = query
}

fun main() {
    val result = BasicViaductFactory.create().executeAsync(ExecutionInput.create("query { greeting author }")).join()
    check(result.errors.isEmpty()) { result.errors.toString() }
    check(result.getData() == mapOf("greeting" to "hello from multi-project alpha", "author" to "hello from multi-project beta"))
}
