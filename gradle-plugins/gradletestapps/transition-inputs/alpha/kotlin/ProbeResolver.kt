package com.example.execution.multiproject.alpha

import com.example.execution.multiproject.alpha.resolverbases.QueryResolvers
import viaduct.api.resolver.Resolver

@Resolver
class ProbeResolver : QueryResolvers.ProbeKotlin() {
    override suspend fun resolve(ctx: Context) = "probe"
}
