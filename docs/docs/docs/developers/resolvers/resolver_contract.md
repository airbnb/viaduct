---
title: Resolver Contract
description: What Engine2 assumes about resolver results
---


**This contract is deliberately forward-looking and applies only to Engine2**, the execution engine selected by the `ENGINE2_ENABLED` flag. It states what people and coding agents working on Engine2 may assume about resolver results, including for optimizations that Engine2 does not perform yet. Engine1, the default engine, still handles some fields supplied by ancestor resolvers differently, as described under [Passively provided active fields](#passively-provided-active-fields).

The contract is that a resolver is a deterministic function of its inputs. Given the same inputs, a resolver is expected to produce the same result, so Engine2 is free to call it once and use that result for every reader, or to call it several times and combine what it gets back.

This raises the question of what those inputs are.

## Inputs

A resolver's inputs are:

- its **arguments**. For a field resolver these are the field's arguments; for a node resolver, the node's ID.
- its **object value**, the data selected by the `objectValueFragment` of its [required selection sets](field_resolvers.md).
- its **query value**, the data selected by the `queryValueFragment` of its required selection sets.

Not every resolver has all of these. A result may also depend on data that is constant for the whole operation, as described next.

## Scope: one top-level operation

The requirement applies for the lifespan of a single top-level GraphQL operation, including any [subqueries](subqueries.md) that the operation's resolvers execute. Across top-level operations there is no expectation that a resolver returns the same result.

It is therefore correct, and common, for a resolver to also rely on the request context: information such as the contents of HTTP headers, which is constant within an operation but varies from one operation to the next.

Mutations are an exception because they change data:

- Engine2 collects mutation fields by response key and runs each one once, in the order the keys first appear. Repeated selections with the same response key are combined into one call. Selections with different aliases are separate calls, even when their arguments are the same, so Engine2 must not merge them or reuse one's result for the other.
- A resolver that reads data after a write may return a different result than it did before the write, so Engine2 must not use a result read before the write to answer a read that follows it.

## When determinism cannot be guaranteed

Resolver authors cannot always guarantee deterministic results as described here. If the same `Node` is retrieved twice during an operation, and the database records behind it change in between, the two lookups return different results.

Engine2 does not check that results agree. Where deterministic behavior cannot be guaranteed, expect occasional inconsistencies across the fields of a response: one field may reflect the earlier result and another the later one. The more results Engine2 reuses, the more the pattern of these inconsistencies can change, so do not depend on which result a field reflects.

## Selections are not an input

A [selective resolver](selective_resolution.md) receives a selection set. That selection set is **not** an input in the sense of this contract.

The selection set can and should decide *which fields* a resolver includes in its result. It must **not** influence the *content* of those fields. The inputs listed above, together with data that is constant for the operation, are the only things that may determine that content.

For example, a selective `Product` node resolver may leave out `details` when `details` is not selected. It must not return one `title` when `details` is selected and a different `title` when it is not, and it must not vary a value according to whether some other selection was excluded by `@skip` or `@include`. This rule makes it safe to serve a reader from a result that was produced for a different selection set. Engine2 does not yet do that for selective resolvers. Once it does, a resolver that breaks the rule can give a reader a value that was computed for another reader's selections.

## Passively provided active fields

In Viaduct, an *active field* is a field that has a `@resolver` directive, or whose base type is a `Node` type and so has a node resolver behind it. Every other field is a *passive field*. Typically a resolver supplies the passive fields beneath it and leaves active fields to their own resolvers; this is what its [output selection set](index.md#output-selection-sets) describes.

A resolver may nevertheless return a value for an active field beneath it. We call this a *passively provided active field*. It is useful for tenant-level optimizations, where an ancestor resolver has already computed a fuller result that covers active fields.

### What the ancestor resolver must provide

The content of an active field must be the same whether its own resolver or an ancestor resolver provides it. An ancestor that supplies the field must therefore supply what the field's own resolver would have supplied for the same inputs.

The ancestor also takes over the output selection set of the resolver it replaces. A non-selective ancestor must supply all of it. A selective ancestor must supply the part that Engine2 requests through `ctx.selections()`. That part includes fields that other resolvers and access checks need, directly or through further dependencies, and not only the fields the client selected. Engine2 does not call the replaced resolver to fill in passive fields that are missing. Active fields that the supplied object leaves out still go to their own resolvers.

Engine2 does not check that the two sources agree. Where they do not, the response can contain inconsistent data.

### When Engine2 calls the field's own resolver

Whether the field's own resolver runs is a separate question from whether the supplied content is right:

- If the field takes no arguments and the ancestor supplies a value for it, Engine2 uses that value and does not call the field's own resolver. A supplied null counts as a value. Access checks on the field still apply.
- If the ancestor leaves the field out, Engine2 calls the field's own resolver.
- If the field declares arguments, Engine2 always calls the field's own resolver, even when the arguments are optional and the operation omits them. A result records a field by name only, so it cannot say which arguments a value belongs to. Supplying such a value is an error: Engine2 reports it and ignores the value.
- If the field takes no arguments and its type is a `Node` type, an ancestor may supply a [node reference](node_references.md), which replaces the field's own resolver if it has one. The node resolver still provides the node's content. Engine2 does not support supplying the node's object directly.
- If nothing in the operation needs the field, Engine2 ignores the supplied value.

Engine1 differs on the first point: it ignores the supplied value and calls the field's own resolver.
