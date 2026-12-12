package com.example.starwars.modules.universe;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.modules.universe.species.models.SpeciesRepository;
import com.example.starwars.modules.universe.species.resolvers.SpeciesCulturalNotesResolver;
import com.example.starwars.modules.universe.species.resolvers.SpeciesRarityLevelResolver;
import com.example.starwars.modules.universe.species.resolvers.SpeciesSpecialAbilitiesResolver;
import com.example.starwars.modules.universe.species.resolvers.SpeciesTechnologicalLevelResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.api.types.Arguments;
import viaduct.java.grts.Query;
import viaduct.java.grts.Species;

/** Unit tests for the resolvers that read a species' extras data. */
final class SpeciesExtrasResolverUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private SpeciesRepository speciesRepository;

  @BeforeEach
  void setUp() {
    speciesRepository = new SpeciesRepository();
  }

  /** Field inputs whose object value is a Species holding only its ID. */
  private ResolverTestBase.FieldInputs<Species, Query, Arguments.NoArguments> speciesWithId(
      String internalId) {
    Species species =
        Species.builder(test.context())
            .id(test.globalIDFor(Species.Reflection, internalId))
            .build();
    return new ResolverTestBase.FieldInputs<Species, Query, Arguments.NoArguments>()
        .objectValue(species);
  }

  @Test
  void speciesCulturalNotesResolverReturnsCulturalNotesFromExtrasData() {
    String result =
        test.runFieldResolver(
                new SpeciesCulturalNotesResolver(speciesRepository), speciesWithId("1"))
            .join();

    assertThat(result)
        .isEqualTo("Diverse species with strong adaptability and technological advancement");
  }

  @Test
  void speciesRarityLevelResolverReturnsRarityLevelFromExtrasData() {
    String result =
        test.runFieldResolver(new SpeciesRarityLevelResolver(speciesRepository), speciesWithId("1"))
            .join();

    assertThat(result).isEqualTo("Common");
  }

  @Test
  void speciesSpecialAbilitiesResolverReturnsAbilitiesListFromExtrasData() {
    var result =
        test.runFieldResolver(
                new SpeciesSpecialAbilitiesResolver(speciesRepository), speciesWithId("1"))
            .join();

    assertThat(result).containsExactly("Force sensitivity (rare)", "Adaptability", "Innovation");
  }

  @Test
  void speciesTechnologicalLevelResolverReturnsTechLevelFromExtrasData() {
    String result =
        test.runFieldResolver(
                new SpeciesTechnologicalLevelResolver(speciesRepository), speciesWithId("1"))
            .join();

    assertThat(result).isEqualTo("Advanced");
  }

  @Test
  void resolversReturnNullWhenSpeciesIdNotFound() {
    String fakeId = "non-existent-id-123";

    assertThat(
            test.runFieldResolver(
                    new SpeciesCulturalNotesResolver(speciesRepository), speciesWithId(fakeId))
                .join())
        .isNull();
    assertThat(
            test.runFieldResolver(
                    new SpeciesRarityLevelResolver(speciesRepository), speciesWithId(fakeId))
                .join())
        .isNull();
    assertThat(
            test.runFieldResolver(
                    new SpeciesSpecialAbilitiesResolver(speciesRepository), speciesWithId(fakeId))
                .join())
        .isNull();
    assertThat(
            test.runFieldResolver(
                    new SpeciesTechnologicalLevelResolver(speciesRepository), speciesWithId(fakeId))
                .join())
        .isNull();
  }
}
