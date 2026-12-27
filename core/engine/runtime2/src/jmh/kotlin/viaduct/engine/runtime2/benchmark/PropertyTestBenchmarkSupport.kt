@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.benchmark

import jdk.jfr.Category
import jdk.jfr.Event
import jdk.jfr.Label
import jdk.jfr.Name
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.infra.Blackhole
import viaduct.engine.runtime2.arbitrary.BoundedRecorder
import viaduct.engine.runtime2.arbitrary.FieldCoordinate
import viaduct.engine.runtime2.arbitrary.ResolutionOccurrenceWitness
import viaduct.engine.runtime2.arbitrary.ResolverOccurrenceApplicationRecord
import viaduct.engine.runtime2.arbitrary.ResolverTestCase
import viaduct.engine.runtime2.arbitrary.SometimesPassiveFieldWeight
import viaduct.engine.runtime2.contract.registeredResolverOccurrenceApplicationIdentityCounts
import viaduct.engine.runtime2.contract.registeredResolverOccurrenceApplicationIdentityCountsFor
import viaduct.engine.runtime2.contract.validateFromFieldVariableBindings
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.correctresolution.ValidatedResolution
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.testing.objectOf
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.instantiateVariableBindings
import viaduct.engine.runtime2.resolvers.instantiateVariableBindings

internal const val DEFAULT_PROPERTY_TEST_LOOP_COUNT = 1

private val PROPERTY_TEST_SUITE = ResolverTestSuiteDefinition.PROPERTY_TEST_BENCHMARK

// Guards against generator or registry changes silently swapping the measured workload.
internal const val PROPERTY_TEST_RESOLVER_APPLICATIONS = 245_810

@Name("viaduct.runtime2.PropertyTestPhase")
@Label("Property Test Phase")
@Category("Runtime2")
private class PropertyTestPhaseEvent : Event() {
    @Label("Phase")
    lateinit var phase: String
}

/**
 * Replays every case of the stored property-test benchmark suite through the same measured body as the broad campaign.
 */
internal class PropertyTestBenchmarkSupport(
    private val subject: ResolverBenchmarkSubject,
) {
    private val cases = mutableListOf<Pair<TestWorld, ResolverTestCase>>()

    // Skipped sometimes-passive resolvers can keep unbound fragment variables, so only observed occurrences are reconstructed, as in the broad campaign.
    private val sometimesPassive = PROPERTY_TEST_SUITE.config[SometimesPassiveFieldWeight] > 0.0

    fun prepareTrial() {
        cases.clear()
        runBlocking {
            ResolverTestSuite.load(PROPERTY_TEST_SUITE).replay { world, case -> cases += world to case }
        }
    }

    fun propertyTest(
        loopCount: Int,
        blackhole: Blackhole,
        profilePhases: Boolean = false,
    ): Int =
        runBlocking {
            require(loopCount > 0) {
                "Property-test benchmark loop count must be positive"
            }
            check(cases.isNotEmpty()) {
                "Property-test benchmark trial was not prepared"
            }
            repeat(loopCount) {
                var resolverApplications = 0
                cases.forEach { (testWorld, testCase) ->
                    resolverApplications += propertyCase(testWorld, testCase, blackhole, profilePhases)
                }
                check(resolverApplications == PROPERTY_TEST_RESOLVER_APPLICATIONS) {
                    "Expected $PROPERTY_TEST_RESOLVER_APPLICATIONS resolver applications across ${cases.size} ${PROPERTY_TEST_SUITE.id} cases, " +
                        "observed $resolverApplications"
                }
            }
            loopCount
        }

    private suspend fun propertyCase(
        testWorld: TestWorld,
        testCase: ResolverTestCase,
        blackhole: Blackhole,
        profilePhases: Boolean,
    ): Int {
        val request = profilePhase(profilePhases, "request preparation") { prepareRequest(testWorld, testCase) }
        val resolved = resolve(request, testCase, profilePhases)
        profilePhase(profilePhases, "correctResolution") { checkCorrectResolution(request, resolved) }
        profilePhase(profilePhases, "application identity oracle") { checkApplicationIdentities(resolved) }
        profilePhase(profilePhases, "from-field variable binding oracle") { checkFromFieldVariableBindings(resolved) }
        blackhole.consume(resolved.result)
        return resolved.applications
    }

    private fun prepareRequest(
        testWorld: TestWorld,
        testCase: ResolverTestCase,
    ): PreparedRequest = PreparedRequest(testWorld.newAssumptions(), testWorld.schemas.fragmentFrom(testCase.query.source))

    private suspend fun resolve(
        request: PreparedRequest,
        testCase: ResolverTestCase,
        profilePhases: Boolean,
    ): ResolvedCase {
        val observer = OccurrenceRecordingObserver(testCase.registry.resolutionObserver())
        val operation = SharedOperationContext.create(request.world, resolutionObserver = observer)
        testCase.registry.clearResolutionWitness()
        val result =
            profilePhase(profilePhases, "Resolution") {
                subject.resolve(
                    operation = operation,
                    root = request.world.objectOf("Query"),
                    selections = request.fragment.subselections,
                )
            }
        val (applications, occurrenceWitness) =
            profilePhase(profilePhases, "witness snapshot") {
                testCase.registry.resolutionWitness().applications.size to observer.occurrenceWitness()
            }
        check(applications == occurrenceWitness.applications.size) {
            "${testCase.testCaseId}: occurrence instrumentation saw ${occurrenceWitness.applications.size} of $applications applications"
        }
        return ResolvedCase(testCase.testCaseId, operation, result, occurrenceWitness, applications)
    }

    private fun checkCorrectResolution(
        request: PreparedRequest,
        resolved: ResolvedCase,
    ) {
        val selections =
            request.fragment.subselections
                .merge(request.world.schema.requireQueryTypeDef())
                .instantiateVariableBindings(resolved.operation)
        checkNotNull(ValidatedResolution.create(resolved.result, resolved.operation, selections)) {
            "${resolved.testCaseId}: correctResolution rejected the result"
        }
    }

    private fun checkApplicationIdentities(resolved: ResolvedCase) {
        val expected =
            if (sometimesPassive) {
                resolved.result.registeredResolverOccurrenceApplicationIdentityCountsFor(resolved.operation, resolved.observedOccurrences)
            } else {
                resolved.result.registeredResolverOccurrenceApplicationIdentityCounts(resolved.operation)
            }
        check(expected == resolved.occurrenceWitness.applicationIdentityCounts()) {
            "${resolved.testCaseId}: reconstructed resolver application identities differ from the observed ones"
        }
    }

    private fun checkFromFieldVariableBindings(resolved: ResolvedCase) {
        resolved.result.validateFromFieldVariableBindings(resolved.operation, resolved.observedOccurrences)
    }

    private inline fun <T> profilePhase(
        enabled: Boolean,
        phase: String,
        block: () -> T,
    ): T {
        if (!enabled) return block()
        val event = PropertyTestPhaseEvent().apply { this.phase = phase }
        event.begin()
        return try {
            block()
        } finally {
            event.end()
            event.commit()
        }
    }
}

private class PreparedRequest(
    val world: Assumptions,
    val fragment: Fragment,
)

private class ResolvedCase(
    val testCaseId: String?,
    val operation: SharedOperationContext<*>,
    val result: ObjectEngineResult,
    val occurrenceWitness: ResolutionOccurrenceWitness,
    val applications: Int,
) {
    val observedOccurrences: Set<ResolverOccurrenceId> = occurrenceWitness.applications.mapTo(mutableSetOf()) { application -> application.resolverOccurrenceId }
}

/** Feeds the registry's resolution witness and records each application with its occurrence for the identity oracle. */
private class OccurrenceRecordingObserver(
    private val witnessObserver: CorrectnessResolverObserver,
) : CorrectnessResolverObserver() {
    private val occurrenceLog = BoundedRecorder<ResolverOccurrenceApplicationRecord>()

    override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
        super.onResolverInvocation(observation)
        witnessObserver.onResolverInvocation(observation)
        occurrenceLog.record(
            ResolverOccurrenceApplicationRecord.capture(
                resolverOccurrenceId = observation.resolverOccurrenceId,
                occurrencePath = observation.occurrencePath,
                field = FieldCoordinate(observation.field.containingDef.name, observation.field.name),
                arguments = observation.arguments,
                input = observation.input,
            ),
        )
    }

    fun occurrenceWitness(): ResolutionOccurrenceWitness = ResolutionOccurrenceWitness(occurrenceLog.snapshot())
}
