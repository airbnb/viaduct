package viaduct.engine.runtime2.execution

import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.ResolverType
import viaduct.engine.api.mocks.MockNodeBatchResolverExecutor
import viaduct.engine.api.mocks.MockNodeUnbatchedResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime2.model.registry.ExecutionScope
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext

class Runtime2NodeLoadersTest {
    private val loaders = Runtime2NodeLoaders()
    private val user = MockNodeBatchResolverExecutor("User")

    @Test
    fun `invocations in one execution scope share one loader per resolver`() {
        val scope = scope()
        val product = MockNodeBatchResolverExecutor("Product")

        val loader = loaders.loaderFor(user, invocationIn(scope))

        assertNotNull(loader)
        assertSame(loader, loaders.loaderFor(user, invocationIn(scope)))
        assertNotSame(loader, loaders.loaderFor(product, invocationIn(scope)))
    }

    @Test
    fun `each execution scope has its own loader`() {
        val loader = loaders.loaderFor(user, invocationIn(scope()))

        assertNotNull(loader)
        assertNotSame(loader, loaders.loaderFor(user, invocationIn(scope())))
    }

    @Test
    fun `completing a child scope evicts only its loaders`() {
        val primary = invocationIn(scope())
        val childJob = Job()
        val child = invocationIn(scope(job = childJob))
        val primaryLoader = loaders.loaderFor(user, primary)
        assertNotNull(primaryLoader)
        assertNotNull(loaders.loaderFor(user, child))
        assertEquals(2, loaders.retainedScopeCount)

        childJob.complete()

        assertEquals(1, loaders.retainedScopeCount)
        assertSame(primaryLoader, loaders.loaderFor(user, primary))
    }

    @Test
    fun `discarding replaces the loader of a scope that was already loading`() {
        val scope = scope()
        val loader = loaders.loaderFor(user, invocationIn(scope))

        loaders.discard()

        val replacement = loaders.loaderFor(user, invocationIn(scope))
        assertNotNull(replacement)
        assertNotSame(loader, replacement)
    }

    @Test
    fun `invocations in one ordered mutation scope share one loader per resolver`() {
        val scope = scope(inOrderedMutation = true)

        val loader = loaders.loaderFor(user, invocationIn(scope))

        assertNotNull(loader)
        assertSame(loader, loaders.loaderFor(user, invocationIn(scope)))
    }

    @Test
    fun `lookups outside an execution scope are not shared`() {
        assertNull(loaders.loaderFor(user, invocationIn(null)))
    }

    @Test
    fun `non-batching and remote resolvers are not shared`() {
        val remote = object : NodeResolverExecutor by user {
            override val metadata = ResolverMetadata.forModern("User", ResolverType.NODE).copy(isRemote = true)
        }

        assertNull(loaders.loaderFor(MockNodeUnbatchedResolverExecutor("User"), invocationIn(scope())))
        assertNull(loaders.loaderFor(remote, invocationIn(scope())))
    }

    @Test
    fun `a scope shares lookups exactly when it would be given a shared loader`() {
        assertTrue(loaders.shares(true, user.metadata, invocationIn(scope())))
        assertTrue(loaders.shares(true, user.metadata, invocationIn(scope(inOrderedMutation = true))))
        assertFalse(loaders.shares(true, user.metadata, invocationIn(null)))
    }

    private fun scope(
        inOrderedMutation: Boolean = false,
        job: Job = Job()
    ): ExecutionScope =
        object : ExecutionScope {
            override val inOrderedMutation = inOrderedMutation

            override fun invokeOnCompletion(action: () -> Unit) {
                job.invokeOnCompletion { action() }
            }
        }

    private fun invocationIn(scope: ExecutionScope?): ResolutionExecutionContext =
        object : ResolutionExecutionContext by ResolutionExecutionContext.Unsupported {
            override val executionScope = scope
        }
}
