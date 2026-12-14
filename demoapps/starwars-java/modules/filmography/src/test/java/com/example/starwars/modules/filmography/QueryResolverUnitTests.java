package com.example.starwars.modules.filmography;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.starwars.modules.filmography.characters.models.CharacterRepository;
import com.example.starwars.modules.filmography.characters.queries.AllCharactersConnectionQueryResolver;
import com.example.starwars.modules.filmography.characters.queries.AllCharactersQueryResolver;
import com.example.starwars.modules.filmography.characters.queries.SearchCharacterQueryResolver;
import com.example.starwars.modules.filmography.films.models.FilmsRepository;
import com.example.starwars.modules.filmography.films.queries.AllFilmsQueryResolver;
import com.example.starwars.modules.filmography.films.resolvers.FilmNodeResolver;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.errors.UnsetFieldException;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.grts.Character;
import viaduct.java.grts.CharacterSearchInput;
import viaduct.java.grts.CharactersConnection;
import viaduct.java.grts.Film;
import viaduct.java.grts.Query;
import viaduct.java.grts.Query_AllCharactersConnection_Arguments;
import viaduct.java.grts.Query_AllCharacters_Arguments;
import viaduct.java.grts.Query_AllFilms_Arguments;
import viaduct.java.grts.Query_SearchCharacter_Arguments;

/** Unit tests for the filmography module's Query field resolvers and node resolvers. */
final class QueryResolverUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private CharacterRepository characterRepository;
  private FilmsRepository filmsRepository;

  @BeforeEach
  void setUp() {
    characterRepository = new CharacterRepository();
    filmsRepository = new FilmsRepository();
  }

  @Test
  void searchCharacterByNameReturnsAMatchingCharacter() {
    var reference = characterRepository.findAll().get(0);
    var inputs =
        searchInputs(
            CharacterSearchInput.builder(test.context())
                .byName(reference.name().substring(0, 2))
                .build());

    Character result =
        test.runFieldResolver(new SearchCharacterQueryResolver(characterRepository), inputs).join();

    assertThat(result.getNameOrThrow()).isEqualTo(reference.name());
    assertThat(result.getBirthYearOrThrow()).isEqualTo(reference.birthYear());
  }

  @Test
  void searchCharacterByIdReturnsExactCharacter() {
    var reference = characterRepository.findAll().get(0);
    var inputs =
        searchInputs(
            CharacterSearchInput.builder(test.context())
                .byId(test.globalIDFor(Character.Reflection, reference.id()))
                .build());

    Character result =
        test.runFieldResolver(new SearchCharacterQueryResolver(characterRepository), inputs).join();

    assertThat(result.getNameOrThrow()).isEqualTo(reference.name());
  }

  @Test
  void allCharactersRespectsLimitAndMapsFields() {
    int limit = 3;
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllCharacters_Arguments>()
            .arguments(Query_AllCharacters_Arguments.builder(test.context()).limit(limit).build());

    List<Character> result =
        test.runFieldResolver(new AllCharactersQueryResolver(characterRepository), inputs).join();

    assertThat(result).hasSize(limit);
    var reference = characterRepository.findAll().get(0);
    assertThat(result.get(0).getNameOrThrow()).isEqualTo(reference.name());
    assertThat(result.get(0).getBirthYearOrThrow()).isEqualTo(reference.birthYear());
  }

  @Test
  void allFilmsRespectsLimitAndReturnsNodeReferences() {
    int limit = 2;
    var inputs =
        new ResolverTestBase.FieldInputs<Query, Query, Query_AllFilms_Arguments>()
            .arguments(Query_AllFilms_Arguments.builder(test.context()).limit(limit).build());

    List<Film> result =
        test.runFieldResolver(new AllFilmsQueryResolver(filmsRepository), inputs).join();

    assertThat(result).hasSize(limit);
    var reference = filmsRepository.getAllFilms().get(0);
    assertThat(result.get(0).getIdOrThrow().getInternalID()).isEqualTo(reference.id());
    assertThatThrownBy(() -> result.get(0).getTitleOrThrow())
        .isInstanceOf(UnsetFieldException.class);
  }

  // tag::test_node_resolver_example
  @Test
  void filmByIdReturnsTheCorrectFilmUsingNodeResolver() {
    var reference = filmsRepository.getAllFilms().get(0);
    var inputs =
        new ResolverTestBase.NodeInputs<>(test.globalIDFor(Film.Reflection, reference.id()));

    Film result = test.runNodeResolver(new FilmNodeResolver(filmsRepository), inputs).join();

    assertThat(result.getTitleOrThrow()).isEqualTo(reference.title());
    assertThat(result.getOpeningCrawlOrThrow()).isEqualTo(reference.openingCrawl());
  }

  // end::test_node_resolver_example

  @Test
  void allCharactersConnectionPaginatesForwardAndReportsCorrectPageInfo() {
    var resolver = new AllCharactersConnectionQueryResolver(characterRepository);

    // Request the first 3 of 5 characters.
    CharactersConnection firstPage =
        test.runFieldResolver(
                resolver,
                connectionInputs(
                    Query_AllCharactersConnection_Arguments.builder(test.context())
                        .first(3)
                        .build()))
            .join();

    assertThat(firstPage.getEdgesOrThrow()).hasSize(3);
    String endCursor = firstPage.getEdgesOrThrow().get(2).getCursorOrThrow();
    assertThat(endCursor).isNotNull();

    // Request the next 3 after endCursor; only 2 characters remain.
    CharactersConnection secondPage =
        test.runFieldResolver(
                resolver,
                connectionInputs(
                    Query_AllCharactersConnection_Arguments.builder(test.context())
                        .first(3)
                        .after(endCursor)
                        .build()))
            .join();

    assertThat(secondPage.getEdgesOrThrow()).hasSize(2);
  }

  private ResolverTestBase.FieldInputs<Query, Query, Query_SearchCharacter_Arguments> searchInputs(
      CharacterSearchInput search) {
    return new ResolverTestBase.FieldInputs<Query, Query, Query_SearchCharacter_Arguments>()
        .arguments(Query_SearchCharacter_Arguments.builder(test.context()).search(search).build());
  }

  private ResolverTestBase.FieldInputs<Query, Query, Query_AllCharactersConnection_Arguments>
      connectionInputs(Query_AllCharactersConnection_Arguments arguments) {
    return new ResolverTestBase.FieldInputs<Query, Query, Query_AllCharactersConnection_Arguments>()
        .arguments(arguments);
  }
}
