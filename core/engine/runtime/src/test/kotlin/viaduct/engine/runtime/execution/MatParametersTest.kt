@file:Suppress("DEPRECATION")

package viaduct.engine.runtime.execution

import graphql.execution.CoercedVariables
import graphql.language.AstPrinter
import io.kotest.matchers.collections.shouldBeEmpty
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.spi.MaterializedFieldValueReader
import viaduct.engine.api.spi.MaterializedFieldValueReader.ReadResult
import viaduct.engine.runtime.HasResolver
import viaduct.engine.runtime.MatSource
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.mat.KeyTree
import viaduct.engine.runtime.mat.KeyTreeFilter
import viaduct.engine.runtime.mat.KeyTreeFilter.Result.DROP
import viaduct.engine.runtime.mat.KeyTreeFilter.Result.KEEP_AND_RECURSE
import viaduct.engine.runtime.mat.LedgerReader
import viaduct.engine.runtime.mat.Mat
import viaduct.engine.runtime.mat.MatLedger
import viaduct.engine.runtime.mat.MatPath
import viaduct.engine.runtime.mat.MatResult
import viaduct.engine.runtime.result.ObjectEngineResult
import viaduct.graphql.utils.collectVariableReferences
import viaduct.graphql.utils.rawValue

class MatParametersTest {
    @Test
    fun `ledger source is retained`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )
        val ledger = MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default)

        val result = createAtRoot(
            parameters = parameters,
            ledger = ledger,
        )

        assertSame(ledger, result.ledger)
    }

    @Test
    fun `ledger source filters requested shape`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int y:Int }",
            "Query" to "x",
            "{ x }",
        )

        val result = createAtRoot(
            parameters = parameters,
            terminalShape = KeyTree.build(parameters) {
                field("Query", key("x"))
                field("Query", key("y"))
            },
            matFilter = { _, key, _ -> if (key.name == "x") KEEP_AND_RECURSE else DROP },
        )

        assertEquals(
            KeyTree.build(parameters) {
                field("Query", key("x"))
            },
            result.requestedShape,
        )
    }

    @Test
    fun `parameters for a standard object are created without suspending`(): Unit =
        runTest {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int }",
                "Query" to "x",
                "{ x }",
            )
            val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
            val shape = KeyTree.build(parameters) {
                field("Query", key("x"))
            }
            val objectResult = ObjectEngineResultImpl.newForType(
                queryType,
                MatSource.Ledger(MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default)),
            )

            val result = MatParameters.createWithoutSuspending(objectResult, shape, parameters)

            assertEquals(MatParameters.create(objectResult, shape, parameters), result)
        }

    @Test
    fun `parameters for a parent-managed object need the ledger's coverage`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )
        val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
        val objectResult = ObjectEngineResultImpl.newForType(
            queryType,
            MatSource.Ledger(
                MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default),
                fieldResolutionPolicy = ResolutionPolicy.PARENT_MANAGED,
            ),
        )

        val requested = KeyTree.build(parameters) {
            field("Query", key("x"))
        }
        assertNull(MatParameters.createWithoutSuspending(objectResult, requested, parameters))
    }

    @Test
    fun `covered parent-managed objects do not inspect returned coverage`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )
        val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
        val requested = KeyTree.build(parameters) {
            field("Query", key("x"))
        }
        val ledger = MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default)
        var inspections = 0
        ledger.initialize(
            MatResult(
                requested,
                Result.success(ResolvedEngineObjectData(queryType, mapOf("x" to 1))),
                returnedCoverage = {
                    inspections++
                    requested
                },
            )
        )
        val objectResult = ObjectEngineResultImpl.newForType(
            queryType,
            MatSource.Ledger(ledger, fieldResolutionPolicy = ResolutionPolicy.PARENT_MANAGED),
        )

        val result = MatParameters.createWithoutSuspending(objectResult, requested, parameters)

        assertNotNull(result)
        assertEquals(requested, result?.requestedShape)
        assertEquals(0, inspections)
    }

    @Test
    fun `parent-managed descendants retain fields excluded by their standard backing source`(): Unit =
        runTest {
            val parameters = mkExecutionParameters(
                schemaSDL = "extend type Query { child:Child } type Child { value:Int }",
                coordinate = "Child" to "value",
                query = "{ child { value } }",
            ) {
                fieldWithValue(
                    "Query" to "child",
                    ResolvedEngineObjectData(checkNotNull(schema.schema.getObjectType("Child")), mapOf("value" to 7)),
                )
            }
            val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
            val childType = parameters.currentObjectEngineResult.type
            val requested = KeyTree.build(parameters) { field("Child", key("value")) }
            val ledger = MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default).apply {
                initialize(
                    MatResult(
                        coverage = KeyTree.build(parameters) { field("Query", key("child")) { field("Child", key("value")) } },
                        source = Result.success(ResolvedEngineObjectData(queryType, mapOf("child" to ResolvedEngineObjectData(childType, mapOf("value" to 7))))),
                    )
                )
            }
            val parent = ObjectEngineResultImpl.newForType(
                queryType,
                MatSource.Ledger(
                    ledger,
                    FieldOutputSelectionSetFilter(HasResolver { type, name -> type === childType && name == "value" }),
                ),
            )
            val child = ObjectEngineResultImpl.newForType(
                childType,
                MatSource.Embedded(parent, MatPath.Segment(childType, ObjectEngineResult.Key("child")), ResolutionPolicy.PARENT_MANAGED),
            )
            val prepared = MatParameters.createWithoutSuspending(child, requested, parameters)
                ?: MatParameters.create(child, requested, parameters)
            val reader = LedgerReader(prepared.ledger, prepared.path, prepared.requestedShape, MaterializedFieldValueReader.Default)

            assertTrue(reader.canFetch(ObjectEngineResult.Key("value")))
            assertEquals(ReadResult(7, false), reader.read(ObjectEngineResult.Key("value")))
        }

    @Test
    fun `parent-managed reads discover uncovered returned fields`(): Unit =
        runTest {
            val parameters = mkExecutionParameters(
                "extend type Query { x:Int y:Int }",
                "Query" to "x",
                "{ x y }",
            )
            val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
            val covered = KeyTree.build(parameters) {
                field("Query", key("x"))
            }
            val requested = KeyTree.build(parameters) {
                field("Query", key("x"))
                field("Query", key("y"))
            }
            var inspections = 0
            val ledger = MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default)
            ledger.initialize(
                MatResult(
                    covered,
                    Result.success(ResolvedEngineObjectData(queryType, mapOf("x" to 1, "y" to 2))),
                    returnedCoverage = {
                        inspections++
                        requested
                    },
                )
            )
            val objectResult = ObjectEngineResultImpl.newForType(
                queryType,
                MatSource.Ledger(ledger, fieldResolutionPolicy = ResolutionPolicy.PARENT_MANAGED),
            )

            assertNull(MatParameters.createWithoutSuspending(objectResult, requested, parameters))
            assertEquals(0, inspections)
            assertEquals(requested, MatParameters.create(objectResult, requested, parameters).requestedShape)
            assertEquals(1, inspections)
        }

    @Test
    fun `ledger source preserves parameters`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )

        val result = createAtRoot(parameters)

        assertSame(parameters, result.parameters)
    }

    @Test
    fun `ledger source uses root path`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )
        val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType

        val result = createAtRoot(parameters)

        assertEquals(MatPath(queryType), result.path)
    }

    @Test
    fun `ledger source preserves root node id`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )

        val result = createAtRoot(
            parameters = parameters,
            rootNodeId = "Query:1",
        )

        assertEquals("Query:1", result.rootNodeId)
    }

    @Test
    fun `unbacked source throws`() {
        val parameters = mkExecutionParameters(
            "extend type Query { x:Int }",
            "Query" to "x",
            "{ x }",
        )
        val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType

        val thrown = assertThrows<IllegalStateException> {
            MatParameters.createWithoutSuspending(
                objectResult = ObjectEngineResultImpl.newForType(queryType),
                terminalShape = KeyTree.empty,
                terminalParameters = parameters,
            )
        }

        assertEquals(
            "MatParameters requires a ledger-backed OER, found no backing at Query",
            thrown.message,
        )
    }

    @Test
    fun `embedded sources order path segments from root`() {
        val parameters = mkExecutionParameters(
            schemaSDL = "extend type Query { a:A } type A { b:B } type B { x:Int }",
            coordinate = "B" to "x",
            query = "{ a { b { x } } }",
        ) {
            fieldWithValue(
                "Query" to "a",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("A")),
                    mapOf(
                        "b" to ResolvedEngineObjectData(
                            checkNotNull(schema.schema.getObjectType("B")),
                            emptyMap(),
                        )
                    ),
                ),
            )
        }
        val schema = parameters.engineExecutionContext.activeSchema
        val queryType = schema.schema.queryType
        val aType = checkNotNull(schema.schema.getObjectType("A"))
        val bType = checkNotNull(schema.schema.getObjectType("B"))
        val aSegment = MatPath.Segment(aType, ObjectEngineResult.Key("a"))
        val bSegment = MatPath.Segment(bType, ObjectEngineResult.Key("b"))

        val result = createEmbedded(parameters, aSegment, bSegment)

        assertEquals(
            MatPath(queryType, listOf(aSegment, bSegment)),
            result.path,
        )
    }

    @Test
    fun `embedded source wraps terminal shape`() {
        val parameters = mkExecutionParameters(
            schemaSDL = "extend type Query { f:F } type F { x:Int }",
            coordinate = "F" to "x",
            query = "{ f { x } }",
        ) {
            fieldWithValue(
                "Query" to "f",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("F")),
                    emptyMap(),
                ),
            )
        }
        val segment = MatPath.Segment(
            parameters.currentObjectEngineResult.type,
            ObjectEngineResult.Key("f"),
        )

        val result = createEmbedded(
            parameters,
            segment,
            terminalShape = KeyTree.build(parameters) {
                field("F", key("x"))
            },
        )

        assertEquals(
            KeyTree.build(parameters) {
                field("Query", key("f")) {
                    field("F", key("x"))
                }
            },
            result.requestedShape,
        )
    }

    @Test
    fun `embedded source rebuilds parameters at root`() {
        val parameters = mkExecutionParameters(
            schemaSDL = "extend type Query { f:F } type F { x:Int }",
            coordinate = "F" to "x",
            query = "{ f { x } }",
        ) {
            fieldWithValue(
                "Query" to "f",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("F")),
                    emptyMap(),
                ),
            )
        }
        val segment = MatPath.Segment(
            parameters.currentObjectEngineResult.type,
            ObjectEngineResult.Key("f"),
        )

        val result = createEmbedded(parameters, segment)

        assertEquals(
            KeyTree.build(parameters) {
                field("Query", key("f")) {
                    field("F", key("x"))
                }
            },
            result.parameters.queryPlan.keyTree(result.parameters),
        )
        assertSame(ExecutionOrigin.Root, result.parameters.executionOrigin)
    }

    @Test
    fun `embedded source inlines ancestor variable references`() {
        val outerParameters = mkExecutionParameters(
            schemaSDL = "extend type Query { f(arg:Int!):Foo } type Foo { x:Int }",
            coordinate = "Foo" to "x",
            query = "query(\$v:Int! = 1) { f(arg:\$v) { x } }",
        ) {
            fieldWithValue(
                "Query" to "f",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("Foo")),
                    emptyMap(),
                ),
            )
        }
        val childPlan = outerParameters.queryPlan.copy(
            selectionSet = outerParameters.selectionSet,
        )
        val childParameters = outerParameters.forChildPlan(
            childPlan,
            CoercedVariables.of(mapOf("v" to 2)),
            outerParameters.targetForChildPlan(childPlan),
        )

        val matParams = createEmbedded(
            parameters = childParameters,
            MatPath.Segment(
                outerParameters.currentObjectEngineResult.type,
                ObjectEngineResult.Key("f", arguments = mapOf("arg" to 1)),
            ),
            terminalShape = KeyTree.build(childParameters) {
                field("Foo", key("x"))
            },
        )

        val rebuiltField = matParams.parameters.selectionSet.selections.single() as QueryPlan.Field
        assertEquals(
            1,
            rebuiltField.field.arguments.single().value.rawValue(),
        )
        rebuiltField.field.collectVariableReferences().shouldBeEmpty()
    }

    @Test
    fun `embedded source through a union field keeps the member type condition`() {
        val parameters = mkExecutionParameters(
            schemaSDL = "extend type Query { f:U } union U = A | B type A { g:G } type B { y:Int } type G { x:Int }",
            coordinate = "G" to "x",
            query = "{ f { ... on A { g { x } } } }",
        ) {
            fieldWithValue(
                "Query" to "f",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("A")),
                    emptyMap(),
                ),
            )
            fieldWithValue(
                "A" to "g",
                ResolvedEngineObjectData(
                    checkNotNull(schema.schema.getObjectType("G")),
                    emptyMap(),
                ),
            )
        }
        val schema = parameters.engineExecutionContext.activeSchema.schema

        val result = createEmbedded(
            parameters,
            MatPath.Segment(checkNotNull(schema.getObjectType("A")), ObjectEngineResult.Key("f")),
            MatPath.Segment(checkNotNull(schema.getObjectType("G")), ObjectEngineResult.Key("g")),
        )

        assertEquals(
            "{f{...on A{g{x}}}}",
            AstPrinter.printAstCompact(result.parameters.selectionSet.toAstSelectionSet()),
        )
    }

    private fun createAtRoot(
        parameters: ExecutionParameters,
        terminalShape: KeyTree = KeyTree.empty,
        ledger: MatLedger = MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default),
        matFilter: KeyTreeFilter = KeyTreeFilter.KeepAll,
        rootNodeId: String? = null,
    ): MatParameters {
        val queryType = parameters.engineExecutionContext.activeSchema.schema.queryType
        return checkNotNull(
            MatParameters.createWithoutSuspending(
                objectResult = ObjectEngineResultImpl.newForType(
                    queryType,
                    MatSource.Ledger(
                        ledger = ledger,
                        matFilter = matFilter,
                        rootNodeId = rootNodeId,
                    ),
                ),
                terminalShape = terminalShape,
                terminalParameters = parameters,
            )
        )
    }

    private fun createEmbedded(
        parameters: ExecutionParameters,
        vararg segments: MatPath.Segment,
        terminalShape: KeyTree = KeyTree.empty,
    ): MatParameters {
        val schema = parameters.engineExecutionContext.activeSchema
        val queryType = schema.schema.queryType
        var objectResult = ObjectEngineResultImpl.newForType(
            queryType,
            MatSource.Ledger(MatLedgerImpl(Mat.Null, MaterializedFieldValueReader.Default)),
        )

        for (segment in segments) {
            objectResult = ObjectEngineResultImpl.newForType(
                segment.type,
                MatSource.Embedded(objectResult, segment),
            )
        }

        return checkNotNull(
            MatParameters.createWithoutSuspending(
                objectResult = objectResult,
                terminalShape = terminalShape,
                terminalParameters = parameters,
            )
        )
    }
}
