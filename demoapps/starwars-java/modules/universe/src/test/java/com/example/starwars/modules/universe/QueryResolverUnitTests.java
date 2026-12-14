package com.example.starwars.modules.universe;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.modules.universe.planets.models.PlanetsRepository;
import com.example.starwars.modules.universe.planets.queries.AllPlanetsQueryResolver;
import com.example.starwars.modules.universe.planets.resolvers.PlanetNodeResolver;
import com.example.starwars.modules.universe.species.models.SpeciesRepository;
import com.example.starwars.modules.universe.species.queries.AllSpeciesQueryResolver;
import com.example.starwars.modules.universe.species.queries.SpeciesNodeQueryResolver;
import com.example.starwars.modules.universe.vehicles.models.VehiclesRepository;
import com.example.starwars.modules.universe.vehicles.queries.AllVehiclesQueryResolver;
import com.example.starwars.modules.universe.vehicles.resolvers.VehicleNodeResolver;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.grts.Planet;
import viaduct.java.grts.Query;
import viaduct.java.grts.Query_AllPlanets_Arguments;
import viaduct.java.grts.Query_AllSpecies_Arguments;
import viaduct.java.grts.Query_AllVehicles_Arguments;
import viaduct.java.grts.Species;
import viaduct.java.grts.Vehicle;

/** Unit tests for the universe module's Query field resolvers and node resolvers. */
final class QueryResolverUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private SpeciesRepository speciesRepository;
  private VehiclesRepository vehiclesRepository;
  private PlanetsRepository planetsRepository;

  @BeforeEach
  void setUp() {
    speciesRepository = new SpeciesRepository();
    vehiclesRepository = new VehiclesRepository();
    planetsRepository = new PlanetsRepository();
  }

  @Test
  void allPlanetsRespectsLimitAndMapsFields() {
    int limit = 4;
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllPlanets_Arguments>()
            .arguments(Query_AllPlanets_Arguments.builder(test.context()).limit(limit).build());

    List<Planet> result =
        test.runFieldResolver(new AllPlanetsQueryResolver(planetsRepository), inputs).join();

    assertThat(result).hasSize(limit);
    assertThat(result.get(0).getNameOrThrow()).isEqualTo("Tatooine");
  }

  @Test
  void allSpeciesRespectsLimitAndMapsFields() {
    int limit = 1;
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllSpecies_Arguments>()
            .arguments(Query_AllSpecies_Arguments.builder(test.context()).limit(limit).build());

    List<Species> result =
        test.runFieldResolver(new AllSpeciesQueryResolver(speciesRepository), inputs).join();

    assertThat(result).hasSize(limit);
    var ref = speciesRepository.findAll().get(0);
    assertThat(result.get(0).getNameOrThrow()).isEqualTo(ref.name());
  }

  @Test
  void allVehiclesRespectsLimitAndMapsFields() {
    int limit = 1;
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllVehicles_Arguments>()
            .arguments(Query_AllVehicles_Arguments.builder(test.context()).limit(limit).build());

    List<Vehicle> result =
        test.runFieldResolver(new AllVehiclesQueryResolver(vehiclesRepository), inputs).join();

    assertThat(result).hasSize(limit);
    var ref = vehiclesRepository.findAll().get(0);
    assertThat(result.get(0).getNameOrThrow()).isEqualTo(ref.name());
    assertThat(result.get(0).getModelOrThrow()).isEqualTo(ref.model());
  }

  @Test
  void vehicleByIdReturnsTheCorrectVehicleUsingNodeResolver() {
    var ref = vehiclesRepository.findAll().get(0);
    var inputs = new ResolverTestBase.NodeInputs<>(test.globalIDFor(Vehicle.Reflection, ref.id()));

    Vehicle result =
        test.runNodeResolver(new VehicleNodeResolver(vehiclesRepository), inputs).join();

    assertThat(result.getNameOrThrow()).isEqualTo(ref.name());
  }

  @Test
  void planetByIdReturnsTheCorrectPlanetUsingNodeResolver() {
    var inputs =
        List.of(new ResolverTestBase.NodeInputs<>(test.globalIDFor(Planet.Reflection, "1")));

    var result =
        test.runNodeBatchResolver(new PlanetNodeResolver(planetsRepository), inputs).join();

    assertThat(result).hasSize(1);
    assertThat(result.get(0).get().getNameOrThrow()).isEqualTo("Tatooine");
  }

  @Test
  void speciesByIdReturnsTheCorrectSpeciesUsingNodeResolver() {
    var ref = speciesRepository.findAll().get(0);
    var inputs =
        List.of(new ResolverTestBase.NodeInputs<>(test.globalIDFor(Species.Reflection, ref.id())));

    var result =
        test.runNodeBatchResolver(new SpeciesNodeQueryResolver(speciesRepository), inputs).join();

    assertThat(result).hasSize(1);
    assertThat(result.get(0).get().getNameOrThrow()).isEqualTo(ref.name());
  }
}
