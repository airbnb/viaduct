package viaduct.engine.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class ResolverMetadataTest {
    @Test
    fun `toTagString returns flavor colon name`() {
        val metadata = ResolverMetadata.forModern("User.name")

        assertEquals("modern:User.name", metadata.toTagString())
    }

    @Test
    fun `toTagString for mock resolver includes mock as flavor`() {
        val metadata = ResolverMetadata.forMock("mock-field-unbatched-resolver")

        assertEquals("mock:mock-field-unbatched-resolver", metadata.toTagString())
    }

    @Test
    fun `isRemote defaults to false`() {
        val metadata = ResolverMetadata.forModern("User.name")

        assertEquals(false, metadata.isRemote)
    }

    @Test
    fun `toTagString returns the same instance on every call`() {
        val metadata = ResolverMetadata.forModern("User.name")

        assertSame(metadata.toTagString(), metadata.toTagString())
    }

    @Test
    fun `of keeps every value and ordinary metadata compares by value`() {
        val tenant = TenantModuleMetadata(name = "tenant")
        val metadata = ResolverMetadata.of("flavor", "User.name", ResolverType.NODE, tenant, isRemote = true)

        assertEquals("flavor", metadata.flavor)
        assertEquals("User.name", metadata.name)
        assertEquals(ResolverType.NODE, metadata.resolverType)
        assertSame(tenant, metadata.tenantMetadata)
        assertEquals(true, metadata.isRemote)
        assertEquals(ResolverMetadata.of("flavor", "User.name", ResolverType.NODE, tenant, isRemote = true), metadata)
        assertEquals(ResolverMetadata.of("modern", "User.name", ResolverType.FIELD), ResolverMetadata.forModern("User.name"))
    }

    @Test
    fun `withRemote changes only isRemote`() {
        val metadata = ResolverMetadata.forModern("User.name")

        assertEquals(ResolverMetadata.of("modern", "User.name", ResolverType.FIELD, isRemote = true), metadata.withRemote())
        assertEquals(false, metadata.isRemote)
    }

    @Test
    fun `built-in node lookups differ from ordinary metadata with the same values`() {
        val ordinary = mapOf(
            ResolverMetadata.QUERY_NODE to ResolverMetadata.of("modern", "query-node-resolver", ResolverType.NODE),
            ResolverMetadata.QUERY_NODES to ResolverMetadata.of("modern", "query-nodes-resolver", ResolverType.FIELD),
        )

        ordinary.forEach { (builtIn, sameValues) ->
            assertNotEquals(builtIn, sameValues)
            assertNotEquals(sameValues, builtIn)
            assertEquals(sameValues.toTagString(), builtIn.toTagString())
            assertEquals(sameValues.withRemote(), builtIn.withRemote())
        }
        assertNotEquals(ResolverMetadata.QUERY_NODE, ResolverMetadata.QUERY_NODES)
    }
}
