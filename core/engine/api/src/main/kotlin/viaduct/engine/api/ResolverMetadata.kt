package viaduct.engine.api

import viaduct.apiannotations.VisibleForTest

/**
 * Classifies a resolver by its structural role in the GraphQL schema.
 *
 * - [NODE] — resolves a Relay-style node by global ID.
 * - [FIELD] — resolves a regular field on a GraphQL object type.
 * - [MOCK] — a synthetic, test-only resolver that always returns a fixed value.
 */
enum class ResolverType {
    NODE,
    FIELD,
    MOCK,
}

/**
 * Metadata for a resolver. Create it with [of], [forModern] or [forMock].
 *
 * Ordinary metadata only describes a resolver, and two instances with the same values are equal. [QUERY_NODE] and
 * [QUERY_NODES] also identify the built-in node lookups: the engine relies on their guarantee, and no other metadata equals
 * them. A wrapper that reports either one must keep that guarantee. Otherwise it must report ordinary metadata.
 */
sealed interface ResolverMetadata {
    /** The type of the resolver, e.g. "modern" for modern resolvers. */
    val flavor: String

    /** The name of the resolver. */
    val name: String

    /** The kind of resolver: NODE or FIELD. */
    val resolverType: ResolverType

    /** Metadata from the tenant module this resolver belongs to, if available. */
    val tenantMetadata: TenantModuleMetadata?

    /** Whether this resolver's execution is proxied to a remote resolver service. */
    val isRemote: Boolean

    fun toTagString(): String

    /** Returns ordinary metadata with the same values and [isRemote] set. It never identifies a built-in resolver. */
    fun withRemote(): ResolverMetadata

    /** Identifies the built-in `Query.node` resolver, which returns only an object of the type its global ID names. */
    @Suppress("ClassNaming", "ktlint:standard:class-naming")
    data object QUERY_NODE : ResolverMetadata by forModern("query-node-resolver", ResolverType.NODE)

    /** Identifies the built-in `Query.nodes` resolver, which returns only objects of the types its global IDs name. */
    @Suppress("ClassNaming", "ktlint:standard:class-naming")
    data object QUERY_NODES : ResolverMetadata by forModern("query-nodes-resolver", ResolverType.FIELD)

    companion object {
        fun of(
            flavor: String,
            name: String,
            resolverType: ResolverType,
            tenantMetadata: TenantModuleMetadata? = null,
            isRemote: Boolean = false,
        ): ResolverMetadata = OrdinaryResolverMetadata(flavor, name, resolverType, tenantMetadata, isRemote)

        fun forModern(
            name: String,
            resolverType: ResolverType = ResolverType.FIELD,
            tenantMetadata: TenantModuleMetadata? = null,
        ): ResolverMetadata = of("modern", name, resolverType, tenantMetadata)

        @VisibleForTest
        fun forMock(name: String): ResolverMetadata = of("mock", name, ResolverType.MOCK)
    }
}

private data class OrdinaryResolverMetadata(
    override val flavor: String,
    override val name: String,
    override val resolverType: ResolverType,
    override val tenantMetadata: TenantModuleMetadata?,
    override val isRemote: Boolean,
) : ResolverMetadata {
    private val tagString: String = "$flavor:$name"

    override fun toTagString(): String = tagString

    override fun withRemote(): ResolverMetadata = copy(isRemote = true)
}
