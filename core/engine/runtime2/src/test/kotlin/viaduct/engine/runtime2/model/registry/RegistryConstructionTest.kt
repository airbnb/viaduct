@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.model.registry

import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.airbnb.resolverRegistryWithRequestDependencies
import viaduct.engine.runtime2.bootstrap.fromObjectField
import viaduct.engine.runtime2.bootstrap.fromQueryField
import viaduct.engine.runtime2.bootstrap.resolverRegistryOf
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.MaterializeSelection
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.additionalContextForResolver
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.nodeReferenceIdentityOrNull
import viaduct.engine.runtime2.model.nodeRootFieldReferenceOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.mayDemandFrom
import viaduct.engine.runtime2.model.testing.referenceConstructionDemand
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.lowering.LOWERED_TYPENAME_FIELD
import viaduct.engine.runtime2.schema.lowering.loweredFieldFromSourceCoordinate
import viaduct.engine.runtime2.schema.materializeSelectionsFrom
import viaduct.engine.runtime2.schema.selectionsFrom
import viaduct.graphql.schema.ViaductSchema

class RegistryConstructionTest {
    @ParameterizedTest
    @EnumSource(ProviderFragment::class)
    fun `shared Query dependencies retain direct inputs and shared links`(root: ProviderFragment) {
        val schemas = schemas(
            "type Query { item: Item ${(0..28).joinToString(" ") { "f$it: Int" }} } type Item { value: Int }",
        )
        val schema = schemas.loweredSchema
        val query = schema.requireQueryTypeDef()
        val item = schema.requireObjectField("Query", "item")
        val empty = schema.emptyFragmentOf("Query")
        val resolvers = buildMap<ViaductSchema.Field, FieldResolverDefinition> {
            put(item, fieldResolverOf(empty) { _, _ -> engineObjectDataOf(schema.requireType("Item") as ViaductSchema.Object, mapOf("value" to 1)) })
            for (index in 0..28) {
                val field = schema.requireObjectField("Query", "f$index")
                val selections = if (index < 2) "item { value }" else "f${index - 1} f${index - 2}"
                val input = fragment(schemas, "fragment Input on Query { $selections }", field)
                put(
                    field,
                    fieldResolverOf(
                        objectFragment = if (root == ProviderFragment.OBJECT) input else empty,
                        queryFragment = if (root == ProviderFragment.QUERY) input else empty,
                    ) { _, _, _ -> 1 },
                )
            }
        }

        val registry = resolverRegistryOf(schemas, emptyMap(), resolvers, variableProviders = emptyMap())

        for (index in 0..28) {
            val template = requireNotNull(registry.referenceConstructionDemand(schema.requireObjectField("Query", "f$index")))
            val input = requireNotNull(template.queryRootDemand)
            assertSame(if (root == ProviderFragment.OBJECT) template.objectDemand else template.queryDemand, input)
            val direct = input.reusableDemand
            val fields = if (index < 2) setOf("item") else setOf("f${index - 1}", "f${index - 2}")
            assertEquals(fields, direct.keys().map { it.field.name }.toSet())
            assertEquals(direct.groundKeys(), input.dependencies.keys)
            input.dependencies.forEach { (key, dependency) ->
                assertSame(registry.precomputedConstructionDemand(key.field, context = null), dependency.direct)
                assertSame(registry.referenceConstructionDemand(key.field), dependency)
            }
            if (index < 2) {
                val children = direct.byKey().values.single { it.key.field == item }.subselections
                assertEquals(1, children.size)
                assertEquals(setOf("value"), children.merge(schema.requireType("Item") as ViaductSchema.Object).keys().map { it.field.name }.toSet())
            }
            assertSame(query, direct.type)
        }
    }

    @Test
    fun `rejects erroneous object and Query fragment arguments before assembly`() {
        val schemas = schemas("type Query { result(seed: Int): Int echo(value: Int): Int dependency(value: Int): Int box: Box } type Box { dependency(value: Int): Int }")
        val schema = schemas.loweredSchema
        val query = schema.requireQueryTypeDef()
        val owner = schema.requireObjectField("Query", "result")
        val variable = Arguments.Variable.of(owner, "seed")
        val symbolic = fragment(schemas, "fragment Input on Query { echo(value: ${'$'}seed) }", owner).materializeSelections
        val empty = schema.emptyFragmentOf("Query")
        for (root in ProviderFragment.entries) {
            for (nested in listOf(false, true)) {
                val invalid = Fragment.of(query, symbolic + erroneousSelections(schema, nested), SelectionForestFactory())
                val resolvers =
                    query.fields.filter { it.name != LOWERED_TYPENAME_FIELD }
                        .associateTo(mutableMapOf<ViaductSchema.Field, FieldResolverDefinition>()) { field ->
                            field to fieldResolverOf(empty) { _, _ -> null }
                        }
                resolvers[owner] =
                    fieldResolverOf(
                        objectFragment = if (root == ProviderFragment.OBJECT) invalid else empty,
                        queryFragment = if (root == ProviderFragment.QUERY) invalid else empty,
                    ) { _, _, _ -> null }

                val failure = assertFailsWith<IllegalArgumentException> {
                    resolverRegistryOf(
                        schema = schemas,
                        nodeResolvers = emptyMap(),
                        fieldResolvers = resolvers,
                        variableProviders = mapOf(variable to schema.fromArgument(owner, "seed")),
                    )
                }

                val typeName = if (nested) "Box" else "Query"
                assertEquals("Registry fragment contains erroneous arguments for $typeName/dependency", failure.message)
            }
        }
    }

    @Test
    fun `canonical templates reject erroneous arguments in either root`() {
        val schema = schemas("type Query { dependency(value: Int): Int box: Box } type Box { dependency(value: Int): Int }").loweredSchema
        for (root in ProviderFragment.entries) {
            for (nested in listOf(false, true)) {
                val invalid = erroneousSelections(schema, nested)
                val failure = assertFailsWith<IllegalArgumentException> {
                    ResolverFragmentTemplates(
                        objectFragmentTemplate = if (root == ProviderFragment.OBJECT) invalid else materializeSelectionForestOf(),
                        queryFragmentTemplate = if (root == ProviderFragment.QUERY) invalid else materializeSelectionForestOf(),
                    )
                }

                val typeName = if (nested) "Box" else "Query"
                assertEquals("Registry fragment contains erroneous arguments for $typeName/dependency", failure.message)
            }
        }
    }

    @Test
    fun `constructs an executable registry and assumptions through main APIs`(): Unit =
        runBlocking {
            val schemas = schemas("type Query { greeting: String }")
            val schema = schemas.loweredSchema
            val greeting = schema.requireObjectField("Query", "greeting")
            val registry =
                resolverRegistryOf(
                    schema = schemas,
                    nodeResolvers = emptyMap(),
                    fieldResolvers = mapOf(greeting to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> "hello" }),
                    variableProviders = emptyMap(),
                )
            val world = Assumptions.of(schema, registry)
            val root = registry.createRootQueryInput()

            assertSame(schema, world.schema)
            assertSame(registry, world.resolverRegistry)
            assertSame(schema.requireQueryTypeDef(), root.schemaType)
            assertTrue(root.getSelections().none())
            assertEquals(
                "hello",
                registry.resolver(greeting)(
                    input = root,
                    queryValue = root,
                    arguments = Arguments.Resolved.of(greeting, emptyMap()),
                    executionContext = ResolutionExecutionContext.Unsupported,
                ),
            )
            val typename = schema.loweredFieldFromSourceCoordinate("Query", "__typename") as ViaductSchema.ObjectField
            assertTrue(registry.mayDemandFrom(typename).isEmpty())
            assertEquals(
                "Query",
                registry.resolver(typename)(
                    input = root,
                    queryValue = root,
                    arguments = Arguments.Resolved.of(typename, emptyMap()),
                    executionContext = ResolutionExecutionContext.Unsupported,
                ),
            )
        }

    @Test
    fun `does not supply fixture defaults for missing Query resolvers`() {
        val schemas = schemas("type Query { missing: String }")

        val failure =
            assertFailsWith<IllegalArgumentException> {
                resolverRegistryOf(
                    schema = schemas,
                    nodeResolvers = emptyMap(),
                    fieldResolvers = emptyMap(),
                    variableProviders = emptyMap(),
                )
            }

        assertTrue(failure.message.orEmpty().contains("Query fields without field resolvers: missing"))
    }

    @Test
    fun `dispatches canonical node references and retains their authoritative identity`(): Unit =
        runBlocking {
            val schemas =
                schemas(
                    """
                    type Query { node(id: ID!): Node user: User }
                    interface Node { id: ID! }
                    type User implements Node { id: ID! name: String }
                    """,
                )
            val schema = schemas.loweredSchema
            val userType = schema.requireType("User") as ViaductSchema.Object
            val userField = schema.requireObjectField("Query", "user")
            val nodeField = schema.requireObjectField("Query", "node")
            val observedIds = mutableListOf<String>()
            val registry =
                resolverRegistryOf(
                    schema = schemas,
                    nodeResolvers =
                        mapOf(
                            userType to nodeResolverOf { id ->
                                observedIds += id
                                engineObjectDataOf(userType, mapOf("name" to "Ada"))
                            },
                        ),
                    fieldResolvers =
                        mapOf(
                            nodeField to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null },
                            userField to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                                nodeRootFieldReferenceOf(nodeField, userType, "42")
                            },
                        ),
                    variableProviders = emptyMap(),
                )
            val root = registry.createRootQueryInput()
            val reference =
                assertIs<RootFieldReferenceData>(
                    registry.resolver(userField)(
                        input = root,
                        queryValue = root,
                        arguments = Arguments.Resolved.of(userField, emptyMap()),
                        executionContext = ResolutionExecutionContext.Unsupported,
                    ),
                )

            assertSame(nodeField, reference.targetField)
            assertSame(userType, reference.nodeReferenceIdentityOrNull()?.type)
            assertEquals("42", reference.nodeReferenceIdentityOrNull()?.id)
            val node =
                assertIs<EngineObjectData.Sync>(
                    registry.resolver(nodeField)(
                        input = root,
                        queryValue = root,
                        arguments = reference.arguments,
                        selections = schemas.selectionsFrom("fragment Demand on User { id name }").second,
                        executionContext = ResolutionExecutionContext.Unsupported,
                    ),
                )
            assertSame(userType, node.schemaType)
            assertEquals(setOf("id", "name"), node.getSelections().toSet())
            assertEquals("42", node.get("id"))
            assertEquals("Ada", node.get("name"))
            assertEquals(listOf("42"), observedIds)
        }

    @ParameterizedTest
    @EnumSource(NodeResolverFunction.Mode::class)
    internal fun `execution-selected node lookups retain identity and ID-only loading contracts`(mode: NodeResolverFunction.Mode) =
        runBlocking {
            val schemas = schemas(
                "type Query { node(id: ID!): Node } interface Node { id: ID! } type User implements Node { id: ID! name: String extra: String }",
            )
            val schema = schemas.loweredSchema
            val user = schema.requireType("User") as ViaductSchema.Object
            val node = schema.requireObjectField("Query", "node")
            val demands = mutableListOf<Set<String>>()
            val selected = NodeResolverFunction(mode) { id, demand, _ ->
                assertEquals("42", id)
                demands += demand.merge(user).keys().map { it.field.name }.toSet()
                val fields = if (mode == NodeResolverFunction.Mode.SELECTIVE) {
                    mapOf("name" to "Ada")
                } else {
                    mapOf("id" to "wrong", "name" to "Ada", "extra" to "omit")
                }
                engineObjectDataOf(user, fields)
            }
            val bootstrap = selectiveNodeResolverOf { _, _ -> error("Bootstrap lookup must not run") }
            val registry = resolverRegistryOf(
                schema = schemas,
                nodeResolvers = mapOf(user to selectingNodeResolverOf(bootstrap) { selected }),
                fieldResolvers = mapOf(node to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null }),
                variableProviders = emptyMap(),
            )
            val root = registry.createRootQueryInput()
            for (fields in listOf("id name", "id")) {
                val result = assertIs<EngineObjectData.Sync>(
                    registry.resolver(node)(
                        input = root,
                        queryValue = root,
                        arguments = nodeRootFieldReferenceOf(node, user, "42").arguments,
                        selections = schemas.selectionsFrom("fragment Demand on User { $fields }").second,
                        executionContext = ResolutionExecutionContext.Unsupported,
                    ),
                )
                assertEquals(fields.split(" ").toSet(), result.getSelections().toSet())
                assertEquals("42", result.get("id"))
                if ("name" in fields) assertEquals("Ada", result.get("name"))
            }
            val expected = when (mode) {
                NodeResolverFunction.Mode.NONSELECTIVE -> listOf(setOf("name"), emptySet())
                NodeResolverFunction.Mode.SELECTIVE -> listOf(setOf("name"))
            }
            assertEquals(expected, demands)
        }

    @Test
    fun `static definitions retain one prepared dependency description`() {
        val schemas = schemas("type Query { first: String }")
        val schema = schemas.loweredSchema
        val field = schema.requireObjectField("Query", "first")
        val registry = resolverRegistryOf(
            schemas,
            emptyMap(),
            mapOf(field to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> "first" }),
            variableProviders = emptyMap(),
        )
        val resolver = registry.resolver(field)
        assertEquals(1, resolver.dependencyAlternatives.size)
        assertSame(resolver.declaredDependencies, resolver.dependenciesFor(null))
        assertSame(resolver, registry.resolver(field))
    }

    @Test
    fun `replacing a node lookup's function or output drops its promise unless the caller keeps it`() {
        val schema = schemas("type Query { result: Int }").loweredSchema
        val ordinary = fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null }
        val lookup = ordinary.returningTypesNamedByIds()

        assertEquals(true, lookup.mapFunction(returnsSameTypes = true) { it }.returnsTypesNamedByIds)
        assertEquals(false, lookup.mapFunction { it }.returnsTypesNamedByIds)
        assertEquals(false, lookup.mapOutput { it }.returnsTypesNamedByIds)
        assertEquals(false, ordinary.mapFunction(returnsSameTypes = true) { it }.returnsTypesNamedByIds)
    }

    @Test
    fun `dependency activation switches both fragments and provider without replacing execution`(): Unit =
        runBlocking {
            val schemas = schemas("type Query { source(x: Int): Int result: Int }")
            val schema = schemas.loweredSchema
            val result = schema.requireObjectField("Query", "result")
            val query = schema.requireQueryTypeDef()
            var enabled = true
            var providerCalls = 0
            var executionCalls = 0
            var selectionCalls = 0
            val requirement = fragment(schemas, "fragment Input on Query { selected: source(x: \$provided) }", result)
            val definition = FieldResolverDefinition.of(requirement, requirement) { _, _, _, _, _ -> ++executionCalls }
                .withVariablesProvider(setOf("provided")) {
                    providerCalls++
                    mapOf("provided" to 7)
                }
                .mapFunction { it }
                .mapOutput { it }
                .mapDemand { it }
            val fields = mapOf<ViaductSchema.Field, FieldResolverDefinition>(
                result to definition,
                schema.requireObjectField("Query", "source") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 7 },
            )
            val registry = resolverRegistryWithRequestDependencies(
                schemas,
                emptyMap(),
                fields,
                variableProviders = emptyMap(),
                fieldDependenciesEnabled = mapOf(
                    result to {
                        selectionCalls++
                        enabled
                    }
                ),
                selectionForestFactory = SelectionForestFactory(),
            )
            assertEquals(0, selectionCalls)
            val staticRegistry = resolverRegistryOf(schemas, emptyMap(), fields, variableProviders = emptyMap())
            val resolver = registry.resolver(result)
            val active = resolver.dependenciesFor(null)
            val activeTemplate = requireNotNull(registry.precomputedConstructionDemand(result, context = null))
            assertFalse(activeTemplate.objectDemand.templatedDemand.isEmpty())
            assertFalse(activeTemplate.queryDemand.templatedDemand.isEmpty())
            assertEquals(2, resolver.dependencyAlternatives.size)
            assertFalse(active.objectFragment.isEmpty())
            assertFalse(active.queryFragment.isEmpty())
            assertEquals(setOf("provided"), active.variables.keys.map { it.variableName }.toSet())
            assertEquals(mapOf("provided" to 7), active.variablesProvider!!(Arguments.Resolved.of(result, emptyMap())))
            val occurrence = viaduct.engine.runtime2.model.ResolverOccurrenceId.at(ObjectEngineResult.of(query), listOf(ObjectEngineResult.GroundKey.of(result, emptyMap())))
            assertFalse(active.instantiateObjectMaterializationSelections(occurrence).isEmpty())
            assertFalse(active.instantiateQueryMaterializationSelections(occurrence).isEmpty())
            assertEquals(1, active.instantiatedVariableDefinitions(occurrence).size)
            enabled = false
            val inactive = resolver.dependenciesFor(null)
            val staticResolver = staticRegistry.resolver(result)
            assertSame(staticResolver.declaredDependencies, staticResolver.dependenciesFor(null))
            assertFalse(staticResolver.dependenciesFor(null).objectFragment.isEmpty())
            val inactiveTemplate = requireNotNull(registry.precomputedConstructionDemand(result, context = null))
            assertTrue(inactiveTemplate.objectDemand.reusableDemand.isEmpty())
            assertTrue(inactiveTemplate.objectDemand.templatedDemand.isEmpty())
            assertTrue(inactiveTemplate.queryDemand.reusableDemand.isEmpty())
            assertTrue(inactiveTemplate.queryDemand.templatedDemand.isEmpty())
            assertTrue(requireNotNull(inactiveTemplate.queryRootDemand).reusableDemand.isEmpty())
            assertSame(inactiveTemplate, registry.precomputedConstructionDemand(result, context = null))
            enabled = true
            assertSame(activeTemplate, registry.precomputedConstructionDemand(result, context = null))
            enabled = false
            assertTrue(inactive.objectFragment.isEmpty())
            assertTrue(inactive.queryFragment.isEmpty())
            assertTrue(inactive.variables.isEmpty())
            assertEquals(null, inactive.variablesProvider)
            assertTrue(inactive.instantiateFragments(occurrence).objectFragment.constructionSelections.isEmpty())
            assertTrue(inactive.instantiateFragments(occurrence).queryFragment.constructionSelections.isEmpty())
            assertTrue(inactive.instantiatedVariableDefinitions(occurrence).isEmpty())
            assertTrue(inactive.instantiatedFieldPathVariableDefinitions(occurrence).isEmpty())
            assertSame(inactive, resolver.dependenciesFor(null))
            assertSame(resolver, registry.resolver(result))
            val input = engineObjectDataOf(query)
            assertEquals(1, resolver(input, input, Arguments.Resolved.of(result, emptyMap()), executionContext = ResolutionExecutionContext.Unsupported))
            assertEquals(1, providerCalls)
            enabled = true
            assertSame(active, resolver.dependenciesFor(null))
        }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = [false, true])
    fun `dependency activation preserves the prepared output contract`(selective: Boolean): Unit =
        runBlocking {
            val schemas = schemas("type Query { source: Int result: Item } type Item { selected: String extra: String }")
            val schema = schemas.loweredSchema
            val field = schema.requireObjectField("Query", "result")
            val item = schema.requireType("Item") as ViaductSchema.Object
            val query = schema.requireQueryTypeDef()
            val backing = Any()
            var enabled = true
            val function: SelectiveFieldResolverFunction = { _, _, _, _, _, _ ->
                engineObjectDataOf(item, mapOf("selected" to "keep", "extra" to "extra"), additionalContextForResolver = backing)
            }
            val input = fragment(schemas, "fragment Input on Query { source }", field)
            val definition = if (selective) {
                FieldResolverDefinition.ofSelective(input, null, function)
            } else {
                FieldResolverDefinition.ofSelectionAwareNonselective(input, null, function)
            }
            val registry = resolverRegistryWithRequestDependencies(
                schemas,
                emptyMap(),
                mapOf(
                    field to definition,
                    schema.requireObjectField("Query", "source") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 1 },
                ),
                variableProviders = emptyMap(),
                fieldDependenciesEnabled = mapOf(field to { enabled }),
                selectionForestFactory = SelectionForestFactory(),
            )
            val resolver = registry.resolver(field)
            val demand = schemas.selectionsFrom("fragment Demand on Item { selected }").second
            for (active in listOf(true, false, true)) {
                enabled = active
                assertEquals(active, !resolver.dependenciesFor(null).objectFragment.isEmpty())
                val value = assertIs<EngineObjectData.Sync>(
                    resolver(
                        engineObjectDataOf(query),
                        engineObjectDataOf(query),
                        Arguments.Resolved.of(field, emptyMap()),
                        demand,
                        ResolutionExecutionContext.Unsupported,
                    )
                )
                assertEquals(setOf("selected", "extra"), value.getSelections().toSet())
                assertSame(backing, value.additionalContextForResolver)
                assertSame(resolver, registry.resolver(field))
            }
        }

    @Test
    fun `registry dependency activation rejects a field without a resolver`() {
        val schemas = schemas("type Query { item: Item } type Item { value: Int }")
        val schema = schemas.loweredSchema
        val missing = schema.requireObjectField("Item", "value")

        val failure = assertFailsWith<IllegalArgumentException> {
            resolverRegistryWithRequestDependencies(
                schemas,
                emptyMap(),
                mapOf(schema.requireObjectField("Query", "item") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null }),
                variableProviders = emptyMap(),
                fieldDependenciesEnabled = mapOf(missing to { false }),
                selectionForestFactory = SelectionForestFactory(),
            )
        }

        assertEquals("Dependency activation requires a registered resolver for Item/value", failure.message)
    }

    @Test
    fun `empty dependencies do not evaluate the registry activation predicate`() {
        val schemas = schemas("type Query { value: Int }")
        val schema = schemas.loweredSchema
        val field = schema.requireObjectField("Query", "value")
        val registry = resolverRegistryWithRequestDependencies(
            schemas,
            emptyMap(),
            mapOf(field to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 1 }),
            variableProviders = emptyMap(),
            fieldDependenciesEnabled = mapOf(field to { error("Empty inputs need no execution decision") }),
            selectionForestFactory = SelectionForestFactory(),
        )
        val resolver = registry.resolver(field)

        assertSame(resolver.declaredDependencies, resolver.dependenciesFor(null))
        assertEquals(1, resolver.dependencyAlternatives.size)
        val template = requireNotNull(registry.precomputedConstructionDemand(field, context = null))
        assertSame(template, registry.precomputedConstructionDemand(field, context = null))
    }

    @Test
    fun `node selectors still reject nested selectors`() {
        val lookup = nodeResolverOf { _: String -> null }
        val selectingNode = selectingNodeResolverOf(lookup) { lookup }
        assertFailsWith<IllegalArgumentException> {
            selectingNodeResolverOf(lookup) { selectingNode }.forExecution(ResolutionExecutionContext.Unsupported)
        }
    }

    @Test
    fun `compiles owned variables without conflating object and Query provider paths`() {
        val schemas = schemas("type Query { source: Int! use(x: Int!): Int! result(x: Int!): Int }")
        val schema = schemas.loweredSchema
        val result = schema.requireObjectField("Query", "result")
        val objectSource =
            "fragment ObjectInput on Query { selected: source objectUse: use(x: \$object) argumentUse: use(x: \$arg) providerUse: use(x: \$provided) }"
        val querySource = "fragment QueryInput on Query { selected: source queryUse: use(x: \$query) }"
        val resultDefinition =
            fieldResolverOf(fragment(schemas, objectSource, result), fragment(schemas, querySource, result)) { _, _, _ -> null }
                .withVariablesProvider(setOf("provided")) { arguments -> mapOf("provided" to arguments.fieldValues.getValue("x")) }
        val registry =
            resolverRegistryOf(
                schema = schemas,
                nodeResolvers = emptyMap(),
                fieldResolvers =
                    mapOf(
                        schema.requireObjectField("Query", "source") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 1 },
                        schema.requireObjectField("Query", "use") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, arguments -> arguments.fieldValues.getValue("x") },
                        result to resultDefinition,
                    ),
                variableProviders =
                    mapOf(
                        Arguments.Variable.of(result, "arg") to schema.fromArgument(result, "x"),
                        Arguments.Variable.of(result, "object") to schemas.fromObjectField(objectSource, listOf("selected"), variableField = result),
                        Arguments.Variable.of(result, "query") to schemas.fromQueryField(querySource, listOf("selected"), variableField = result),
                    ),
            )
        val variables = registry.resolver(result).declaredDependencies.variables

        assertEquals(setOf("arg", "object", "query", "provided"), variables.keys.map { it.variableName }.toSet())
        variables.keys.forEach { variable ->
            assertSame(result, assertIs<ResolverTarget.FieldValueResolverTarget>(variable.target).field)
        }
        val byName = variables.entries.associate { it.key.variableName to it.value }
        assertEquals("x", assertIs<VariableDefinition.FromArgument>(byName.getValue("arg")).argument.name)
        assertSame(VariableDefinition.FromProvider, byName.getValue("provided"))
        for ((name, provider) in listOf("object" to ProviderFragment.OBJECT, "query" to ProviderFragment.QUERY)) {
            val definition = assertIs<VariableDefinition.FromField>(byName.getValue(name))
            assertEquals(provider, definition.providerFragment)
            assertEquals(listOf("selected"), definition.responsePath)
            assertSame(schema.requireObjectField("Query", "source"), definition.path.single().field)
        }
    }

    @Test
    fun `prepares field and type checker registrations with the world factory`() {
        val schemas = schemas(
            """
            directive @parent on FIELD_DEFINITION
            type Query { item: Item }
            type Item { value: String box: Box }
            type Box { child: Child fieldInput: Int typeInput: Int }
            type Child { parent: Box @parent forField: Int forType: Int }
            """.trimIndent(),
        )
        val schema = schemas.loweredSchema
        val query = schema.requireQueryTypeDef()
        val itemField = schema.requireObjectField("Query", "item")
        val item = schema.requireType("Item") as ViaductSchema.Object
        val field = schema.requireObjectField("Item", "value")
        val forField = schema.requireObjectField("Child", "forField")
        val forType = schema.requireObjectField("Child", "forType")

        fun inputs(source: String) = mapOf("input" to ResolverFragmentTemplates(fragment(schemas, source, field).materializeSelections, materializeSelectionForestOf()))
        val fieldChecker = FieldCheckerResolver.of(field, query, inputs("fragment Input on Item { box { child { forField } } }")) { _, _, _ -> CheckerResult.Success }
        val typeChecker = TypeCheckerResolver.of(item, query, inputs("fragment Input on Item { box { child { forType } } }")) { _, _ -> CheckerResult.Success }

        fun registry(
            fieldChecker: FieldCheckerResolver,
            typeChecker: TypeCheckerResolver,
            selectionForestFactory: SelectionForestFactory,
        ): ResolverRegistry =
            resolverRegistryOf(
                schema = schemas,
                nodeResolvers = emptyMap(),
                fieldResolvers = mapOf(
                    itemField to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null },
                    forField to fieldResolverOf(fragment(schemas, "fragment Input on Child { parent { fieldInput } }", forField)) { _, _ -> 1 },
                    forType to fieldResolverOf(fragment(schemas, "fragment Input on Child { parent { typeInput } }", forType)) { _, _ -> 1 },
                ),
                fieldCheckers = mapOf(field to fieldChecker),
                typeCheckers = mapOf(item to typeChecker),
                variableProviders = emptyMap(),
                selectionForestFactory = selectionForestFactory,
            )

        val worldFactory = SelectionForestFactory()
        val adopted = registry(fieldChecker, typeChecker, worldFactory)
        val worldFieldChecker = requireNotNull(adopted.fieldChecker(field))
        val worldTypeChecker = requireNotNull(adopted.typeChecker(item))
        assertSame(worldFactory, Assumptions.of(schema, adopted).selectionForestFactory)
        assertSame(worldFactory, worldFieldChecker.selectionForestFactory)
        assertSame(worldFactory, worldTypeChecker.selectionForestFactory)

        // Each checker reaches a resolver that reads a different field of the Box through its parent.
        for ((checker, expected) in listOf(worldFieldChecker to "fieldInput", worldTypeChecker to "typeInput")) {
            val demand = adopted.checkerParentDemand(checker).objectParentDemand.summary
            val boxDemand = demand.uncheckedDemand.single()
            assertEquals("box", boxDemand.key.field.name)
            assertEquals(expected, boxDemand.subselections.single().key.field.name)
            assertTrue(demand.checkedDemand.isEmpty())
        }
        for (supplied in listOf(fieldChecker, typeChecker)) {
            val failure = assertFailsWith<IllegalArgumentException> { adopted.checkerParentDemand(supplied) }
            assertTrue(failure.message.orEmpty().contains("returned by this registry"))
        }

        val preserved = registry(worldFieldChecker, worldTypeChecker, worldFactory)
        assertSame(worldFieldChecker, preserved.fieldChecker(field))
        assertSame(worldTypeChecker, preserved.typeChecker(item))
    }

    @Test
    fun `rejects resolver coordinates from another schema`() {
        val schemas = schemas("type Query { value: String }")
        val foreignSchema = schemas("type Query { value: String }").loweredSchema

        val failure =
            assertFailsWith<IllegalArgumentException> {
                resolverRegistryOf(
                    schema = schemas,
                    nodeResolvers = emptyMap(),
                    fieldResolvers =
                        mapOf(
                            foreignSchema.requireObjectField("Query", "value") to fieldResolverOf(foreignSchema.emptyFragmentOf("Query")) { _, _ -> "value" },
                        ),
                    variableProviders = emptyMap(),
                )
            }

        assertTrue(failure.message.orEmpty().contains("not the canonical field-resolver field"))
    }

    @Test
    fun `rejects cyclic required selections during registry construction`() {
        val schemas = schemas("type Query { a: Int b: Int }")
        val a = schemas.loweredSchema.requireObjectField("Query", "a")
        val b = schemas.loweredSchema.requireObjectField("Query", "b")

        val failure =
            assertFailsWith<IllegalArgumentException> {
                resolverRegistryOf(
                    schema = schemas,
                    nodeResolvers = emptyMap(),
                    fieldResolvers =
                        mapOf(
                            a to fieldResolverOf(fragment(schemas, "fragment A on Query { b }", a)) { _, _ -> 1 },
                            b to fieldResolverOf(fragment(schemas, "fragment B on Query { a }", b)) { _, _ -> 2 },
                        ),
                    variableProviders = emptyMap(),
                )
            }

        assertTrue(failure.message.orEmpty().contains("demand cycle"))
    }

    @Test
    fun `rejects potential field checker cycles in both fragment roots even under static exclusion`() {
        val schemas = schemas("type Query { checked: Int dependency: Int }")
        val schema = schemas.loweredSchema
        val checked = schema.requireObjectField("Query", "checked")
        val dependency = schema.requireObjectField("Query", "dependency")
        val empty = schema.emptyFragmentOf("Query")
        for (root in ProviderFragment.entries) {
            for (guard in listOf("", " @skip(if: true)")) {
                val inputs = fragment(schemas, "fragment Input on Query { dependency$guard }", checked).materializeSelections
                val checker = FieldCheckerResolver.of(
                    checked,
                    schema.requireQueryTypeDef(),
                    fragmentTemplates = mapOf(
                        "input" to ResolverFragmentTemplates(
                            objectFragmentTemplate = if (root == ProviderFragment.OBJECT) inputs else materializeSelectionForestOf(),
                            queryFragmentTemplate = if (root == ProviderFragment.QUERY) inputs else materializeSelectionForestOf(),
                        ),
                    ),
                ) { _, _, _ -> CheckerResult.Success }

                val failure = assertFailsWith<IllegalArgumentException>("root=$root guard=$guard") {
                    resolverRegistryOf(
                        schema = schemas,
                        nodeResolvers = emptyMap(),
                        fieldResolvers = mapOf(
                            checked to fieldResolverOf(empty) { _, _ -> 1 },
                            dependency to fieldResolverOf(fragment(schemas, "fragment Input on Query { checked }", dependency)) { _, _ -> 2 },
                        ),
                        fieldCheckers = mapOf(checked to checker),
                        variableProviders = emptyMap(),
                    )
                }
                assertTrue(failure.message.orEmpty().contains("demand cycle"))
            }
        }
    }

    @Test
    fun `rejects a type checker Query dependency cycle through an abstract return type`() {
        val schemas = schemas(
            "type Query { item: Item dependency: Int } interface Item { value: Int } type Leaf implements Item { value: Int }",
        )
        val schema = schemas.loweredSchema
        val item = schema.requireObjectField("Query", "item")
        val dependency = schema.requireObjectField("Query", "dependency")
        val leaf = schema.requireType("Leaf") as ViaductSchema.Object
        val checker = TypeCheckerResolver.of(
            leaf,
            schema.requireQueryTypeDef(),
            fragmentTemplates = mapOf(
                "input" to ResolverFragmentTemplates(
                    objectFragmentTemplate = materializeSelectionForestOf(),
                    queryFragmentTemplate = fragment(schemas, "fragment Input on Query { dependency }", dependency).materializeSelections,
                ),
            ),
        ) { _, _ -> CheckerResult.Success }
        val failure = assertFailsWith<IllegalArgumentException> {
            resolverRegistryOf(
                schema = schemas,
                nodeResolvers = emptyMap(),
                fieldResolvers = mapOf(
                    item to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null },
                    dependency to fieldResolverOf(fragment(schemas, "fragment Input on Query { item { value } }", dependency)) { _, _ -> 1 },
                ),
                typeCheckers = mapOf(leaf to checker),
                variableProviders = emptyMap(),
            )
        }
        assertTrue(failure.message.orEmpty().contains("demand cycle"))
        assertTrue(failure.message.orEmpty().contains("type-checker:Leaf"))
    }

    @Test
    fun `checker raw self reads and mutually raw checker inputs are not dependency cycles`() {
        val schemas = schemas("type Query { first: Int second: Int }")
        val schema = schemas.loweredSchema
        val fields = listOf("first", "second").map { schema.requireObjectField("Query", it) }
        val registry = resolverRegistryOf(
            schema = schemas,
            nodeResolvers = emptyMap(),
            fieldResolvers = fields.associateWith { fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 1 } },
            fieldCheckers = fields.associateWith { field ->
                FieldCheckerResolver.of(
                    field,
                    schema.requireQueryTypeDef(),
                    fragmentTemplates = mapOf(
                        "input" to ResolverFragmentTemplates(
                            objectFragmentTemplate = fragment(schemas, "fragment Input on Query { first second }", field).materializeSelections,
                            queryFragmentTemplate = materializeSelectionForestOf(),
                        ),
                    ),
                ) { _, _, _ -> CheckerResult.Success }
            },
            variableProviders = emptyMap(),
        )
        fields.forEach { assertTrue(registry.fieldChecker(it) != null) }
    }

    @Test
    fun `recursive schema and raw type checker reads are allowed`() {
        val schemas = schemas("type Query { node: Item } type Item { next: Item value: Int }")
        val schema = schemas.loweredSchema
        val node = schema.requireObjectField("Query", "node")
        val item = schema.requireType("Item") as ViaductSchema.Object
        val selectionForestFactory = SelectionForestFactory()
        val checker = TypeCheckerResolver.of(
            item,
            schema.requireQueryTypeDef(),
            selectionForestFactory = selectionForestFactory,
            fragmentTemplates = mapOf(
                "input" to ResolverFragmentTemplates(
                    objectFragmentTemplate = fragment(schemas, "fragment Input on Item { next { value } }", node).materializeSelections,
                    queryFragmentTemplate = materializeSelectionForestOf(),
                ),
            ),
        ) { _, _ -> CheckerResult.Success }
        val registry = resolverRegistryOf(
            schema = schemas,
            nodeResolvers = emptyMap(),
            fieldResolvers = mapOf(node to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> null }),
            typeCheckers = mapOf(item to checker),
            variableProviders = emptyMap(),
            selectionForestFactory = selectionForestFactory,
        )
        assertSame(checker, registry.typeChecker(item))
    }

    private fun erroneousSelections(
        schema: ViaductSchema,
        nested: Boolean,
    ): MaterializeSelectionForest {
        val field = schema.requireObjectField(if (nested) "Box" else "Query", "dependency")
        val error =
            materializeSelectionForestOf(
                MaterializeSelection.of(
                    responseKey = "dependency",
                    key = ObjectEngineResult.GroundKey.of(field, Arguments.Error),
                    possibleTypes = setOf(field.containingDef),
                    subselections = materializeSelectionForestOf(),
                    inclusionCondition = if (nested) InclusionCondition.Never else InclusionCondition.Always,
                ),
            )
        if (!nested) return error
        val box = schema.requireObjectField("Query", "box")
        return materializeSelectionForestOf(
            MaterializeSelection.of(
                responseKey = "box",
                key = ObjectEngineResult.GroundKey.of(box, emptyMap()),
                possibleTypes = setOf(box.containingDef),
                subselections = error,
            ),
        )
    }

    private fun schemas(sdl: String): ViaductAndGJSchema =
        ViaductAndGJSchema.fromGraphQLSchema(
            UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl)),
        )

    private fun fragment(
        schemas: ViaductAndGJSchema,
        source: String,
        owner: ViaductSchema.ObjectField,
    ): Fragment {
        val (type, selections) =
            schemas.materializeSelectionsFrom(
                source = source,
                variableField = owner,
                preserveSourceResponseKeys = true,
            )
        return Fragment.of(type, selections, SelectionForestFactory())
    }
}
