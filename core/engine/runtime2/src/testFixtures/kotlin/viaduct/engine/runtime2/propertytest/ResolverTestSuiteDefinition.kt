package viaduct.engine.runtime2.propertytest

import viaduct.engine.runtime2.arbitrary.Config
import viaduct.engine.runtime2.arbitrary.DuplicateSelectionWeight
import viaduct.engine.runtime2.arbitrary.ErrorValueWeight
import viaduct.engine.runtime2.arbitrary.ExplicitFieldResolverWeight
import viaduct.engine.runtime2.arbitrary.FieldArgumentCount
import viaduct.engine.runtime2.arbitrary.FieldArgumentWeight
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratedTypeCheckerMode
import viaduct.engine.runtime2.arbitrary.ImplementationArgumentDefaultWeight
import viaduct.engine.runtime2.arbitrary.InputListTypeWeight
import viaduct.engine.runtime2.arbitrary.InputObjectCount
import viaduct.engine.runtime2.arbitrary.InputObjectTypeWeight
import viaduct.engine.runtime2.arbitrary.ListTypeWeight
import viaduct.engine.runtime2.arbitrary.ListValueSize
import viaduct.engine.runtime2.arbitrary.MaxInputTypeDepth
import viaduct.engine.runtime2.arbitrary.MaxSelectionDepth
import viaduct.engine.runtime2.arbitrary.MinimumSelectionDepth
import viaduct.engine.runtime2.arbitrary.NestedQueryFieldCount
import viaduct.engine.runtime2.arbitrary.NodeObjectWeight
import viaduct.engine.runtime2.arbitrary.NodeResolversEnabled
import viaduct.engine.runtime2.arbitrary.NullValueWeight
import viaduct.engine.runtime2.arbitrary.NullableTypeWeight
import viaduct.engine.runtime2.arbitrary.ObjectFieldCount
import viaduct.engine.runtime2.arbitrary.ParentFieldsEnabled
import viaduct.engine.runtime2.arbitrary.QueryFieldCount
import viaduct.engine.runtime2.arbitrary.QueryFragmentsEnabled
import viaduct.engine.runtime2.arbitrary.QueryScalarFieldWeight
import viaduct.engine.runtime2.arbitrary.RecursiveOutputEdgesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverArgumentErrorWeight
import viaduct.engine.runtime2.arbitrary.ResolverFragmentArgumentFieldWeight
import viaduct.engine.runtime2.arbitrary.ResolverFragmentDepth
import viaduct.engine.runtime2.arbitrary.ResolverFragmentWeight
import viaduct.engine.runtime2.arbitrary.ResolverFragmentsEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromArgumentNestedPathWeight
import viaduct.engine.runtime2.arbitrary.ResolverFromArgumentVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromFieldProviderArgumentVariableWeight
import viaduct.engine.runtime2.arbitrary.ResolverFromObjectFieldVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromProviderVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromQueryFieldVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverNestedProviderPathWeight
import viaduct.engine.runtime2.arbitrary.ResolverQueryFragmentValuesAffectOutput
import viaduct.engine.runtime2.arbitrary.ResolverQueryFragmentWeight
import viaduct.engine.runtime2.arbitrary.ResolverQueryFragmentsEnabled
import viaduct.engine.runtime2.arbitrary.ResolverVariableCount
import viaduct.engine.runtime2.arbitrary.ResolverVariableSingletonCoercionEnabled
import viaduct.engine.runtime2.arbitrary.ResolverVariableWeight
import viaduct.engine.runtime2.arbitrary.ResolverVariablesEnabled
import viaduct.engine.runtime2.arbitrary.RootFieldReferenceWeight
import viaduct.engine.runtime2.arbitrary.RootFieldReferencesEnabled
import viaduct.engine.runtime2.arbitrary.RootQueryFieldCount
import viaduct.engine.runtime2.arbitrary.SchemaObjectCount
import viaduct.engine.runtime2.arbitrary.SelectiveNodeResolversEnabled
import viaduct.engine.runtime2.arbitrary.SometimesPassiveFieldWeight
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.arbitrary.parseResolverTestSize
import viaduct.engine.runtime2.arbitrary.resolverBenchmarkFullConfig
import viaduct.engine.runtime2.resolution.ResolutionBroadStressCampaign
import viaduct.engine.runtime2.resolution.ResolutionBroadStressCampaignRun
import viaduct.engine.runtime2.resolution.ResolutionBroadStressProfile
import viaduct.engine.runtime2.resolution.parentFocusedConfig
import viaduct.engine.runtime2.resolution.rootFieldReferenceFocusedConfig

private val D0_SWEEP_COMBINED_SETTINGS =
    Config.default +
        (QueryFieldCount to 1..15) +
        (ObjectFieldCount to 1..16) +
        (NestedQueryFieldCount to 1..7) +
        (SometimesPassiveFieldWeight to 0.25)

private val D0_SWEEP_OBJECT_24_SETTINGS =
    D0_SWEEP_COMBINED_SETTINGS + (ObjectFieldCount to 1..24)

/**
 * A stored suite and the inputs for its live exploration and its next generation; its archive records what each stored batch was generated from.
 * The keys [config] sets must match the suite's latest generation, while keys left at their defaults and generator internals may change freely.
 * [profile] is the replay profile name, shared by suites that differ only in a family's configuration.
 * A nonempty [retainedBatches] names the pool positions, of all [counts] generated batches, that materializing keeps; coverage selection chooses them.
 * Selection also requires every pool attribute starting with one of [selectionAttributePrefixes]; each requirement needs
 * [selectionMinimumCases] cases across [selectionMinimumBatches] batches, and each obligation combination the pool produces
 * needs [selectionMinimumCombinationCases] cases so one regenerated schema cannot drop it. Topping up a stored suite asks a
 * requirement no stored batch supports for only [selectionNewRequirementMinimumBatches] batches. That includes a requirement
 * whose supporting batches a drop removed, since the suite keeps no history to tell it from a new feature's.
 * [reselectedByDefault] is false for a pool too large to reselect in every test run; select it explicitly instead.
 */
enum class ResolverTestSuiteDefinition(
    val id: String,
    val config: Config,
    val seed: Long = 1L,
    val counts: TestCaseCount = GENERATED_PROFILE_COUNTS,
    val fieldCheckerMode: GeneratedFieldCheckerMode = GeneratedFieldCheckerMode.NONE,
    val typeCheckerMode: GeneratedTypeCheckerMode = GeneratedTypeCheckerMode.NONE,
    val profile: String = id,
    val variant: ResolverTestSuiteVariant = ResolverTestSuiteVariant.STANDARD,
    val retainedBatches: List<String> = emptyList(),
    val selectionAttributePrefixes: List<String> = emptyList(),
    val selectionMinimumCases: Int = 3,
    val selectionMinimumBatches: Int = 1,
    val selectionMinimumCombinationCases: Int = 1,
    val selectionNewRequirementMinimumBatches: Int = minOf(3, selectionMinimumBatches),
    val reselectedByDefault: Boolean = true,
) {
    EMPTY_OBJECT_FRAGMENT(
        id = "empty-object-fragment",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = EMPTY_OBJECT_FRAGMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (NodeResolversEnabled to false) +
                (ResolverFragmentsEnabled to false) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                (QueryFieldCount to 1..17),
    ),
    ROOT_FIELD_REFERENCE(
        id = "root-field-reference",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = ROOT_FIELD_REFERENCE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (NodeResolversEnabled to false) +
                (ResolverFragmentsEnabled to false) +
                (ResolverQueryFragmentsEnabled to false) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                (RootFieldReferencesEnabled to true) +
                (RootFieldReferenceWeight to 0.25) +
                (QueryFragmentsEnabled to false) +
                (NullValueWeight to 0.5) +
                D0_SWEEP_COMBINED_SETTINGS,
    ),
    SOMETIMES_PASSIVE(
        id = "sometimes-passive",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = SOMETIMES_PASSIVE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (FieldArgumentWeight to 0.0) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to false) +
                (ResolverFragmentsEnabled to false) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                (SometimesPassiveFieldWeight to 0.25) +
                (NestedQueryFieldCount to 1..7) +
                (ObjectFieldCount to 1..16) +
                (QueryFieldCount to 1..15),
    ),
    NODE(
        id = "node",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = NODE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (FieldArgumentWeight to 1.0) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to true) +
                (NodeObjectWeight to 0.35) +
                (ResolverFragmentsEnabled to false) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                (SometimesPassiveFieldWeight to 0.25) +
                (NestedQueryFieldCount to 1..7) +
                (ObjectFieldCount to 1..16) +
                (QueryFieldCount to 1..15),
    ),
    SELECTIVE_NODE(
        id = "selective-node",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = SELECTIVE_NODE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (FieldArgumentWeight to 1.0) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to true) +
                (SelectiveNodeResolversEnabled to true) +
                (NodeObjectWeight to 0.35) +
                (ResolverFragmentsEnabled to false) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                (SometimesPassiveFieldWeight to 0.25) +
                (NestedQueryFieldCount to 1..7) +
                (ObjectFieldCount to 1..16) +
                (QueryFieldCount to 1..15),
    ),
    OBJECT_FRAGMENT(
        id = "object-fragment",
        counts = SELECTION_POOL_COUNTS,
        retainedBatches = OBJECT_FRAGMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("object_fragment:", "object_fragment_depth:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (SchemaObjectCount to 3..4) +
                (ObjectFieldCount to 3..4) +
                (FieldArgumentWeight to 1.0) +
                (InputListTypeWeight to 0.0) +
                (InputObjectCount to 2..3) +
                (InputObjectTypeWeight to 0.6) +
                (MaxInputTypeDepth to 2) +
                (NullableTypeWeight to 1.0) +
                (ListTypeWeight to 0.4) +
                (ErrorValueWeight to 0.12) +
                (ExplicitFieldResolverWeight to 0.6) +
                (NodeResolversEnabled to false) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (ResolverFragmentDepth to 3) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverVariablesEnabled to false) +
                D0_SWEEP_OBJECT_24_SETTINGS,
    ),
    QUERY_FRAGMENT(
        id = "query-fragment",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = QUERY_FRAGMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = QUERY_FRAGMENT_CONFIG,
    ),
    RESOLUTION_QUERY_FRAGMENT(
        id = "resolution-query-fragment",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_QUERY_FRAGMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            QUERY_FRAGMENT_CONFIG +
                (ResolverVariablesEnabled to true) +
                (ResolverFromQueryFieldVariablesEnabled to true) +
                RESOLUTION_CONFIG_OVERRIDES,
        profile = "query-fragment",
    ),
    OBJECT_FRAGMENT_FROM_ARGUMENT(
        id = "object-fragment-from-argument",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = OBJECT_FRAGMENT_FROM_ARGUMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = FROM_ARGUMENT_CONFIG + D0_SWEEP_OBJECT_24_SETTINGS,
    ),
    RESOLUTION_OBJECT_FRAGMENT_FROM_ARGUMENT(
        id = "resolution-object-fragment-from-argument",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_OBJECT_FRAGMENT_FROM_ARGUMENT_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = FROM_ARGUMENT_CONFIG + RESOLUTION_CONFIG_OVERRIDES + D0_SWEEP_OBJECT_24_SETTINGS,
        profile = "object-fragment-from-argument",
    ),
    RESOLUTION_OBJECT_FRAGMENT_FROM_ARGUMENT_MUTATION_SENSITIVE(
        id = "resolution-object-fragment-from-argument-mutation-sensitive",
        config = FROM_ARGUMENT_CONFIG + RESOLUTION_CONFIG_OVERRIDES + D0_SWEEP_OBJECT_24_SETTINGS,
        retainedBatches = NESTED_ARGUMENT_PATH_RETAINED_BATCHES,
        profile = "object-fragment-from-argument-mutation-sensitive",
    ),
    RESOLUTION_OBJECT_FRAGMENT_FROM_OBJECT_FIELD(
        id = "resolution-object-fragment-from-object-field",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_OBJECT_FRAGMENT_FROM_OBJECT_FIELD_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (SchemaObjectCount to 4..6) +
                (ObjectFieldCount to 4..6) +
                (FieldArgumentWeight to 0.5) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to false) +
                (QueryFieldCount to 6..6) +
                (RootQueryFieldCount to 10..10) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverNestedProviderPathWeight to 1.0) +
                (ResolverFromFieldProviderArgumentVariableWeight to 1.0) +
                (ResolverVariableCount to 2..4) +
                (ResolverVariableWeight to 1.0) +
                (ResolverVariablesEnabled to true) +
                RESOLUTION_CONFIG_OVERRIDES,
        profile = "object-fragment-from-object-field",
    ),
    RESOLUTION_FROM_PROVIDER(
        id = "resolution-from-provider",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FROM_PROVIDER_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (SchemaObjectCount to 4..6) +
                (ObjectFieldCount to 4..6) +
                (FieldArgumentWeight to 1.0) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to false) +
                (QueryFieldCount to 6..6) +
                (RootQueryFieldCount to 10..10) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (ResolverFragmentArgumentFieldWeight to 1.0) +
                (ResolverFromArgumentVariablesEnabled to false) +
                (ResolverFromProviderVariablesEnabled to true) +
                (ResolverVariableCount to 2..4) +
                (ResolverVariableWeight to 1.0) +
                (ResolverVariablesEnabled to false) +
                RESOLUTION_CONFIG_OVERRIDES,
        profile = "from-provider",
    ),
    RESOLUTION_MIXED_VARIABLES(
        id = "resolution-mixed-variables",
        counts = SELECTION_POOL_COUNTS,
        retainedBatches = RESOLUTION_MIXED_VARIABLES_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (SchemaObjectCount to 3..4) +
                (ObjectFieldCount to 3..4) +
                (FieldArgumentWeight to 1.0) +
                (ExplicitFieldResolverWeight to 1.0) +
                (NodeResolversEnabled to false) +
                (QueryFieldCount to 4..4) +
                (RootQueryFieldCount to 10..10) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (ResolverFromArgumentVariablesEnabled to true) +
                (ResolverVariableWeight to 1.0) +
                (ResolverVariablesEnabled to true) +
                RESOLUTION_CONFIG_OVERRIDES,
        profile = "mixed-variables",
    ),
    FEATURE_INTERACTION(
        id = "feature-interaction",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = FEATURE_INTERACTION_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = FEATURE_INTERACTION_CONFIG + D0_SWEEP_OBJECT_24_SETTINGS,
    ),
    RESOLUTION_FEATURE_INTERACTION(
        id = "resolution-feature-interaction",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FEATURE_INTERACTION_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = FEATURE_INTERACTION_CONFIG + RESOLUTION_CONFIG_OVERRIDES + D0_SWEEP_OBJECT_24_SETTINGS,
        profile = "feature-interaction",
    ),
    RESOLVER23_FIELD_CHECKER_SUCCESS(
        id = "resolver23-field-checker-success",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_FIELD_CHECKER_SUCCESS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.SUCCESS,
    ),
    RESOLVER23_FIELD_CHECKER_DENIAL(
        id = "resolver23-field-checker-denial",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_FIELD_CHECKER_DENIAL_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.DENIAL,
    ),
    RESOLVER23_FIELD_CHECKER_MIXED(
        id = "resolver23-field-checker-mixed",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_FIELD_CHECKER_MIXED_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.MIXED,
    ),
    RESOLVER23_FIELD_CHECKER_PASSIVE(
        id = "resolver23-field-checker-passive",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_FIELD_CHECKER_PASSIVE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = passiveFieldCheckerConfig(runtime = false) + D0_SWEEP_OBJECT_24_SETTINGS,
        fieldCheckerMode = GeneratedFieldCheckerMode.SUCCESS,
    ),
    RESOLVER23_FIELD_CHECKER_ROOT_REFERENCE(
        id = "resolver23-field-checker-root-reference",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_FIELD_CHECKER_ROOT_REFERENCE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = rootReferenceFieldCheckerConfig(runtime = false) + D0_SWEEP_OBJECT_24_SETTINGS,
        fieldCheckerMode = GeneratedFieldCheckerMode.SUCCESS,
    ),
    RESOLVER23_TYPE_CHECKER_SUCCESS(
        id = "resolver23-type-checker-success",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_TYPE_CHECKER_SUCCESS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.SUCCESS,
    ),
    RESOLVER23_TYPE_CHECKER_DENIAL(
        id = "resolver23-type-checker-denial",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_TYPE_CHECKER_DENIAL_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.DENIAL,
    ),
    RESOLVER23_TYPE_CHECKER_MIXED(
        id = "resolver23-type-checker-mixed",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER23_TYPE_CHECKER_MIXED_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = false),
        fieldCheckerMode = GeneratedFieldCheckerMode.MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.MIXED,
    ),
    RESOLUTION_FIELD_CHECKER_SUCCESS(
        id = "resolution-field-checker-success",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FIELD_CHECKER_SUCCESS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_SUCCESS,
    ),
    RESOLUTION_FIELD_CHECKER_DENIAL(
        id = "resolution-field-checker-denial",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FIELD_CHECKER_DENIAL_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_DENIAL,
    ),
    RESOLUTION_FIELD_CHECKER_MIXED(
        id = "resolution-field-checker-mixed",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FIELD_CHECKER_MIXED_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = fieldCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_MIXED,
    ),
    RESOLUTION_FIELD_CHECKER_PASSIVE(
        id = "resolution-field-checker-passive",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FIELD_CHECKER_PASSIVE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = passiveFieldCheckerConfig(runtime = true) + D0_SWEEP_OBJECT_24_SETTINGS,
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_SUCCESS,
    ),
    RESOLUTION_FIELD_CHECKER_ROOT_REFERENCE(
        id = "resolution-field-checker-root-reference",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_FIELD_CHECKER_ROOT_REFERENCE_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 424242L,
        config = rootReferenceFieldCheckerConfig(runtime = true) + D0_SWEEP_COMBINED_SETTINGS,
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_SUCCESS,
    ),
    RESOLUTION_TYPE_CHECKER_SUCCESS(
        id = "resolution-type-checker-success",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_TYPE_CHECKER_SUCCESS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.RUNTIME_SUCCESS,
    ),
    RESOLUTION_TYPE_CHECKER_DENIAL(
        id = "resolution-type-checker-denial",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_TYPE_CHECKER_DENIAL_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.RUNTIME_DENIAL,
    ),
    RESOLUTION_TYPE_CHECKER_MIXED(
        id = "resolution-type-checker-mixed",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_TYPE_CHECKER_MIXED_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = typeCheckerConfig(runtime = true),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_MIXED,
        typeCheckerMode = GeneratedTypeCheckerMode.RUNTIME_MIXED,
    ),
    CONSTRUCTION_WITNESS(
        id = "construction-witness",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = CONSTRUCTION_WITNESS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 1L,
        config =
            Config.default +
                (SchemaObjectCount to 4..6) +
                (ObjectFieldCount to 1..24) +
                (FieldArgumentWeight to 0.8) +
                (ExplicitFieldResolverWeight to 0.8) +
                (DuplicateSelectionWeight to 0.8) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFromArgumentVariablesEnabled to true) +
                (ResolverVariableWeight to 1.0) +
                (NodeResolversEnabled to false) +
                D0_SWEEP_OBJECT_24_SETTINGS,
    ),
    LIST_PASSIVE_DEEPENING(
        id = "list-passive-deepening",
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = LIST_PASSIVE_DEEPENING_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        seed = 817_206L,
        config =
            Config.default +
                (SchemaObjectCount to 4..6) +
                (ObjectFieldCount to 4..6) +
                (FieldArgumentWeight to 0.0) +
                (ExplicitFieldResolverWeight to 0.8) +
                (DuplicateSelectionWeight to 0.8) +
                (ListTypeWeight to 1.0) +
                (ListValueSize to 2..3) +
                (NullValueWeight to 0.0) +
                (ErrorValueWeight to 0.0) +
                (RecursiveOutputEdgesEnabled to false) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (NodeResolversEnabled to false) +
                // The D0 sweep's field counts, without its sometimes-passive weight: replaying a sometimes-passive field under list outputs fails the witness oracle with
                // "Registered resolver occurrence has no complete object fragment", which a stored batch must not do.
                (QueryFieldCount to 1..15) +
                (ObjectFieldCount to 1..24) +
                (NestedQueryFieldCount to 1..7),
    ),
    RESOLVER_MUTATION(
        id = "resolver-mutation",
        seed = 303_303L,
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLVER_MUTATION_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config =
            Config.default +
                (SchemaObjectCount to 4..6) +
                (ObjectFieldCount to 4..6) +
                (FieldArgumentWeight to 0.9) +
                (ExplicitFieldResolverWeight to 0.85) +
                (DuplicateSelectionWeight to 1.0) +
                (ResolverFragmentsEnabled to true) +
                (ResolverFragmentWeight to 1.0) +
                (ResolverFromArgumentVariablesEnabled to true) +
                (ResolverVariableWeight to 1.0) +
                (NodeResolversEnabled to false) +
                D0_SWEEP_OBJECT_24_SETTINGS,
    ),
    RESOLVER23_FIELD_CHECKER_SUCCESS_STRESS(RESOLVER23_FIELD_CHECKER_SUCCESS),
    RESOLVER23_FIELD_CHECKER_DENIAL_STRESS(RESOLVER23_FIELD_CHECKER_DENIAL),
    RESOLVER23_FIELD_CHECKER_MIXED_STRESS(RESOLVER23_FIELD_CHECKER_MIXED),
    RESOLVER23_TYPE_CHECKER_SUCCESS_STRESS(RESOLVER23_TYPE_CHECKER_SUCCESS),
    RESOLVER23_TYPE_CHECKER_DENIAL_STRESS(RESOLVER23_TYPE_CHECKER_DENIAL),
    RESOLVER23_TYPE_CHECKER_MIXED_STRESS(RESOLVER23_TYPE_CHECKER_MIXED),
    RESOLUTION_FIELD_CHECKER_SUCCESS_STRESS(RESOLUTION_FIELD_CHECKER_SUCCESS),
    RESOLUTION_FIELD_CHECKER_DENIAL_STRESS(RESOLUTION_FIELD_CHECKER_DENIAL),
    RESOLUTION_FIELD_CHECKER_MIXED_STRESS(RESOLUTION_FIELD_CHECKER_MIXED),
    RESOLUTION_FIELD_CHECKER_PASSIVE_STRESS(RESOLUTION_FIELD_CHECKER_PASSIVE),
    RESOLUTION_FIELD_CHECKER_ROOT_REFERENCE_STRESS(RESOLUTION_FIELD_CHECKER_ROOT_REFERENCE),
    RESOLUTION_TYPE_CHECKER_SUCCESS_STRESS(RESOLUTION_TYPE_CHECKER_SUCCESS),
    RESOLUTION_TYPE_CHECKER_DENIAL_STRESS(RESOLUTION_TYPE_CHECKER_DENIAL),
    RESOLUTION_TYPE_CHECKER_MIXED_STRESS(RESOLUTION_TYPE_CHECKER_MIXED),
    RESOLUTION_STRESS(
        id = "resolution-stress",
        counts = DEEP_STRESS_COUNTS,
        config =
            deepResolverStressConfig(
                queryFragments = false,
                nodeResolvers = true,
                objectPathVariables = true,
                queryPathVariables = true,
                overrides = RESOLUTION_STRESS_CONFIG_OVERRIDES,
            ),
    ),
    RESOLVER23_STRESS(
        id = "resolver23-stress",
        counts = DEEP_STRESS_COUNTS,
        config =
            deepResolverStressConfig(
                queryFragments = true,
                nodeResolvers = true,
                objectPathVariables = false,
                queryPathVariables = false,
                overrides = RESOLVER23_STRESS_CONFIG_OVERRIDES,
            ),
    ),
    RESOLUTION_ROOT_FIELD_REFERENCES(
        id = "resolution-root-field-references",
        seed = 2026091001L,
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_ROOT_FIELD_REFERENCES_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = rootFieldReferenceFocusedConfig(),
    ),
    RESOLUTION_PARENT_FIELDS(
        id = "resolution-parent-fields",
        seed = 2026090403L,
        counts = COVERAGE_POOL_COUNTS,
        retainedBatches = RESOLUTION_PARENT_FIELDS_RETAINED_BATCHES,
        selectionAttributePrefixes = listOf("binding_sources:"),
        selectionMinimumCases = 5,
        selectionMinimumBatches = 15,
        selectionMinimumCombinationCases = 2,
        config = parentFocusedConfig(),
    ),
    RESOLUTION_BROAD_STRESS(ResolutionBroadStressProfile.BALANCED),
    RESOLUTION_BROAD_DESCENDANT_VARIABLES(ResolutionBroadStressProfile.DESCENDANT_VARIABLES),
    RESOLUTION_BROAD_NULLABLE_ERRORS(ResolutionBroadStressProfile.NULLABLE_ERRORS),
    RESOLUTION_BROAD_SYMBOLIC_IDENTITY(ResolutionBroadStressProfile.SYMBOLIC_IDENTITY),
    RESOLUTION_BROAD_MULTIPLE_OWNERS(ResolutionBroadStressProfile.MULTIPLE_OWNERS),
    RESOLUTION_CAMPAIGN_R001_BALANCED(1, ResolutionBroadStressProfile.BALANCED),
    RESOLUTION_CAMPAIGN_R001_DESCENDANT_VARIABLES(1, ResolutionBroadStressProfile.DESCENDANT_VARIABLES),
    RESOLUTION_CAMPAIGN_R001_NULLABLE_ERRORS(1, ResolutionBroadStressProfile.NULLABLE_ERRORS),
    RESOLUTION_CAMPAIGN_R001_SYMBOLIC_IDENTITY(1, ResolutionBroadStressProfile.SYMBOLIC_IDENTITY),
    RESOLUTION_CAMPAIGN_R001_MULTIPLE_OWNERS(1, ResolutionBroadStressProfile.MULTIPLE_OWNERS),

    // Holds the full-benchmark case whose checker-only Query roots FullBenchmarkReplayTest reconstructs.
    RESOLVER_BENCHMARK_FULL_CHECKER_ROOTS(
        id = "resolver-benchmark-full-checker-roots",
        config = resolverBenchmarkFullConfig(),
        counts = TestCaseCount(schemas = 2, queriesPerSchema = 5),
        fieldCheckerMode = GeneratedFieldCheckerMode.RUNTIME_SUCCESS,
        typeCheckerMode = GeneratedTypeCheckerMode.RUNTIME_SUCCESS,
        profile = "resolver-benchmark-full",
    ),

    // PropertyTestBenchmark's cases, selected from a 500:10 pool with campaign round 46's symbolic-identity seed and config; its size keeps the campaign from replaying them as its own suite.
    PROPERTY_TEST_BENCHMARK(
        id = "property-test-benchmark",
        seed = PROPERTY_TEST_BENCHMARK_RUN.seed,
        counts = TestCaseCount(schemas = 500, queriesPerSchema = 10),
        config = PROPERTY_TEST_BENCHMARK_RUN.config,
        retainedBatches = PROPERTY_TEST_BENCHMARK_RETAINED_BATCHES,
        // Measuring the 5,000-case pool exceeds the default test heap.
        reselectedByDefault = false,
    ),
    ;

    // The opt-in stress task's larger suite for [standard]'s family, replayed when resolver.testSuite.variant=stress.
    constructor(standard: ResolverTestSuiteDefinition) : this(
        id = "${standard.id}-stress",
        seed = CHECKER_STRESS_SEED,
        counts = CHECKER_STRESS_COUNTS,
        config = standard.config,
        fieldCheckerMode = standard.fieldCheckerMode,
        typeCheckerMode = standard.typeCheckerMode,
        profile = standard.profile,
        variant = ResolverTestSuiteVariant.STRESS,
    )

    constructor(broadProfile: ResolutionBroadStressProfile) : this(
        id = broadProfile.propertyProfile,
        counts = parseResolverTestSize(broadProfile.defaultSize),
        config = broadProfile.config,
    )

    // A persisted campaign round, so its runs replay with coverage enforced in the campaign and multithreaded stress.
    constructor(campaignRound: Int, broadProfile: ResolutionBroadStressProfile) : this(ResolutionBroadStressCampaign.round(campaignRound).run(broadProfile))

    constructor(campaignRun: ResolutionBroadStressCampaignRun) : this(
        id = campaignRun.propertyProfile,
        seed = campaignRun.seed,
        counts = campaignRun.counts,
        config = campaignRun.config,
    )

    companion object {
        fun byId(id: String): ResolverTestSuiteDefinition = requireNotNull(entries.singleOrNull { it.id == id }) { "Unknown resolver test suite $id; known suites: ${entries.joinToString { it.id }}" }

        /**
         * The stored [profile] suite generated with [config] and checker modes, in the configured [ResolverTestSuiteVariant];
         * a family whose configuration has none must add one.
         */
        fun forProfile(
            profile: String,
            config: Config,
            fieldCheckerMode: GeneratedFieldCheckerMode = GeneratedFieldCheckerMode.NONE,
            typeCheckerMode: GeneratedTypeCheckerMode = GeneratedTypeCheckerMode.NONE,
        ): ResolverTestSuiteDefinition {
            val resolved = config.resolvedValues()
            val matching =
                entries.filter { definition ->
                    definition.profile == profile &&
                        definition.fieldCheckerMode == fieldCheckerMode &&
                        definition.typeCheckerMode == typeCheckerMode &&
                        definition.config.resolvedValues() == resolved
                }
            val selectedVariant = configuredResolverTestCaseId()?.let { selected -> entries.singleOrNull { definition -> definition.id == selected.suite }?.variant }
            val variant = selectedVariant ?: ResolverTestSuiteVariant.configured()
            return matching.singleOrNull { definition -> definition.variant == variant }
                // A selected stress case leaves families without a stress variant on their standard suite, which then runs nothing.
                ?: matching.singleOrNull { definition -> selectedVariant != null && definition.variant == ResolverTestSuiteVariant.STANDARD }
                ?: throw IllegalArgumentException(
                    "No stored ${variant.id} $profile suite matches this generator config; add a ResolverTestSuiteDefinition and run materializeResolverTestSuites",
                )
        }
    }
}

private val GENERATED_PROFILE_COUNTS = TestCaseCount(schemas = 30, queriesPerSchema = 5)

// These batches contain nested argument paths in 8 of their 45 saved cases.
private val NESTED_ARGUMENT_PATH_RETAINED_BATCHES =
    listOf("b004", "b008", "b009", "b010", "b015", "b017", "b018", "b022", "b030")

/** Pool a selected suite is drawn from; one batch per schema. */
private val SELECTION_POOL_COUNTS = GENERATED_PROFILE_COUNTS.copy(schemas = 500)

private val COVERAGE_POOL_COUNTS = GENERATED_PROFILE_COUNTS.copy(schemas = 200)

private val PROPERTY_TEST_BENCHMARK_RUN = ResolutionBroadStressCampaign.round(46).run(ResolutionBroadStressProfile.SYMBOLIC_IDENTITY)

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val CONSTRUCTION_WITNESS_RETAINED_BATCHES =
    listOf(
        "b010",
        "b012",
        "b018",
        "b022",
        "b027",
        "b054",
        "b057",
        "b074",
        "b075",
        "b081",
        "b103",
        "b110",
        "b118",
        "b120",
        "b144",
        "b150",
        "b151",
        "b153",
        "b161",
        "b173",
        "b189",
        "b191",
        "b200",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val LIST_PASSIVE_DEEPENING_RETAINED_BATCHES =
    listOf(
        "b027",
        "b074",
        "b131",
        "b187",
        "b188",
        "b189",
        "b191",
        "b192",
        "b193",
        "b194",
        "b195",
        "b196",
        "b197",
        "b198",
        "b199",
        "b200",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val EMPTY_OBJECT_FRAGMENT_RETAINED_BATCHES =
    listOf(
        "b017",
        "b057",
        "b064",
        "b065",
        "b066",
        "b067",
        "b079",
        "b089",
        "b104",
        "b107",
        "b124",
        "b125",
        "b127",
        "b150",
        "b153",
        "b154",
        "b164",
        "b179",
        "b181",
        "b192",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val SOMETIMES_PASSIVE_RETAINED_BATCHES =
    listOf(
        "b004",
        "b008",
        "b013",
        "b040",
        "b044",
        "b067",
        "b081",
        "b085",
        "b086",
        "b089",
        "b119",
        "b131",
        "b137",
        "b170",
        "b172",
        "b174",
        "b178",
        "b181",
        "b184",
        "b197",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val ROOT_FIELD_REFERENCE_RETAINED_BATCHES =
    listOf(
        "b044",
        "b054",
        "b067",
        "b075",
        "b083",
        "b108",
        "b111",
        "b117",
        "b131",
        "b138",
        "b140",
        "b157",
        "b164",
        "b181",
        "b195",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val NODE_RETAINED_BATCHES =
    listOf(
        "b024",
        "b027",
        "b048",
        "b057",
        "b060",
        "b065",
        "b083",
        "b087",
        "b108",
        "b116",
        "b146",
        "b155",
        "b159",
        "b180",
        "b186",
        "b191",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val SELECTIVE_NODE_RETAINED_BATCHES =
    listOf(
        "b024",
        "b027",
        "b048",
        "b057",
        "b060",
        "b065",
        "b083",
        "b087",
        "b108",
        "b116",
        "b146",
        "b155",
        "b159",
        "b180",
        "b186",
        "b191",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val QUERY_FRAGMENT_RETAINED_BATCHES =
    listOf(
        "b007",
        "b014",
        "b027",
        "b042",
        "b054",
        "b058",
        "b060",
        "b068",
        "b070",
        "b073",
        "b085",
        "b097",
        "b101",
        "b120",
        "b126",
        "b129",
        "b134",
        "b152",
        "b160",
        "b171",
        "b175",
        "b179",
        "b181",
        "b183",
        "b190",
        "b191",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val OBJECT_FRAGMENT_FROM_ARGUMENT_RETAINED_BATCHES =
    listOf(
        "b008",
        "b012",
        "b017",
        "b018",
        "b030",
        "b051",
        "b065",
        "b067",
        "b081",
        "b087",
        "b089",
        "b094",
        "b095",
        "b098",
        "b101",
        "b106",
        "b110",
        "b111",
        "b113",
        "b117",
        "b118",
        "b127",
        "b129",
        "b131",
        "b138",
        "b141",
        "b151",
        "b152",
        "b160",
        "b162",
        "b166",
        "b170",
        "b190",
        "b194",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these from a 200-schema pool to keep vector D0 high while meeting every coverage goal.
private val FEATURE_INTERACTION_RETAINED_BATCHES =
    listOf(
        "b008",
        "b024",
        "b025",
        "b033",
        "b035",
        "b043",
        "b046",
        "b064",
        "b066",
        "b092",
        "b113",
        "b123",
        "b130",
        "b143",
        "b152",
        "b153",
        "b154",
        "b161",
        "b170",
        "b171",
        "b187",
        "b188",
        "b189",
        "b192",
        "b198",
    )

// StoredSuiteSelectionExperimentTest chose these to keep every pool obligation combination.
private val PROPERTY_TEST_BENCHMARK_RETAINED_BATCHES =
    listOf(
        "b002",
        "b005",
        "b007",
        "b008",
        "b012",
        "b014",
        "b015",
        "b016",
        "b017",
        "b018",
        "b025",
        "b026",
        "b028",
        "b029",
        "b031",
        "b032",
        "b036",
        "b038",
        "b039",
        "b043",
        "b048",
        "b050",
        "b051",
        "b052",
        "b056",
        "b061",
        "b064",
        "b068",
        "b069",
        "b074",
        "b075",
        "b078",
        "b080",
        "b085",
        "b092",
        "b095",
        "b096",
        "b097",
        "b099",
        "b105",
        "b107",
        "b108",
        "b114",
        "b115",
        "b121",
        "b126",
        "b127",
        "b133",
        "b140",
        "b147",
        "b153",
        "b155",
        "b160",
        "b161",
        "b162",
        "b166",
        "b167",
        "b171",
        "b173",
        "b178",
        "b180",
        "b181",
        "b182",
        "b185",
        "b190",
        "b195",
        "b201",
        "b202",
        "b203",
        "b208",
        "b219",
        "b223",
        "b224",
        "b225",
        "b226",
        "b237",
        "b239",
        "b242",
        "b246",
        "b249",
        "b250",
        "b257",
        "b258",
        "b262",
        "b266",
        "b269",
        "b270",
        "b272",
        "b276",
        "b282",
        "b285",
        "b293",
        "b299",
        "b305",
        "b317",
        "b330",
        "b331",
        "b332",
        "b334",
        "b340",
        "b345",
        "b347",
        "b350",
        "b352",
        "b360",
        "b377",
        "b380",
        "b381",
        "b382",
        "b389",
        "b397",
        "b408",
        "b409",
        "b413",
        "b414",
        "b415",
        "b416",
        "b423",
        "b424",
        "b430",
        "b436",
        "b445",
        "b446",
        "b448",
        "b451",
        "b455",
        "b461",
        "b472",
        "b473",
        "b484",
        "b489",
        "b490",
        "b492",
    )

// StoredSuiteSelectionExperimentTest chose these to keep every pool obligation combination with at least two cases.
private val OBJECT_FRAGMENT_RETAINED_BATCHES =
    listOf(
        "b027",
        "b034",
        "b043",
        "b056",
        "b079",
        "b080",
        "b082",
        "b090",
        "b103",
        "b104",
        "b168",
        "b184",
        "b187",
        "b226",
        "b238",
        "b275",
        "b329",
        "b337",
        "b345",
        "b354",
        "b473",
    )

// StoredSuiteSelectionExperimentTest chose these from a 200-schema pool to keep every pool obligation combination with at least two cases.
private val RESOLUTION_ROOT_FIELD_REFERENCES_RETAINED_BATCHES =
    listOf(
        "b003",
        "b004",
        "b005",
        "b007",
        "b008",
        "b012",
        "b014",
        "b015",
        "b016",
        "b017",
        "b018",
        "b023",
        "b025",
        "b026",
        "b030",
        "b032",
        "b033",
        "b034",
        "b035",
        "b036",
        "b037",
        "b039",
        "b042",
        "b043",
        "b044",
        "b045",
        "b046",
        "b047",
        "b048",
        "b049",
        "b050",
        "b051",
        "b056",
        "b057",
        "b058",
        "b060",
        "b062",
        "b065",
        "b067",
        "b071",
        "b072",
        "b075",
        "b076",
        "b077",
        "b078",
        "b079",
        "b081",
        "b082",
        "b084",
        "b085",
        "b087",
        "b088",
        "b089",
        "b090",
        "b093",
        "b094",
        "b095",
        "b096",
        "b098",
        "b099",
        "b101",
        "b102",
        "b103",
        "b107",
        "b108",
        "b110",
        "b112",
        "b114",
        "b116",
        "b119",
        "b122",
        "b123",
        "b124",
        "b128",
        "b130",
        "b131",
        "b132",
        "b133",
        "b134",
        "b135",
        "b136",
        "b138",
        "b139",
        "b140",
        "b141",
        "b142",
        "b144",
        "b145",
        "b148",
        "b150",
        "b151",
        "b152",
        "b154",
        "b156",
        "b157",
        "b161",
        "b163",
        "b165",
        "b166",
        "b168",
        "b171",
        "b172",
        "b174",
        "b175",
        "b176",
        "b179",
        "b180",
        "b181",
        "b182",
        "b183",
        "b184",
        "b185",
        "b188",
        "b189",
        "b190",
        "b191",
        "b196",
        "b197",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest chose these from a 200-schema pool to keep every pool obligation combination with at least two cases.
private val RESOLUTION_FIELD_CHECKER_SUCCESS_RETAINED_BATCHES =
    listOf(
        "b001",
        "b002",
        "b005",
        "b009",
        "b011",
        "b012",
        "b014",
        "b016",
        "b017",
        "b020",
        "b024",
        "b026",
        "b031",
        "b034",
        "b038",
        "b044",
        "b045",
        "b048",
        "b054",
        "b055",
        "b056",
        "b057",
        "b058",
        "b059",
        "b061",
        "b062",
        "b065",
        "b066",
        "b067",
        "b072",
        "b075",
        "b079",
        "b080",
        "b081",
        "b084",
        "b086",
        "b087",
        "b088",
        "b090",
        "b091",
        "b092",
        "b093",
        "b097",
        "b098",
        "b099",
        "b102",
        "b105",
        "b106",
        "b108",
        "b109",
        "b113",
        "b119",
        "b120",
        "b121",
        "b122",
        "b123",
        "b124",
        "b126",
        "b131",
        "b135",
        "b137",
        "b138",
        "b139",
        "b140",
        "b141",
        "b145",
        "b146",
        "b149",
        "b151",
        "b156",
        "b162",
        "b164",
        "b165",
        "b167",
        "b170",
        "b172",
        "b180",
        "b185",
        "b190",
        "b191",
        "b196",
        "b197",
        "b198",
    )

// StoredSuiteSelectionExperimentTest chose these from a 200-schema pool to keep every pool obligation combination with at least two cases.
private val RESOLUTION_FIELD_CHECKER_DENIAL_RETAINED_BATCHES =
    listOf(
        "b001",
        "b002",
        "b005",
        "b009",
        "b011",
        "b012",
        "b014",
        "b016",
        "b017",
        "b020",
        "b024",
        "b026",
        "b031",
        "b034",
        "b038",
        "b044",
        "b045",
        "b048",
        "b054",
        "b055",
        "b056",
        "b057",
        "b058",
        "b059",
        "b061",
        "b062",
        "b065",
        "b066",
        "b067",
        "b072",
        "b075",
        "b079",
        "b080",
        "b081",
        "b084",
        "b086",
        "b087",
        "b088",
        "b090",
        "b091",
        "b092",
        "b093",
        "b097",
        "b098",
        "b099",
        "b102",
        "b105",
        "b106",
        "b108",
        "b109",
        "b113",
        "b119",
        "b120",
        "b121",
        "b122",
        "b123",
        "b124",
        "b126",
        "b131",
        "b135",
        "b137",
        "b138",
        "b139",
        "b140",
        "b141",
        "b145",
        "b146",
        "b149",
        "b151",
        "b156",
        "b162",
        "b164",
        "b165",
        "b167",
        "b170",
        "b172",
        "b180",
        "b185",
        "b190",
        "b191",
        "b196",
        "b197",
        "b198",
    )

// StoredSuiteSelectionExperimentTest chose these from a 200-schema pool to keep every pool obligation combination with at least two cases.
private val RESOLUTION_TYPE_CHECKER_SUCCESS_RETAINED_BATCHES =
    listOf(
        "b001",
        "b003",
        "b005",
        "b009",
        "b010",
        "b012",
        "b015",
        "b016",
        "b017",
        "b020",
        "b024",
        "b026",
        "b027",
        "b029",
        "b030",
        "b031",
        "b032",
        "b035",
        "b036",
        "b037",
        "b039",
        "b040",
        "b042",
        "b045",
        "b048",
        "b050",
        "b051",
        "b053",
        "b054",
        "b055",
        "b057",
        "b058",
        "b059",
        "b060",
        "b064",
        "b065",
        "b068",
        "b069",
        "b071",
        "b073",
        "b077",
        "b078",
        "b079",
        "b080",
        "b082",
        "b084",
        "b086",
        "b087",
        "b088",
        "b089",
        "b093",
        "b101",
        "b104",
        "b105",
        "b109",
        "b110",
        "b111",
        "b113",
        "b116",
        "b117",
        "b118",
        "b124",
        "b125",
        "b126",
        "b128",
        "b129",
        "b130",
        "b131",
        "b133",
        "b134",
        "b136",
        "b139",
        "b140",
        "b142",
        "b147",
        "b148",
        "b149",
        "b150",
        "b155",
        "b157",
        "b159",
        "b161",
        "b162",
        "b165",
        "b166",
        "b167",
        "b170",
        "b171",
        "b175",
        "b176",
        "b179",
        "b180",
        "b181",
        "b183",
        "b185",
        "b187",
        "b190",
        "b192",
        "b196",
        "b197",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest chose these from a 200-schema pool to keep every pool obligation combination with at least two cases.
private val RESOLUTION_TYPE_CHECKER_DENIAL_RETAINED_BATCHES =
    listOf(
        "b001",
        "b003",
        "b005",
        "b009",
        "b010",
        "b012",
        "b015",
        "b016",
        "b017",
        "b020",
        "b024",
        "b026",
        "b027",
        "b029",
        "b030",
        "b031",
        "b032",
        "b035",
        "b036",
        "b037",
        "b039",
        "b040",
        "b042",
        "b045",
        "b048",
        "b050",
        "b051",
        "b053",
        "b054",
        "b055",
        "b057",
        "b058",
        "b059",
        "b060",
        "b064",
        "b065",
        "b068",
        "b069",
        "b071",
        "b073",
        "b077",
        "b078",
        "b079",
        "b080",
        "b082",
        "b084",
        "b086",
        "b087",
        "b088",
        "b089",
        "b093",
        "b101",
        "b104",
        "b105",
        "b109",
        "b110",
        "b111",
        "b113",
        "b116",
        "b117",
        "b118",
        "b124",
        "b125",
        "b126",
        "b128",
        "b129",
        "b130",
        "b131",
        "b133",
        "b134",
        "b136",
        "b139",
        "b140",
        "b142",
        "b147",
        "b148",
        "b149",
        "b150",
        "b155",
        "b157",
        "b159",
        "b161",
        "b162",
        "b165",
        "b166",
        "b167",
        "b170",
        "b171",
        "b175",
        "b176",
        "b179",
        "b180",
        "b181",
        "b183",
        "b185",
        "b187",
        "b190",
        "b192",
        "b196",
        "b197",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest chose these to keep every pool obligation combination with at least two cases.
private val RESOLUTION_MIXED_VARIABLES_RETAINED_BATCHES =
    listOf(
        "b001",
        "b007",
        "b010",
        "b011",
        "b022",
        "b023",
        "b024",
        "b027",
        "b028",
        "b029",
        "b031",
        "b032",
        "b040",
        "b050",
        "b052",
        "b053",
        "b054",
        "b064",
        "b067",
        "b068",
        "b071",
        "b073",
        "b084",
        "b085",
        "b087",
        "b100",
        "b106",
        "b110",
        "b111",
        "b112",
        "b114",
        "b115",
        "b125",
        "b136",
        "b138",
        "b153",
        "b154",
        "b155",
        "b158",
        "b159",
        "b162",
        "b168",
        "b176",
        "b177",
        "b179",
        "b182",
        "b188",
        "b190",
        "b191",
        "b194",
        "b196",
        "b198",
        "b200",
        "b211",
        "b212",
        "b217",
        "b229",
        "b230",
        "b234",
        "b256",
        "b261",
        "b269",
        "b270",
        "b274",
        "b275",
        "b276",
        "b284",
        "b285",
        "b291",
        "b299",
        "b301",
        "b308",
        "b310",
        "b311",
        "b312",
        "b315",
        "b317",
        "b323",
        "b325",
        "b330",
        "b335",
        "b343",
        "b344",
        "b347",
        "b350",
        "b351",
        "b355",
        "b356",
        "b362",
        "b365",
        "b373",
        "b374",
        "b377",
        "b379",
        "b382",
        "b387",
        "b388",
        "b390",
        "b392",
        "b421",
        "b429",
        "b436",
        "b438",
        "b439",
        "b448",
        "b449",
        "b451",
        "b456",
        "b463",
        "b468",
        "b469",
        "b476",
        "b485",
        "b497",
        "b500",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_QUERY_FRAGMENT_RETAINED_BATCHES =
    listOf(
        "b001",
        "b004",
        "b013",
        "b014",
        "b016",
        "b025",
        "b026",
        "b027",
        "b029",
        "b032",
        "b034",
        "b035",
        "b036",
        "b042",
        "b045",
        "b050",
        "b052",
        "b053",
        "b054",
        "b055",
        "b057",
        "b064",
        "b067",
        "b068",
        "b073",
        "b075",
        "b078",
        "b079",
        "b080",
        "b081",
        "b084",
        "b087",
        "b089",
        "b091",
        "b092",
        "b095",
        "b096",
        "b097",
        "b098",
        "b102",
        "b113",
        "b114",
        "b115",
        "b117",
        "b119",
        "b121",
        "b124",
        "b126",
        "b127",
        "b130",
        "b131",
        "b133",
        "b134",
        "b135",
        "b137",
        "b138",
        "b141",
        "b150",
        "b151",
        "b155",
        "b157",
        "b158",
        "b159",
        "b160",
        "b161",
        "b163",
        "b166",
        "b167",
        "b169",
        "b170",
        "b171",
        "b173",
        "b177",
        "b180",
        "b182",
        "b185",
        "b186",
        "b189",
        "b190",
        "b191",
        "b192",
        "b195",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_OBJECT_FRAGMENT_FROM_OBJECT_FIELD_RETAINED_BATCHES =
    listOf(
        "b001",
        "b002",
        "b003",
        "b004",
        "b007",
        "b010",
        "b011",
        "b013",
        "b014",
        "b019",
        "b022",
        "b038",
        "b039",
        "b042",
        "b044",
        "b046",
        "b053",
        "b056",
        "b060",
        "b061",
        "b062",
        "b063",
        "b064",
        "b067",
        "b069",
        "b071",
        "b072",
        "b083",
        "b087",
        "b090",
        "b107",
        "b109",
        "b110",
        "b120",
        "b123",
        "b125",
        "b136",
        "b141",
        "b144",
        "b152",
        "b153",
        "b154",
        "b158",
        "b159",
        "b163",
        "b165",
        "b167",
        "b169",
        "b170",
        "b175",
        "b185",
        "b187",
        "b192",
        "b193",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_PARENT_FIELDS_RETAINED_BATCHES =
    listOf(
        "b004",
        "b010",
        "b012",
        "b020",
        "b027",
        "b041",
        "b044",
        "b051",
        "b057",
        "b059",
        "b065",
        "b071",
        "b077",
        "b079",
        "b083",
        "b085",
        "b087",
        "b090",
        "b091",
        "b093",
        "b094",
        "b095",
        "b101",
        "b103",
        "b104",
        "b106",
        "b109",
        "b111",
        "b113",
        "b116",
        "b117",
        "b128",
        "b130",
        "b131",
        "b133",
        "b137",
        "b138",
        "b139",
        "b142",
        "b143",
        "b144",
        "b146",
        "b148",
        "b153",
        "b155",
        "b157",
        "b159",
        "b160",
        "b165",
        "b168",
        "b169",
        "b182",
        "b185",
        "b188",
        "b194",
        "b196",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_FIELD_CHECKER_MIXED_RETAINED_BATCHES =
    listOf(
        "b001",
        "b002",
        "b005",
        "b007",
        "b009",
        "b011",
        "b012",
        "b014",
        "b016",
        "b017",
        "b020",
        "b023",
        "b024",
        "b026",
        "b031",
        "b033",
        "b034",
        "b038",
        "b044",
        "b045",
        "b048",
        "b054",
        "b057",
        "b058",
        "b059",
        "b061",
        "b062",
        "b065",
        "b066",
        "b067",
        "b072",
        "b075",
        "b079",
        "b080",
        "b081",
        "b084",
        "b087",
        "b088",
        "b090",
        "b091",
        "b092",
        "b093",
        "b097",
        "b098",
        "b102",
        "b105",
        "b106",
        "b108",
        "b109",
        "b113",
        "b119",
        "b120",
        "b122",
        "b123",
        "b124",
        "b126",
        "b131",
        "b133",
        "b135",
        "b137",
        "b138",
        "b139",
        "b140",
        "b141",
        "b145",
        "b146",
        "b149",
        "b151",
        "b156",
        "b162",
        "b164",
        "b165",
        "b167",
        "b170",
        "b172",
        "b180",
        "b185",
        "b190",
        "b191",
        "b196",
        "b197",
        "b198",
        "b200",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_TYPE_CHECKER_MIXED_RETAINED_BATCHES =
    listOf(
        "b001",
        "b003",
        "b005",
        "b009",
        "b010",
        "b012",
        "b016",
        "b017",
        "b020",
        "b024",
        "b026",
        "b027",
        "b029",
        "b030",
        "b031",
        "b032",
        "b035",
        "b036",
        "b037",
        "b040",
        "b042",
        "b045",
        "b050",
        "b051",
        "b053",
        "b054",
        "b055",
        "b057",
        "b058",
        "b059",
        "b060",
        "b063",
        "b064",
        "b065",
        "b068",
        "b069",
        "b071",
        "b073",
        "b077",
        "b078",
        "b079",
        "b080",
        "b082",
        "b084",
        "b086",
        "b087",
        "b088",
        "b089",
        "b093",
        "b101",
        "b105",
        "b108",
        "b109",
        "b110",
        "b111",
        "b113",
        "b116",
        "b117",
        "b118",
        "b124",
        "b125",
        "b126",
        "b128",
        "b129",
        "b130",
        "b131",
        "b132",
        "b133",
        "b134",
        "b136",
        "b139",
        "b140",
        "b142",
        "b147",
        "b148",
        "b149",
        "b150",
        "b155",
        "b157",
        "b159",
        "b160",
        "b161",
        "b162",
        "b165",
        "b166",
        "b167",
        "b170",
        "b171",
        "b175",
        "b176",
        "b179",
        "b180",
        "b181",
        "b183",
        "b185",
        "b187",
        "b188",
        "b190",
        "b192",
        "b196",
        "b197",
        "b198",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_OBJECT_FRAGMENT_FROM_ARGUMENT_RETAINED_BATCHES =
    listOf(
        "b010",
        "b015",
        "b017",
        "b022",
        "b029",
        "b031",
        "b035",
        "b047",
        "b048",
        "b056",
        "b074",
        "b077",
        "b078",
        "b079",
        "b085",
        "b098",
        "b105",
        "b108",
        "b119",
        "b123",
        "b125",
        "b126",
        "b142",
        "b145",
        "b149",
        "b155",
        "b162",
        "b163",
        "b171",
        "b173",
        "b177",
        "b179",
        "b182",
        "b186",
        "b190",
        "b197",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_FROM_PROVIDER_RETAINED_BATCHES =
    listOf(
        "b024",
        "b045",
        "b055",
        "b057",
        "b063",
        "b080",
        "b082",
        "b086",
        "b099",
        "b121",
        "b122",
        "b152",
        "b166",
        "b175",
        "b189",
        "b196",
        "b200",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_FEATURE_INTERACTION_RETAINED_BATCHES =
    listOf(
        "b014",
        "b021",
        "b071",
        "b078",
        "b090",
        "b094",
        "b104",
        "b122",
        "b125",
        "b131",
        "b133",
        "b145",
        "b151",
        "b154",
        "b159",
        "b169",
        "b177",
        "b179",
        "b183",
        "b184",
        "b185",
        "b190",
        "b196",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER_MUTATION_RETAINED_BATCHES =
    listOf(
        "b004",
        "b009",
        "b022",
        "b029",
        "b038",
        "b046",
        "b057",
        "b059",
        "b066",
        "b081",
        "b089",
        "b113",
        "b121",
        "b126",
        "b128",
        "b129",
        "b130",
        "b132",
        "b142",
        "b147",
        "b170",
        "b174",
        "b175",
        "b179",
        "b184",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_FIELD_CHECKER_SUCCESS_RETAINED_BATCHES =
    listOf(
        "b015",
        "b029",
        "b035",
        "b036",
        "b051",
        "b054",
        "b061",
        "b071",
        "b073",
        "b077",
        "b096",
        "b101",
        "b111",
        "b117",
        "b118",
        "b119",
        "b126",
        "b128",
        "b132",
        "b135",
        "b140",
        "b144",
        "b152",
        "b165",
        "b179",
        "b186",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_FIELD_CHECKER_DENIAL_RETAINED_BATCHES =
    listOf(
        "b015",
        "b029",
        "b035",
        "b036",
        "b051",
        "b054",
        "b061",
        "b071",
        "b073",
        "b077",
        "b096",
        "b101",
        "b111",
        "b117",
        "b118",
        "b119",
        "b126",
        "b128",
        "b132",
        "b135",
        "b140",
        "b144",
        "b152",
        "b165",
        "b179",
        "b186",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_FIELD_CHECKER_MIXED_RETAINED_BATCHES =
    listOf(
        "b014",
        "b015",
        "b029",
        "b031",
        "b036",
        "b051",
        "b054",
        "b061",
        "b064",
        "b077",
        "b096",
        "b099",
        "b101",
        "b102",
        "b111",
        "b115",
        "b117",
        "b118",
        "b119",
        "b126",
        "b128",
        "b140",
        "b152",
        "b165",
        "b169",
        "b186",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_FIELD_CHECKER_PASSIVE_RETAINED_BATCHES =
    listOf(
        "b004",
        "b008",
        "b013",
        "b040",
        "b044",
        "b067",
        "b081",
        "b085",
        "b086",
        "b089",
        "b131",
        "b170",
        "b172",
        "b174",
        "b178",
        "b181",
        "b184",
        "b197",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_FIELD_CHECKER_ROOT_REFERENCE_RETAINED_BATCHES =
    listOf(
        "b001",
        "b033",
        "b047",
        "b055",
        "b065",
        "b101",
        "b139",
        "b147",
        "b151",
        "b154",
        "b155",
        "b170",
        "b192",
        "b196",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_TYPE_CHECKER_SUCCESS_RETAINED_BATCHES =
    listOf(
        "b015",
        "b041",
        "b042",
        "b060",
        "b061",
        "b064",
        "b072",
        "b080",
        "b086",
        "b093",
        "b109",
        "b147",
        "b148",
        "b151",
        "b167",
        "b168",
        "b171",
        "b179",
        "b183",
        "b184",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_TYPE_CHECKER_DENIAL_RETAINED_BATCHES =
    listOf(
        "b015",
        "b041",
        "b042",
        "b060",
        "b061",
        "b064",
        "b072",
        "b080",
        "b086",
        "b093",
        "b109",
        "b147",
        "b148",
        "b151",
        "b167",
        "b168",
        "b171",
        "b179",
        "b183",
        "b184",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLVER23_TYPE_CHECKER_MIXED_RETAINED_BATCHES =
    listOf(
        "b015",
        "b041",
        "b042",
        "b060",
        "b061",
        "b064",
        "b072",
        "b080",
        "b086",
        "b093",
        "b109",
        "b147",
        "b148",
        "b151",
        "b167",
        "b168",
        "b171",
        "b179",
        "b183",
        "b184",
        "b199",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_FIELD_CHECKER_PASSIVE_RETAINED_BATCHES =
    listOf(
        "b004",
        "b008",
        "b013",
        "b040",
        "b044",
        "b067",
        "b081",
        "b085",
        "b086",
        "b089",
        "b131",
        "b170",
        "b172",
        "b174",
        "b178",
        "b181",
        "b184",
        "b197",
    )

// StoredSuiteSelectionExperimentTest's iterative removal kept these: every coverage goal holds and vector D0 stays highest.
private val RESOLUTION_FIELD_CHECKER_ROOT_REFERENCE_RETAINED_BATCHES =
    listOf(
        "b001",
        "b033",
        "b047",
        "b055",
        "b065",
        "b101",
        "b139",
        "b147",
        "b151",
        "b154",
        "b155",
        "b170",
        "b192",
        "b196",
        "b199",
    )

private val FEATURE_INTERACTION_PROFILE_COUNTS = TestCaseCount(schemas = 60, queriesPerSchema = 5)

private val RESOLUTION_CONFIG_OVERRIDES = Config.default + (ResolverVariableSingletonCoercionEnabled to true)

private val CHECKER_STRESS_COUNTS = TestCaseCount(schemas = 250, queriesPerSchema = 10)

private const val CHECKER_STRESS_SEED = 2026093001L

private val DEEP_STRESS_COUNTS = TestCaseCount(schemas = 2_000, queriesPerSchema = 5)

val RESOLUTION_STRESS_CONFIG_OVERRIDES: Config =
    Config.default +
        (ResolverVariableSingletonCoercionEnabled to true) +
        (ParentFieldsEnabled to true) +
        (RootFieldReferencesEnabled to true) +
        (RootFieldReferenceWeight to 0.2) +
        (MaxSelectionDepth to 6) +
        (SometimesPassiveFieldWeight to 0.25)

val RESOLVER23_STRESS_CONFIG_OVERRIDES: Config =
    Config.default + (ParentFieldsEnabled to true) + D0_SWEEP_OBJECT_24_SETTINGS

/** The deep dependency-heavy stress distribution; a family's [overrides] apply last. */
fun deepResolverStressConfig(
    queryFragments: Boolean,
    nodeResolvers: Boolean,
    objectPathVariables: Boolean,
    queryPathVariables: Boolean,
    overrides: Config,
): Config =
    Config.default +
        (MinimumSelectionDepth to 4) +
        (MaxSelectionDepth to 6) +
        (SchemaObjectCount to 4..5) +
        (ObjectFieldCount to 3..5) +
        (QueryFieldCount to 2..4) +
        (FieldArgumentWeight to 0.65) +
        (ExplicitFieldResolverWeight to 0.7) +
        (NullableTypeWeight to 0.15) +
        (NullValueWeight to 0.05) +
        (ErrorValueWeight to 0.02) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentWeight to 0.85) +
        (ResolverFragmentDepth to 3) +
        (ResolverQueryFragmentsEnabled to queryFragments) +
        (ResolverQueryFragmentWeight to 0.1) +
        (NodeResolversEnabled to nodeResolvers) +
        // Static tests exhaustively cover dispatch; stress samples interactions cheaply.
        (NodeObjectWeight to 0.05) +
        (ResolverFromArgumentVariablesEnabled to true) +
        (ResolverVariablesEnabled to (objectPathVariables || queryPathVariables)) +
        (ResolverFromQueryFieldVariablesEnabled to queryPathVariables) +
        overrides

private val QUERY_FRAGMENT_CONFIG =
    Config.default +
        (FieldArgumentWeight to 1.0) +
        (ExplicitFieldResolverWeight to 1.0) +
        (NodeResolversEnabled to false) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentWeight to 1.0) +
        (ResolverQueryFragmentValuesAffectOutput to true) +
        (ResolverFromArgumentVariablesEnabled to true) +
        (ResolverQueryFragmentsEnabled to true) +
        (ResolverVariableWeight to 1.0) +
        (ResolverVariablesEnabled to false) +
        (ResolverFromQueryFieldVariablesEnabled to false)

private val FROM_ARGUMENT_CONFIG =
    Config.default +
        (FieldArgumentWeight to 1.0) +
        (InputObjectCount to 1..2) +
        (InputObjectTypeWeight to 0.5) +
        (RootQueryFieldCount to 10..10) +
        (ExplicitFieldResolverWeight to 1.0) +
        (NodeResolversEnabled to false) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentWeight to 1.0) +
        (ResolverFromArgumentNestedPathWeight to 1.0) +
        (ResolverFromArgumentVariablesEnabled to true) +
        (ResolverVariableWeight to 1.0) +
        (ResolverVariablesEnabled to false)

private val FEATURE_INTERACTION_CONFIG =
    Config.default +
        (ImplementationArgumentDefaultWeight to 1.0) +
        (SchemaObjectCount to 3..4) +
        (QueryFieldCount to 4..6) +
        (RootQueryFieldCount to 10..10) +
        (FieldArgumentWeight to 1.0) +
        (ExplicitFieldResolverWeight to 1.0) +
        (NodeResolversEnabled to true) +
        (NodeObjectWeight to 0.35) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentWeight to 1.0) +
        (ResolverFromArgumentVariablesEnabled to true) +
        (ResolverVariableWeight to 1.0) +
        (ResolverVariablesEnabled to false)

private fun resolutionOverrides(runtime: Boolean): Config = if (runtime) RESOLUTION_CONFIG_OVERRIDES else Config.default

private fun fieldCheckerConfig(runtime: Boolean): Config =
    Config.default +
        (FieldArgumentWeight to 1.0) +
        (ExplicitFieldResolverWeight to 1.0) +
        (NodeResolversEnabled to false) +
        (ParentFieldsEnabled to true) +
        (ResolverArgumentErrorWeight to 0.0) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentWeight to 1.0) +
        (ResolverFragmentDepth to if (runtime) 1 else 2) +
        (ResolverQueryFragmentsEnabled to true) +
        (ResolverQueryFragmentWeight to 1.0) +
        (ResolverFromArgumentNestedPathWeight to 1.0) +
        (ResolverFromArgumentVariablesEnabled to true) +
        (ResolverVariableWeight to 1.0) +
        (ResolverVariablesEnabled to runtime) +
        (ResolverFromObjectFieldVariablesEnabled to runtime) +
        (ResolverFromQueryFieldVariablesEnabled to runtime) +
        (ResolverFromProviderVariablesEnabled to runtime) +
        (SometimesPassiveFieldWeight to 0.25) +
        resolutionOverrides(runtime)

private fun passiveFieldCheckerConfig(runtime: Boolean): Config =
    Config.default +
        (FieldArgumentWeight to 0.0) +
        (ExplicitFieldResolverWeight to 1.0) +
        (NodeResolversEnabled to false) +
        (ResolverFragmentsEnabled to false) +
        (ResolverQueryFragmentsEnabled to false) +
        (ResolverFromArgumentVariablesEnabled to false) +
        (ResolverVariablesEnabled to false) +
        (SometimesPassiveFieldWeight to 1.0) +
        resolutionOverrides(runtime)

private fun rootReferenceFieldCheckerConfig(runtime: Boolean): Config =
    Config.default +
        (NodeResolversEnabled to false) +
        (ResolverFragmentsEnabled to false) +
        (ResolverQueryFragmentsEnabled to false) +
        (ResolverFromArgumentVariablesEnabled to false) +
        (ResolverVariablesEnabled to false) +
        (RootFieldReferencesEnabled to true) +
        (RootFieldReferenceWeight to 0.25) +
        resolutionOverrides(runtime)

private fun typeCheckerConfig(runtime: Boolean): Config =
    Config.default +
        (SchemaObjectCount to 4..6) +
        (ObjectFieldCount to 4..6) +
        (QueryFieldCount to 6..8) +
        (QueryScalarFieldWeight to 0.35) +
        (ExplicitFieldResolverWeight to 0.65) +
        (ResolverFragmentWeight to 0.8) +
        (NodeResolversEnabled to false) +
        (ResolverFragmentsEnabled to true) +
        (ResolverFragmentDepth to 1) +
        (ResolverQueryFragmentsEnabled to true) +
        (ResolverVariablesEnabled to runtime) +
        (ResolverFromArgumentVariablesEnabled to false) +
        (ResolverFromProviderVariablesEnabled to runtime) +
        (ResolverFromObjectFieldVariablesEnabled to runtime) +
        (ResolverFromQueryFieldVariablesEnabled to runtime) +
        (FieldArgumentCount to if (runtime) 2..3 else FieldArgumentCount.default) +
        (ResolverVariableCount to if (runtime) 1..1 else ResolverVariableCount.default) +
        (ResolverVariableWeight to 1.0) +
        (SometimesPassiveFieldWeight to 0.25) +
        resolutionOverrides(runtime) +
        D0_SWEEP_OBJECT_24_SETTINGS

const val RESOLVER_TEST_SUITE_VARIANT_PROPERTY = "resolver.testSuite.variant"

/** Which stored suite a family replays: the small suite `check` runs, or the larger one its opt-in stress task runs. */
enum class ResolverTestSuiteVariant(
    val id: String,
) {
    STANDARD("standard"),
    STRESS("stress"),
    ;

    companion object {
        fun configured(): ResolverTestSuiteVariant =
            System.getProperty(RESOLVER_TEST_SUITE_VARIANT_PROPERTY)?.let { configured ->
                entries.singleOrNull { variant -> variant.id == configured }
                    ?: throw IllegalArgumentException("$RESOLVER_TEST_SUITE_VARIANT_PROPERTY must be one of ${entries.map(ResolverTestSuiteVariant::id)}: $configured")
            } ?: STANDARD
    }
}
