package viaduct.engine.runtime2.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.correctresolution.correctResolution
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.objectOf
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.instantiateVariableBindings
import viaduct.engine.runtime2.resolvers.instantiateVariableBindings
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema

interface LateObjectPathDemandResolverContract : ResolverContract {
    @Test
    fun `disjoint successor demand is closed before one selective producer application`() {
        var fooApplications = 0
        var fooDemandFields: Set<String>? = null
        val invocationObserver = object : CorrectnessResolverObserver() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (
                    field.containingDef.name == "Query" &&
                    field.name == "foo" &&
                    demand != null
                ) {
                    fooApplications += 1
                    fooDemandFields =
                        demand
                            .merge(field.type.baseTypeDef as ViaductSchema.Object)
                            .groundKeys()
                            .mapTo(linkedSetOf()) { groundKey ->
                                groundKey.field.name
                            }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      foo: Foo! @resolver(isSelective: true, script: "{'z': 2, 'w': 3}")
                    }

                    type Foo {
                      x: Int!
                        @resolver(of: "z", script: "(objectValue.z == null ? 0 : objectValue.z) + (objectValue.z == null ? 0 : objectValue.z) + (objectValue.z == null ? 0 : objectValue.z) + (objectValue.z == null ? 0 : objectValue.z) + (objectValue.z == null ? 0 : objectValue.z)")
                      y: Int!
                        @resolver(of: "w", script: "(objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w) + (objectValue.w == null ? 0 : objectValue.w)")
                      z: Int!
                      w: Int!
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val fooKey = world.schema.contractKey("Query", "foo")
        val xKey = world.schema.contractKey("Foo", "x")
        val yKey = world.schema.contractKey("Foo", "y")
        val selections =
            testWorld.schemas.operationSelectionsFrom(
                "query { foo { x y } }",
            )

        val resolution =
            resolveAndValidateObserved(world, world.objectOf("Query"), selections, resolutionObserver = invocationObserver)
        val resolved = resolution.result
        val foo = resolved.getCell(fooKey).get() as ObjectEngineResult

        assertEquals(10, foo.getCell(xKey).get())
        assertEquals(21, foo.getCell(yKey).get())
        assertEquals(1, fooApplications)
        assertEquals(setOf("x", "y", "z", "w"), fooDemandFields)
        assertTrue(
            resolved.correctResolution(
                resolution.operation,
                selections
                    .merge(world.schema.requireQueryTypeDef())
                    .instantiateVariableBindings(resolution.operation),
            ),
        )
    }

    @Test
    fun `open resolver template closes demand before an argumentless descendant launches`() {
        var nodeApplications = 0
        var nodeDemandFields: Set<String>? = null
        val invocationObserver = object : ResolverApplicationArguments() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (
                    field.containingDef.name == "Mid" &&
                    field.name == "node" &&
                    demand != null
                ) {
                    nodeApplications += 1
                    nodeDemandFields =
                        demand
                            .merge(field.type.baseTypeDef as ViaductSchema.Object)
                            .groundKeys()
                            .mapTo(linkedSetOf()) { groundKey ->
                                groundKey.field.name
                            }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      trigger: Int!
                        @resolver(
                          of: "late(arg: ${'$'}value) seed { node { first } }"
                          pathVars: [{name: "value", path: ["seed", "node", "first"]}]
                          script: "(objectValue.late == null ? 0 : objectValue.late)"
                        )
                      late(arg: Int!): Int!
                        @resolver(
                          of: "seed { node { second } }"
                          script: "(objectValue.seed == null ? 0 : objectValue.seed.node == null ? 0 : objectValue.seed.node.second == null ? 0 : objectValue.seed.node.second)"
                        )
                      seed: Mid! @resolver(script: "{:}")
                    }

                    type Mid {
                      node: Leaf! @resolver(script: "{'first': 1, 'second': 2}")
                    }

                    type Leaf {
                      first: Int!
                      second: Int!
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val triggerKey = world.schema.contractKey("Query", "trigger")

        val resolved = resolveAndValidate(testWorld, "query { trigger }", resolutionObserver = invocationObserver)

        assertEquals(2, resolved.getCell(triggerKey).get())
        assertEquals(1, nodeApplications)
        assertEquals(setOf("first", "second"), nodeDemandFields)
        invocationObserver.assertArguments(
            world.schema.requireObjectField("Query", "late"),
            mapOf("arg" to 1),
        )
    }

    @Test
    fun `open resolver template retains output demand through nested resolver inputs`() {
        var nodeApplications = 0
        var nodeDemandFields: Set<String>? = null
        val invocationObserver = object : CorrectnessResolverObserver() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (
                    field.containingDef.name == "Passive" &&
                    field.name == "node" &&
                    demand != null
                ) {
                    nodeApplications += 1
                    nodeDemandFields =
                        demand
                            .merge(field.type.baseTypeDef as ViaductSchema.Object)
                            .groundKeys()
                            .mapTo(linkedSetOf()) { groundKey ->
                                groundKey.field.name
                            }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "root { middle { passive { node { shallow } } } } source root { late(value: ${'$'}value) }"
                          pathVars: [{name: "value", path: ["source"]}]
                          script: "(objectValue.root == null ? 0 : objectValue.root.late == null ? 0 : objectValue.root.late)"
                        )
                      source: Int!
                        @resolver(of: "delay", script: "(objectValue.delay == null ? 0 : objectValue.delay)")
                      delay: Int! @resolver(script: "1")
                      root: Root!
                        @resolver(script: "{'middle': {'passive': {:}}}")
                    }

                    type Root {
                      middle: Middle!
                      late(value: Int!): Int!
                        @resolver(
                          of: "middle { intermediate }"
                          script: "(objectValue.middle == null ? 0 : objectValue.middle.intermediate == null ? 0 : objectValue.middle.intermediate)"
                        )
                    }

                    type Middle {
                      passive: Passive!
                      intermediate: Int!
                        @resolver(
                          of: "passive { node { deep } }"
                          script: "(objectValue.passive == null ? 0 : objectValue.passive.node == null ? 0 : objectValue.passive.node.deep == null ? 0 : objectValue.passive.node.deep)"
                        )
                    }

                    type Passive {
                      node: Leaf!
                        @resolver(script: "{'shallow': 1, 'deep': 2}")
                    }

                    type Leaf {
                      shallow: Int!
                      deep: Int!
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey = world.schema.contractKey("Query", "result")

        val resolved = resolveAndValidate(testWorld, "query { result }", resolutionObserver = invocationObserver)

        assertEquals(2, resolved.getCell(resultKey).get())
        assertEquals(1, nodeApplications)
        assertEquals(setOf("shallow", "deep"), nodeDemandFields)
    }

    @Test
    fun `future variable boundary selects its passive predecessors`() {
        var parentApplications = 0
        var parentDemandFields: Set<String>? = null
        val invocationObserver = object : ResolverApplicationArguments() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (
                    field.containingDef.name == "Query" &&
                    field.name == "parent" &&
                    demand != null
                ) {
                    parentApplications += 1
                    parentDemandFields =
                        linkedSetOf<String>().also { fields ->
                            demand
                                .merge(field.type.baseTypeDef as ViaductSchema.Object)
                                .forEach { selection ->
                                    fields += selection.key.field.name
                                }
                        }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      late: Int!
                        @resolver(
                          of: "provider parent { computed(value: ${'$'}value) }"
                          pathVars: [{name: "value", path: ["provider"]}]
                          script: "(objectValue.parent == null ? 0 : objectValue.parent.computed == null ? 0 : objectValue.parent.computed)"
                        )
                      provider: Int! @resolver(script: "7")
                      parent: Payload! @resolver(script: "{'source': 7}")
                    }

                    type Payload {
                      source: Int!
                      computed(value: Int!): Int!
                        @resolver(of: "source", script: "(objectValue.source == null ? 0 : objectValue.source)")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val lateKey = world.schema.contractKey("Query", "late")

        val resolved = resolveAndValidate(testWorld, "query { late }", resolutionObserver = invocationObserver)

        assertEquals(7, resolved.getCell(lateKey).get())
        assertEquals(1, parentApplications)
        assertEquals(setOf("source"), parentDemandFields)
        invocationObserver.assertArguments(
            world.schema.requireObjectField("Payload", "computed"),
            mapOf("value" to 7),
        )
    }

    @Test
    fun `late variable selection crosses a passive object field`() {
        var holderApplications = 0
        var computedApplications = 0
        val invocationObserver = object : CorrectnessResolverObserver() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (demand != null) {
                    when (field.containingDef.name to field.name) {
                        "Query" to "holder" -> holderApplications += 1
                        "Nested" to "computed" -> computedApplications += 1
                    }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "provider holder { nested { computed(value: ${'$'}value) } }"
                          pathVars: [{name: "value", path: ["provider"]}]
                          script: "(objectValue.holder == null ? 0 : objectValue.holder.nested == null ? 0 : objectValue.holder.nested.computed == null ? 0 : objectValue.holder.nested.computed)"
                        )
                      provider: Int! @resolver(script: "7")
                      holder: Holder! @resolver(script: "{'nested': {:}}")
                    }

                    type Holder {
                      nested: Nested!
                    }

                    type Nested {
                      computed(value: Int!): Int!
                        @resolver(script: "value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey = world.schema.contractKey("Query", "result")

        val resolved = resolveAndValidate(testWorld, "query { result }", resolutionObserver = invocationObserver)

        assertEquals(7, resolved.getCell(resultKey).get())
        assertEquals(1, holderApplications)
        assertEquals(1, computedApplications)
    }

    @Test
    fun `late equal child calls retain their symbolic identities`() {
        var parentApplications = 0
        var childApplications = 0
        val invocationObserver = object : CorrectnessResolverObserver() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val demand = observation.suppliedDemand
                if (demand != null) {
                    when (field.containingDef.name to field.name) {
                        "Query" to "parent" -> parentApplications += 1
                        "Parent" to "child" -> childApplications += 1
                    }
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      early: Int!
                        @resolver(
                          of: "parent { child(value: 1) }"
                          script: "(objectValue.parent == null ? 0 : objectValue.parent.child == null ? 0 : objectValue.parent.child)"
                        )
                      outer: Int!
                        @resolver(
                          of: "source parent { child(value: ${'$'}value) }"
                          pathVars: [{name: "value", path: ["source"]}]
                          script: "(objectValue.parent == null ? 0 : objectValue.parent.child == null ? 0 : objectValue.parent.child)"
                        )
                      source: Int!
                        @resolver(of: "delay", script: "(objectValue.delay == null ? 0 : objectValue.delay)")
                      delay: Int! @resolver(script: "1")
                      parent: Parent! @resolver(script: "{:}")
                    }

                    type Parent {
                      child(value: Int!): Int!
                        @resolver(script: "value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val outerKey = world.schema.contractKey("Query", "outer")
        val parentKey = world.schema.contractKey("Query", "parent")

        val resolved = resolveAndValidate(testWorld, "query { early outer }", resolutionObserver = invocationObserver)
        val parent = resolved.getCell(parentKey).get() as ObjectEngineResult

        assertEquals(1, resolved.getCell(outerKey).get())
        assertEquals(1, parentApplications)
        assertEquals(2, childApplications)
        assertEquals(
            2,
            parent.keys.count { groundKey -> groundKey.field.name == "child" },
        )
    }
}
