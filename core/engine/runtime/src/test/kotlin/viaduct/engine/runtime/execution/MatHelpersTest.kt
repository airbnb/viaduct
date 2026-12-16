package viaduct.engine.runtime.execution

import graphql.execution.CoercedVariables
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.ParentManagedValue
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.StandardResolutionValue
import viaduct.engine.api.VariablesResolver
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.runFeatureTest
import viaduct.engine.runtime.EngineExecutionContextExtensions.materializedFieldValueReader
import viaduct.engine.runtime.FieldResolutionResult
import viaduct.engine.runtime.MatSource
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.ObjectEngineResultImpl.Companion.RAW_VALUE_SLOT
import viaduct.engine.runtime.exceptions.FieldFetchingException
import viaduct.engine.runtime.mat.KeyTree
import viaduct.engine.runtime.mat.KeyTreeFilter
import viaduct.engine.runtime.mat.KeyTreeFilter.Result.DROP
import viaduct.engine.runtime.mat.KeyTreeFilter.Result.KEEP_AND_RECURSE
import viaduct.engine.runtime.mat.Mat
import viaduct.engine.runtime.mat.MatResult
import viaduct.engine.runtime.mat.build
import viaduct.engine.runtime.result.ObjectEngineResult
import viaduct.errors.TenantResolverException
import viaduct.errors.TenantUsageException

class MatHelpersTest {
    @Test
    fun `materialization unwraps nested list members`() {
        val parameters = mkExecutionParameters(
            "extend type Query { foos: [[Foo]] } type Foo { value: String }",
            "Query" to "foos",
            "{ foos { value } }",
        )
        val expected = ResolvedEngineObjectData(
            parameters.engineExecutionContext.activeSchema.schema.getObjectType("Foo"),
            mapOf("value" to "selected"),
        )
        val result = ParentManagedValue(
            listOf(null, StandardResolutionValue(listOf(null, ParentManagedValue(expected))))
        )

        assertSame(
            expected,
            FieldExecutionHelpers.toMaterializedObjectData(parameters, result, listOf(1, 1)),
        )
    }

    @Nested
    inner class QueryPlan_KeyTree {
        @Test
        fun `empty selection set projects an empty tree`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
            val emptyParameters = parameters.copy(
                selectionSet = QueryPlan.SelectionSet.empty(queryType)
            )

            assertEquals(KeyTree.empty, emptyParameters.queryPlan.keyTree(emptyParameters))
        }

        @Test
        fun `projects scalar field`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val shape = KeyTree.build(parameters) {
                field("Query", key("x"))
            }

            assertEquals(shape, parameters.queryPlan.keyTree(parameters))
        }

        @Test
        fun `objects in one execution share the tree built for their selections`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )

            assertSame(parameters.queryPlan.keyTree(parameters), parameters.queryPlan.keyTree(parameters))
        }

        @Test
        fun `concrete projections reuse the tree built without narrowing`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val first = parameters.queryPlan.keyTree(parameters, selectionSet = parameters.selectionSet)
            val second = parameters.queryPlan.keyTree(
                parameters,
                selectionSet = parameters.selectionSet,
                projectionType = parameters.currentObjectEngineResult.type,
            )

            assertSame(first, second)
        }

        @Test
        fun `trees are not shared across variable bindings`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x(a:Int):Int }",
                "Query" to "x",
                "query(\$a:Int = 1) { x(a:\$a) }",
            )
            val rebound = parameters.copy(coercedVariables = CoercedVariables.of(mapOf("a" to 2)))

            assertEquals(
                KeyTree.build(parameters) {
                    field("Query", key("x", arguments = mapOf("a" to 2)))
                },
                rebound.queryPlan.keyTree(rebound),
            )
            assertEquals(
                KeyTree.build(parameters) {
                    field("Query", key("x", arguments = mapOf("a" to 1)))
                },
                parameters.queryPlan.keyTree(parameters),
            )
        }

        @Test
        fun `projects aliases and arguments`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x(n:Int!):Int }",
                "Query" to "x",
                "{ alias: x(n: 1) }",
            )
            val shape = KeyTree.build(parameters) {
                field("Query", key("x", alias = "alias", arguments = mapOf("n" to 1)))
            }

            assertEquals(shape, parameters.queryPlan.keyTree(parameters))
        }

        @Test
        fun `projects fields for every possible concrete type`() {
            val parameters = mkExecutionParameters(
                """
                    extend type Query { item:Item }
                    interface Item { x:Int }
                    type Foo implements Item { x:Int }
                    type Bar implements Item { x:Int }
                """.trimIndent(),
                "Query" to "item",
                "{ item { x } }",
            )

            assertEquals(
                KeyTree.build(parameters) {
                    field("Foo", key("x"))
                    field("Bar", key("x"))
                },
                parameters.queryPlan.keyTree(
                    parameters,
                    checkNotNull(parameters.field),
                ),
            )
        }

        @Test
        fun `projection type constrains an abstract selection set`() {
            val parameters = mkExecutionParameters(
                """
                    extend type Query { item:Item }
                    interface Item { common:Int }
                    type Foo implements Item { common:Int foo:Int }
                    type Bar implements Item { common:Int bar:Int }
                """.trimIndent(),
                "Query" to "item",
                "{ item { common ... on Foo { foo } ... on Bar { bar } } }",
            )
            val selectionSet = checkNotNull(parameters.field?.selectionSet)
            val schema = parameters.engineExecutionContext.activeSchema.schema

            assertEquals(
                KeyTree.build(parameters) {
                    field("Foo", key("common"))
                    field("Foo", key("foo"))
                },
                parameters.queryPlan.keyTree(parameters, selectionSet, schema.getObjectType("Foo")),
            )
            assertEquals(
                KeyTree.build(parameters) {
                    field("Bar", key("common"))
                    field("Bar", key("bar"))
                },
                parameters.queryPlan.keyTree(parameters, selectionSet, schema.getObjectType("Bar")),
            )
        }

        @Test
        fun `current selection set does not project required selections`() {
            val parameters = mkExecutionParameters(
                "extend type Query { foo:Foo } type Foo { x:Int y:Int }",
                "Query" to "foo",
                "{ foo { y } }",
            ) {
                field("Foo" to "y") {
                    resolver {
                        objectSelections("x")
                        fn { _, _, _, _, _ -> null }
                    }
                }
            }

            assertEquals(
                KeyTree.build(parameters) {
                    field("Query", key("foo")) {
                        field("Foo", key("y"))
                    }
                },
                parameters.queryPlan.keyTree(parameters),
            )
        }

        @Test
        fun `field without a selection set projects an empty tree`() {
            val parameters = mkExecutionParameters(
                "extend type Query { scalar:Int }",
                "Query" to "scalar",
                "{ scalar }",
            )

            assertEquals(
                KeyTree.empty,
                parameters.queryPlan.keyTree(
                    parameters,
                    checkNotNull(parameters.field),
                ),
            )
        }

        @Test
        fun `projects scalar child field`() {
            val parameters = mkExecutionParameters(
                "extend type Query { foo:Foo } type Foo { x:Int }",
                "Query" to "foo",
                "{ foo { x } }",
            )
            val shape = KeyTree.build(parameters) {
                field("Foo", key("x"))
            }

            assertEquals(
                shape,
                parameters.queryPlan.keyTree(
                    parameters,
                    checkNotNull(parameters.field),
                ),
            )
        }

        @Test
        fun `collected field does not project required selections`() {
            val parameters = mkExecutionParameters(
                "extend type Query { foo:Foo } type Foo { x:Int y:Int }",
                "Query" to "foo",
                "{ foo { y } }",
            ) {
                field("Foo" to "y") {
                    resolver {
                        objectSelections("x")
                        fn { _, _, _, _, _ -> null }
                    }
                }
            }

            assertEquals(
                KeyTree.build(parameters) {
                    field("Foo", key("y"))
                },
                parameters.queryPlan.keyTree(
                    parameters,
                    checkNotNull(parameters.field),
                ),
            )
        }

        @Test
        fun `output selection set projection does not include required selections`() {
            val parameters = mkExecutionParameters(
                """
                    extend type Query { foo:Foo }
                    type Foo { x:Int, y:Int, z(value:Int!):Int }
                """.trimIndent(),
                "Query" to "foo",
                "{ foo { x y } }",
            ) {
                field("Foo" to "x") {
                    resolver {
                        objectSelections("a: z(value: 2)")
                        fn { _, _, _, _, _ -> null }
                    }
                }
                field("Foo" to "y") {
                    resolver {
                        objectSelections("b: z(value: 3)")
                        fn { _, _, _, _, _ -> null }
                    }
                }
            }

            assertEquals(
                KeyTree.empty,
                parameters.queryPlan.keyTree(
                    parameters,
                    checkNotNull(parameters.field),
                    outputSelectionSetFilter =
                        FieldOutputSelectionSetFilter { _, fieldName ->
                            fieldName == "x" || fieldName == "y"
                        },
                ),
            )
        }

        @Test
        fun `output selection set projection rejects an unresolved variable`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x(value:Int!):Int }",
                "Query" to "x",
                "query (${'$'}value:Int! = 2) { x(value: ${'$'}value) }",
            ).copy(coercedVariables = CoercedVariables.emptyVariables())

            assertThrows<RuntimeException> {
                parameters.queryPlan.keyTree(
                    parameters,
                    outputSelectionSetFilter =
                        FieldOutputSelectionSetFilter { _, _ -> false },
                )
            }
        }
    }

    @Nested
    inner class MaterializationPlan {
        @Test
        fun `materialization reuses resolved variables instead of rerunning their resolvers`(): Unit =
            runTest {
                val original = mkExecutionParameters(
                    "extend type Query { x(n: Int!): Int }",
                    "Query" to "x",
                    "query (${'$'}n: Int! = 2) { x(n: ${'$'}n) }",
                )
                val parameters = original.copy(
                    queryPlan = original.queryPlan.copy(
                        variablesResolvers = listOf(VariablesResolver.const(mapOf("n" to 1))),
                    ),
                )
                val result = materialize(parameters, ObjectEngineResult.Key("x", arguments = mapOf("n" to 2)))

                assertNull(result.engineResult)
            }

        @Test
        fun `materialization preserves coerced enum values`(): Unit =
            runTest {
                val schema = EngineSchema(
                    SchemaGenerator().makeExecutableSchema(
                        SchemaParser().parse("type Query { x(mode: Mode!): Int } enum Mode { A }"),
                        RuntimeWiring.newRuntimeWiring()
                            .type("Mode") { it.enumValues { 1 } }
                            .build(),
                    ),
                )
                lateinit var parameters: ExecutionParameters
                EngineTestModule(schema) {
                    field("Query" to "x") {
                        valueFromContext { context ->
                            parameters = context.executionHandle as ExecutionParameters
                            42
                        }
                    }
                }.runFeatureTest(withoutDefaultQueryNodeResolvers = true) {
                    runQuery("query (${'$'}mode: Mode! = A) { x(mode: ${'$'}mode) }")
                        .assertJson("{data: {x: 42}}")
                }
                assertEquals(mapOf("mode" to 1), parameters.coercedVariables.toMap())
                val result = materialize(parameters, ObjectEngineResult.Key("x", arguments = mapOf("mode" to 1)))

                assertEquals(42, result.engineResult)
            }

        @Test
        fun `materialization uses operation variables from the reading selection`(): Unit =
            runTest {
                val parameters = mkExecutionParameters(
                    "extend type Query { x:Int, y:Int }",
                    "Query" to "x",
                    "query (${'$'}include:Boolean! = true) { x y @include(if: ${'$'}include) }",
                )
                val result = materialize(parameters, ObjectEngineResult.Key("y"))

                assertEquals(42, result.engineResult)
            }

        private suspend fun CoroutineScope.materialize(
            parameters: ExecutionParameters,
            key: ObjectEngineResult.Key,
        ): FieldResolutionResult =
            DefaultCoroutineInterop.enterThreadLocalCoroutineContext(coroutineContext) {
                val type = parameters.currentObjectEngineResult.type
                val ledger = MatLedgerImpl(
                    Mat { shape, _ ->
                        MatResult(shape, Result.success(ResolvedEngineObjectData(type, mapOf(key.name to 42))))
                    },
                    parameters.engineExecutionContext.materializedFieldValueReader,
                )
                val objectResult = ObjectEngineResultImpl.newForType(
                    type,
                    MatSource.Ledger(ledger, KeyTreeFilter.KeepAll),
                )
                val execution = parameters.copy(
                    constants = parameters.constants.copy(
                        rootEngineResult = objectResult,
                        supervisorScopeFactory = { CoroutineScope(it) },
                        rootCoroutineContext = coroutineContext,
                    ),
                    currentObjectEngineResult = objectResult,
                    queryEngineResult = objectResult,
                )
                val shape = KeyTree.build(parameters) { field(type.name, key) }
                val plan = materializationPlan(execution, shape)

                FieldResolver(AccessCheckRunner(DefaultCoroutineInterop), DefaultCoroutineInterop)
                    .prepareMatPlanLaunch(execution, plan, shape)()
                objectResult.fieldResolutionState.await()

                val result = objectResult.getValue(key, RAW_VALUE_SLOT).getCompleted() as FieldResolutionResult
                assertTrue(result.errors.isEmpty(), result.errors.toString())
                result
            }.await()
    }

    @Nested
    inner class ResolveField {
        @Test
        fun `resolves definition alias and coerced arguments from execution parameters`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x(n:Int!):Int }",
                "Query" to "x",
                "query (${'$'}n:Int! = 1) { alias: x(n: ${'$'}n) }",
            )
            val field = checkNotNull(parameters.field)
            val resolved = field.resolveField(
                parameters,
                parameters.currentObjectEngineResult.type,
            )

            assertSame(parameters.executionStepInfo.fieldDefinition, resolved.fieldDefinition)
            assertEquals(
                ObjectEngineResult.Key("x", "alias", mapOf("n" to 1)),
                field.oerKey(resolved.arguments),
            )
        }
    }

    @Nested
    inner class FieldOutputSelectionSetFiltering {
        private val type = graphql.schema.GraphQLObjectType.newObject()
            .name("Foo")
            .build()

        @Test
        fun `field filter drops introspection and resolver-owned fields`() {
            val filter = FieldOutputSelectionSetFilter { _, fieldName -> fieldName == "resolved" }

            assertEquals(DROP, filter(type, ObjectEngineResult.Key("__typename"), topLevel = true))
            assertEquals(DROP, filter(type, ObjectEngineResult.Key("resolved"), topLevel = true))
            assertEquals(KEEP_AND_RECURSE, filter(type, ObjectEngineResult.Key("plain"), topLevel = true))
        }
    }

    @Nested
    inner class NodeOutputSelectionSetFiltering {
        private val type = graphql.schema.GraphQLObjectType.newObject()
            .name("Foo")
            .build()

        @Test
        fun `node filter drops introspection resolver-owned fields and top-level id`() {
            val filter = NodeOutputSelectionSetFilter { _, fieldName -> fieldName == "resolved" }

            assertEquals(DROP, filter(type, ObjectEngineResult.Key("__typename"), topLevel = true))
            assertEquals(DROP, filter(type, ObjectEngineResult.Key("id"), topLevel = true))
            assertEquals(DROP, filter(type, ObjectEngineResult.Key("resolved"), topLevel = true))
            assertEquals(KEEP_AND_RECURSE, filter(type, ObjectEngineResult.Key("id"), topLevel = false))
            assertEquals(KEEP_AND_RECURSE, filter(type, ObjectEngineResult.Key("plain"), topLevel = true))
        }

        @Test
        fun `initial node filter preserves resolver-owned fields`() {
            assertEquals(DROP, nodeInitialResolutionFilter(type, ObjectEngineResult.Key("__typename"), topLevel = true))
            assertEquals(DROP, nodeInitialResolutionFilter(type, ObjectEngineResult.Key("id"), topLevel = true))
            assertEquals(KEEP_AND_RECURSE, nodeInitialResolutionFilter(type, ObjectEngineResult.Key("id"), topLevel = false))
            assertEquals(KEEP_AND_RECURSE, nodeInitialResolutionFilter(type, ObjectEngineResult.Key("plain"), topLevel = true))
        }
    }

    @Nested
    inner class RequireMaterializedNotNull {
        @Test
        fun `returns non-null value`() {
            assertSame(Unit, requireMaterializedNotNull(Unit) { "unused" })
        }

        @Test
        fun `throws materialization exception for null`() {
            val thrown = assertThrows<InternalEngineException> {
                requireMaterializedNotNull(null) { "missing value" }
            }

            assertEquals("missing value", thrown.message)
        }
    }

    @Nested
    inner class MaterializationException {
        @Test
        fun `wraps message in internal engine exception`() {
            val thrown = materializationException("missing value")

            assertEquals("missing value", thrown.message)
            assertEquals(IllegalStateException::class, thrown.cause!!::class)
        }

        @Test
        fun `returns existing internal engine exception`() {
            val existing = materializationException("already wrapped")

            assertSame(existing, materializationException("ignored", cause = existing))
        }

        @Test
        fun `failed materialization preserves tenant exception`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val failure = TenantUsageException("not found")

            val result = Mat.Null.failedResultFor(KeyTree.empty, parameters, failure)

            assertSame(failure, result.source.exceptionOrNull())
        }

        @Test
        fun `failed materialization preserves wrapped tenant exception`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val failure = TenantUsageException("not found")
            val wrappedFailure = TenantResolverException(failure, "StaySpecialOffer")

            val result = Mat.Null.failedResultFor(KeyTree.empty, parameters, wrappedFailure)

            assertSame(failure, result.source.exceptionOrNull())
        }

        @ParameterizedTest
        @CsvSource("field, false", "field, true", "tenant, false", "tenant, true")
        fun `failed materialization preserves resolver failures`(
            resolverType: String,
            async: Boolean,
        ) {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val failure = NullPointerException("resolver failed")
            val attributedFailure = when (resolverType) {
                "field" -> FieldFetchingException.wrapWithPathAndLocation(failure, parameters.path, parameters.field!!.sourceLocation)
                else -> TenantResolverException(failure, "Query.x")
            }
            val cause = if (async) CompletionException(ExecutionException(attributedFailure)) else attributedFailure
            val coverage = KeyTree.build(parameters) { field("Query", key("x")) }

            val result = Mat.Null.failedResultFor(coverage, parameters, cause)

            assertSame(attributedFailure, result.source.exceptionOrNull())
            assertEquals(coverage, result.coverage)
        }

        @Test
        fun `failed materialization wraps unattributed failures as internal errors`() {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val failure = IllegalStateException("broken materialization")

            val result = Mat.Null.failedResultFor(KeyTree.empty, parameters, failure)

            val internalError = assertInstanceOf(InternalEngineException::class.java, result.source.exceptionOrNull())
            assertSame(failure, internalError.cause!!.cause)
        }
    }
}
