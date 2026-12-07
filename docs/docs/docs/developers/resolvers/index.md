---
title: Resolvers
description: Understanding resolvers in Viaduct
---


In Viaduct, all module code is provided in the form of either a *node resolver* or a *field resolver*. Node and field resolvers are implemented similarly:

* **Schema**: The schema is the source of truth for what resolvers should exist. Define node types and add the `@resolver` directive to fields you want to provide resolvers for.
* **Generated base classes**: Viaduct generates abstract classes for all node and field resolvers based on the schema. Each generated class contains either a `resolve` method or a `batchResolve` method, depending on the `@resolver` directive's `isBatching` argument.
* **Implementation**: Implement a resolver by providing a subclass of the generated base class and overriding the generated method.

Kotlin resolver methods are suspending functions. Java resolver methods return `CompletableFuture<R>` (or a future containing a context-to-result map for batching). Java uses `viaduct.java.api.annotations.Resolver` and `viaduct.java.grts` generated types. See the following pages for matching Kotlin and Java examples.

## Output selection sets

Output selection sets are an important concept in the Viaduct API. Every node and field resolver is responsible for resolving the fields in its output selection set. This includes direct and nested fields that themselves do not have a resolver. The node and field resolver pages provide more details with examples.

Field resolvers declare the data they depend on as *required selection sets* in the `@Resolver` annotation. When several resolvers in a module need the same selections, you can factor them into a reusable [named fragment](named_fragments.md) and spread it (`...FragmentName`) instead of repeating them.

## Injection

Viaduct is designed to create instances of resolver classes using a dependency injection framework, allowing your resolver classes to obtain their dependencies using injection. This framework is [configured into a Viaduct application at startup](../../service_engineers/dependency_injection/index.md).

## Cancellation

The code that started an operation can cancel it, for example when a request deadline passes or a client disconnects. Viaduct then stops all work it scheduled for that operation, including your resolvers. See [Cancelling An Operation](../viaduct_api/index.md#cancelling-an-operation) for the full contract. For resolver authors it means:

* **Cancellation is cooperative.** A suspended Kotlin resolver is resumed with a `CancellationException` at its suspension point. A resolver that is blocking a thread or computing without suspending is not interrupted. Prefer suspending calls over blocking ones so that a cancelled operation stops promptly.
* **Let `CancellationException` propagate.** Do not catch it and continue, and do not convert it into another exception or a field value. Release resources in `finally` blocks; they run when the resolver is cancelled.
* **Do not assume a resolver runs to completion.** A mutation resolver can be cancelled between two writes. Viaduct does not roll back effects that already happened, so design multi-step writes to tolerate being stopped partway, as you would for a failure.
* **Work you launch yourself is yours to stop.** Coroutines launched into a scope your code owns, or tasks submitted to your own executor, are not part of the operation and keep running after it is cancelled.
* **Do not try to cancel an operation from a resolver.** Throwing `CancellationException` from tenant code does not cancel the operation; Viaduct reports it as an ordinary error on that field and the rest of the operation continues. Cancelling the coroutine your resolver runs on has the same effect: the field fails and the operation continues. Only the code that started the operation can cancel it. If a resolver needs to request cancellation, your service engineers must provide a channel for that, typically an object on the request context that signals the request handler.
* **Java resolvers** return a `CompletableFuture`. When the operation is cancelled while Viaduct is waiting on that future, Viaduct stops waiting and cancels the future it was given. Cancelling a `CompletableFuture` does not interrupt the thread doing the work and does not cancel the futures it was derived from, so the underlying work continues unless your code stops it, for example with a `whenComplete` callback on the returned future that checks `isCancelled()`.

