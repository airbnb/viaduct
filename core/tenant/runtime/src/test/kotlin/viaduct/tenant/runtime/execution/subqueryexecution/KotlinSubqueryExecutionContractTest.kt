@file:Suppress("unused", "ClassName")

package viaduct.tenant.runtime.execution.subqueryexecution

import org.junit.jupiter.api.BeforeEach
import viaduct.api.FieldValue
import viaduct.api.documents.GraphQLOperation
import viaduct.api.documents.MutationFromAnnotation
import viaduct.api.documents.QueryFromAnnotation
import viaduct.api.resolver.Resolver
import viaduct.api.types.GRT
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.CalculatorResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.ContainerResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.Level1Resolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.Level2Resolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.MutationResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.NodeResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.QueryResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.SubqueryItemResolvers
import viaduct.tenant.runtime.execution.subqueryexecution.resolverbases.UserResolvers

@GraphQLOperation("mutation { incrementCounter }")
object IncrementCounterMutation : MutationFromAnnotation()

@GraphQLOperation("{ firstName lastName }")
object FirstLastNameQuery : QueryFromAnnotation()

@GraphQLOperation("{ profile { firstName } }")
object ProfileQuery : QueryFromAnnotation()

@GraphQLOperation("{ rootValue }")
object RootValueQuery : QueryFromAnnotation()

@GraphQLOperation("{ baseValue }")
object BaseValueQuery : QueryFromAnnotation()

@GraphQLOperation("query(\$n: Int!) { multiply(n: \$n) }")
object MultiplyQuery : QueryFromAnnotation()

@GraphQLOperation("query(\$name: String, \$suffix: String) { greet(name: \$name, suffix: \$suffix) }")
object GreetQuery : QueryFromAnnotation()

@GraphQLOperation("mutation(\$n: Int!) { mutationWithVariables(multiplier: \$n) }")
object MutationWithMultiplier : MutationFromAnnotation()

private object UnsupportedVariable : GRT

private suspend fun subqueryValue(
    mode: String,
    query: suspend (Map<String, Any?>) -> Query,
): String {
    val result = runCatching {
        query(SubqueryExecutionFixtures.queryVariables(mode, UnsupportedVariable)).getMultiplyOrThrow()
    }
    return SubqueryExecutionFixtures.queryValue(mode, result.getOrNull(), result.exceptionOrNull())
}

private inline fun <T> subqueryItemValue(resolve: () -> T): FieldValue<T> =
    runCatching(resolve).fold(
        onSuccess = { FieldValue.ofValue(it) },
        onFailure = { FieldValue.ofError(SubqueryExecutionFixtures.batchItemFailure(it)) },
    )

class KotlinSubqueryExecutionContractTest : SubqueryExecutionContractTest() {
    companion object {
        var counter = 0
    }

    @Resolver
    class RecoverSubqueryResolver : QueryResolvers.RecoverSubquery() {
        override suspend fun resolve(ctx: Context): String = subqueryValue(SubqueryExecutionFixtures.RECOVER) { ctx.query(MultiplyQuery, it) }
    }

    @Resolver
    class RecoverUnboundSubqueryResolver : QueryResolvers.RecoverUnboundSubquery() {
        override suspend fun resolve(ctx: Context): String {
            val result = runCatching { ctx.query(MultiplyQuery, emptyMap()) }
            return SubqueryExecutionFixtures.recoverUnboundVariable(result.exceptionOrNull())
        }
    }

    @Resolver
    class RecoverSubmutationResolver : MutationResolvers.RecoverSubmutation() {
        override suspend fun resolve(ctx: Context): String {
            val result = runCatching {
                ctx.mutation(MutationWithMultiplier, SubqueryExecutionFixtures.failingMutationVariables).getMutationWithVariablesOrThrow()
            }
            return SubqueryExecutionFixtures.recoverMutationFailure(result.exceptionOrNull())
        }
    }

    @Resolver
    class SubqueryItemsResolver : QueryResolvers.SubqueryItems() {
        override suspend fun resolve(ctx: Context): List<SubqueryItem> = SubqueryExecutionFixtures.batchModes.map { SubqueryItem.Builder(ctx).mode(it).build() }
    }

    @Resolver(objectValueFragment = "fragment _ on SubqueryItem { mode }")
    class BatchSubqueryResolver : SubqueryItemResolvers.Value() {
        override suspend fun batchResolve(contexts: List<Context>): List<FieldValue<String>> =
            contexts.map { ctx ->
                subqueryItemValue {
                    val mode = checkNotNull(ctx.getObjectValue().getModeOrThrow())
                    val value = subqueryValue(mode) { ctx.query(MultiplyQuery, it) }
                    SubqueryExecutionFixtures.fieldBatchValue(value, contexts.size)
                }
            }
    }

    @Resolver
    class SubqueryNodeResolver : NodeResolvers.SubqueryNode() {
        override suspend fun resolve(ctx: Context): SubqueryNode = SubqueryNode.Builder(ctx).id(ctx.id).value(subqueryValue(ctx.id.internalID) { ctx.query(MultiplyQuery, it) as Query }).build()
    }

    @Resolver
    class BatchedSubqueryNodeResolver : NodeResolvers.BatchedSubqueryNode() {
        override suspend fun batchResolve(contexts: List<Context>): Map<Context, FieldValue<BatchedSubqueryNode>> =
            contexts.associateWith { ctx ->
                subqueryItemValue {
                    val value = subqueryValue(ctx.id.internalID) { ctx.query(MultiplyQuery, it) as Query }
                    BatchedSubqueryNode.Builder(ctx)
                        .id(ctx.id)
                        .value(SubqueryExecutionFixtures.nodeBatchValue(value, contexts.size))
                        .build()
                }
            }
    }

    @BeforeEach
    fun resetCounterBeforeTest() {
        counter = 0
    }

    override fun resetCounter() {
        counter = 0
    }

    @Resolver
    class Query_RootValueResolver : QueryResolvers.RootValue() {
        override suspend fun resolve(ctx: Context): Int = 42
    }

    @Resolver
    class Query_FirstNameResolver : QueryResolvers.FirstName() {
        override suspend fun resolve(ctx: Context): String = "Alice"
    }

    @Resolver
    class Query_LastNameResolver : QueryResolvers.LastName() {
        override suspend fun resolve(ctx: Context): String = "Smith"
    }

    @Resolver
    class Query_MultiplyResolver : QueryResolvers.Multiply() {
        override suspend fun resolve(ctx: Context): Int = ctx.arguments.n * 2
    }

    @Resolver
    class Query_GreetResolver : QueryResolvers.Greet() {
        override suspend fun resolve(ctx: Context): String = "hello ${ctx.arguments.name}${ctx.arguments.suffix}"
    }

    @Resolver
    class Query_GreetWithoutNameResolver : QueryResolvers.GreetWithoutName() {
        override suspend fun resolve(ctx: Context): String? = ctx.query(GreetQuery, mapOf("suffix" to "!")).getGreetOrThrow()
    }

    @Resolver
    class Query_ContainerResolver : QueryResolvers.Container() {
        override suspend fun resolve(ctx: Context): Container = Container.Builder(ctx).build()
    }

    @Resolver
    class Query_UserResolver : QueryResolvers.User() {
        override suspend fun resolve(ctx: Context): User = User.Builder(ctx).build()
    }

    @Resolver
    class Query_CalculatorResolver : QueryResolvers.Calculator() {
        override suspend fun resolve(ctx: Context): Calculator = Calculator.Builder(ctx).build()
    }

    @Resolver
    class Query_Level1Resolver : QueryResolvers.Level1() {
        override suspend fun resolve(ctx: Context): Level1 = Level1.Builder(ctx).build()
    }

    @Resolver
    class Query_BaseValueResolver : QueryResolvers.BaseValue() {
        override suspend fun resolve(ctx: Context): Int = 10
    }

    @Resolver
    class Query_CounterValueResolver : QueryResolvers.CounterValue() {
        override suspend fun resolve(ctx: Context): Int = counter
    }

    @Resolver
    class Mutation_IncrementCounterResolver : MutationResolvers.IncrementCounter() {
        override suspend fun resolve(ctx: Context): Int = ++counter
    }

    @Resolver
    class Mutation_TriggerNestedMutationResolver : MutationResolvers.TriggerNestedMutation() {
        override suspend fun resolve(ctx: Context): Int {
            val mutationResult = ctx.mutation(IncrementCounterMutation)
            return mutationResult.getIncrementCounterOrThrow() ?: 0
        }
    }

    @Resolver
    class Mutation_FetchFromQueryDuringMutationResolver : MutationResolvers.FetchFromQueryDuringMutation() {
        override suspend fun resolve(ctx: Context): String {
            val queryResult = ctx.query(FirstLastNameQuery)
            val first = queryResult.getFirstNameOrThrow() ?: ""
            val last = queryResult.getLastNameOrThrow() ?: ""
            return "Mutation processed for: $first $last"
        }
    }

    @Resolver
    class Query_ProfileResolver : QueryResolvers.Profile() {
        override suspend fun resolve(ctx: Context): Profile = Profile.Builder(ctx).firstName("Jane").lastName("Doe").build()
    }

    @Resolver
    class Container_DerivedFromNestedQueryResolver : ContainerResolvers.DerivedFromNestedQuery() {
        override suspend fun resolve(ctx: Context): String {
            val queryResult = ctx.query(ProfileQuery)
            return queryResult.getProfileOrThrow()?.getFirstNameOrThrow() ?: ""
        }
    }

    @Resolver
    class Container_DerivedFromQueryResolver : ContainerResolvers.DerivedFromQuery() {
        override suspend fun resolve(ctx: Context): Int {
            val queryResult = ctx.query(RootValueQuery)
            val rootValue = queryResult.getRootValueOrThrow() ?: 0
            return rootValue * 2
        }
    }

    @Resolver(queryValueFragment = "fragment _ on Query { rootValue }")
    class Container_ViaQuerySelectionsResolver : ContainerResolvers.ViaQuerySelections() {
        override suspend fun resolve(ctx: Context): Int = ctx.getQueryValue().getRootValueOrThrow() ?: 0
    }

    @Resolver
    class Container_ViaCtxQueryResolver : ContainerResolvers.ViaCtxQuery() {
        override suspend fun resolve(ctx: Context): Int {
            val result = ctx.query(RootValueQuery)
            return result.getRootValueOrThrow() ?: 0
        }
    }

    @Resolver
    class User_FullNameResolver : UserResolvers.FullName() {
        override suspend fun resolve(ctx: Context): String {
            val queryResult = ctx.query(FirstLastNameQuery)
            val first = queryResult.getFirstNameOrThrow() ?: ""
            val last = queryResult.getLastNameOrThrow() ?: ""
            return "$first $last"
        }
    }

    @Resolver
    class Calculator_DoubleResolver : CalculatorResolvers.Double() {
        override suspend fun resolve(ctx: Context): Int {
            val input = ctx.arguments.input
            val queryResult = ctx.query(MultiplyQuery, mapOf("n" to input))
            return queryResult.getMultiplyOrThrow() ?: 0
        }
    }

    @Resolver
    class Level1_Level2Resolver : Level1Resolvers.Level2() {
        override suspend fun resolve(ctx: Context): Level2 = Level2.Builder(ctx).build()
    }

    @Resolver
    class Level2_DerivedValueResolver : Level2Resolvers.DerivedValue() {
        override suspend fun resolve(ctx: Context): Int {
            val result = ctx.query(BaseValueQuery)
            return (result.getBaseValueOrThrow() ?: 0) * 3
        }
    }

    @Resolver
    class Container_QueryWithVariablesResolver : ContainerResolvers.QueryWithVariables() {
        override suspend fun resolve(ctx: Context): Int {
            val multiplier = ctx.arguments.multiplier
            val result = ctx.query(MultiplyQuery, mapOf("n" to multiplier))
            return result.getMultiplyOrThrow() ?: 0
        }
    }

    @Resolver
    class Mutation_MutationWithVariablesResolver : MutationResolvers.MutationWithVariables() {
        override suspend fun resolve(ctx: Context): Int {
            val multiplier = ctx.arguments.multiplier
            SubqueryExecutionFixtures.validateMutationMultiplier(multiplier)
            val mutationResult = ctx.mutation(IncrementCounterMutation)
            val counterValue = mutationResult.getIncrementCounterOrThrow() ?: 0
            return counterValue * multiplier
        }
    }

    @Resolver
    class Mutation_QueryWithVariablesFromMutationResolver : MutationResolvers.QueryWithVariablesFromMutation() {
        override suspend fun resolve(ctx: Context): Int {
            val n = ctx.arguments.n
            val queryResult = ctx.query(MultiplyQuery, mapOf("n" to n))
            return queryResult.getMultiplyOrThrow() ?: 0
        }
    }
}
