package viaduct.engine.runtime2.contract

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/** Passes for [expected] itself or for the same-class copy, with [expected] as its cause, that coroutine stack-trace recovery substitutes. */
fun assertPreserved(
    expected: Throwable,
    actual: Throwable?,
) {
    if (actual === expected) return
    assertNotNull(actual, "Expected $expected but there was no failure")
    assertEquals(expected::class, actual::class)
    assertSame(expected, actual.cause)
}
