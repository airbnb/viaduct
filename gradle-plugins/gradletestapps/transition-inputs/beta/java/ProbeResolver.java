package com.example.execution.multiproject.beta;

import com.example.execution.multiproject.beta.resolverbases.QueryResolvers;
import java.util.concurrent.CompletableFuture;
import viaduct.java.api.annotations.Resolver;

@Resolver
public class ProbeResolver extends QueryResolvers.ProbeJava {
  @Override
  public CompletableFuture<String> resolve(Context ctx) {
    return CompletableFuture.completedFuture("probe");
  }
}
