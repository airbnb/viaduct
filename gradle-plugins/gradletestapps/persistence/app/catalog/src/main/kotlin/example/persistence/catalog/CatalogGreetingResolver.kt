package example.persistence.catalog

import example.persistence.catalog.resolverbases.QueryResolvers
import viaduct.api.resolver.Resolver

@Resolver
class CatalogGreetingResolver : QueryResolvers.CatalogGreeting() {
    override suspend fun resolve(ctx: Context) = "catalog tenant"
}
