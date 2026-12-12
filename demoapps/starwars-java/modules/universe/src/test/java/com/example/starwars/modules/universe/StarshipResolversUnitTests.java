package com.example.starwars.modules.universe;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.modules.universe.starships.models.StarshipsRepository;
import com.example.starwars.modules.universe.starships.queries.AllStarshipsQueryResolver;
import com.example.starwars.modules.universe.starships.resolvers.StarshipNodeResolver;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.grts.Query;
import viaduct.java.grts.Query_AllStarships_Arguments;
import viaduct.java.grts.Starship;

/** Unit tests for the resolvers of the Starship type. */
final class StarshipResolversUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private StarshipsRepository starshipsRepository;

  @BeforeEach
  void setUp() {
    starshipsRepository = new StarshipsRepository();
  }

  @Test
  void allStarshipsResolverReturnsDefaultPageSizeWhenLimitIsNotProvided() {
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllStarships_Arguments>()
            .arguments(Query_AllStarships_Arguments.builder(test.context()).build());

    List<Starship> result =
        test.runFieldResolver(new AllStarshipsQueryResolver(starshipsRepository), inputs).join();

    assertThat(result).hasSize(2);
  }

  @Test
  void allStarshipsResolverRespectsCustomLimitAndMapsFields() {
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllStarships_Arguments>()
            .arguments(Query_AllStarships_Arguments.builder(test.context()).limit(2).build());

    List<Starship> result =
        test.runFieldResolver(new AllStarshipsQueryResolver(starshipsRepository), inputs).join();

    assertThat(result).hasSize(2);
    assertThat(result.get(0).getNameOrThrow()).isEqualTo("Millennium Falcon");
  }

  @Test
  void starshipByIdReturnsTheCorrectStarshipUsingNodeResolver() {
    var inputs = new ResolverTestBase.NodeInputs<>(test.globalIDFor(Starship.Reflection, "1"));

    Starship result =
        test.runNodeResolver(new StarshipNodeResolver(starshipsRepository), inputs).join();

    assertThat(result.getNameOrThrow()).isEqualTo("Millennium Falcon");
    assertThat(result.getModelOrThrow()).isEqualTo("YT-1300 light freighter");
  }

  @Test
  void starshipByIdReturnsTheCorrectXWingUsingNodeResolver() {
    var inputs = new ResolverTestBase.NodeInputs<>(test.globalIDFor(Starship.Reflection, "2"));

    Starship result =
        test.runNodeResolver(new StarshipNodeResolver(starshipsRepository), inputs).join();

    assertThat(result.getNameOrThrow()).isEqualTo("X-wing");
    assertThat(result.getModelOrThrow()).isEqualTo("T-65 X-wing");
  }
}
