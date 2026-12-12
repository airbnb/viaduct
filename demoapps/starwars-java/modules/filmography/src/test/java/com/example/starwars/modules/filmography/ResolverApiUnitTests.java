package com.example.starwars.modules.filmography;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.starwars.common.SecurityAccessContext;
import com.example.starwars.modules.filmography.characters.models.CharacterFilmsRepository;
import com.example.starwars.modules.filmography.characters.models.CharacterRepository;
import com.example.starwars.modules.filmography.characters.mutations.CreateCharacterMutation;
import com.example.starwars.modules.filmography.characters.mutations.DeleteCharacterMutation;
import com.example.starwars.modules.filmography.characters.mutations.UpdateCharacterNameMutation;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterFilmCountResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterRichSummaryResolver;
import com.example.starwars.modules.filmography.films.models.FilmCharactersRepository;
import com.example.starwars.modules.filmography.films.models.FilmsRepository;
import com.example.starwars.modules.filmography.films.mutations.AddCharacterToFilmMutation;
import com.example.starwars.modules.filmography.films.resolvers.FilmMainCharactersResolver;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.resolvers.FieldValue;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.api.types.Arguments;
import viaduct.java.grts.AddCharacterToFilmInput;
import viaduct.java.grts.AddCharacterToFilmPayload;
import viaduct.java.grts.Character;
import viaduct.java.grts.CreateCharacterInput;
import viaduct.java.grts.Film;
import viaduct.java.grts.Mutation;
import viaduct.java.grts.Mutation_AddCharacterToFilm_Arguments;
import viaduct.java.grts.Mutation_CreateCharacter_Arguments;
import viaduct.java.grts.Mutation_DeleteCharacter_Arguments;
import viaduct.java.grts.Mutation_UpdateCharacterName_Arguments;
import viaduct.java.grts.Planet;
import viaduct.java.grts.Query;

/**
 * Tests for the testing APIs not covered by the per-resolver unit tests: {@code
 * runFieldBatchResolver} (batch field resolvers) and {@code runMutationFieldResolver} (mutation
 * resolvers).
 */
final class ResolverApiUnitTests {
  private static final Map<String, Object> ADMIN_REQUEST_CONTEXT =
      Map.of(SecurityAccessContext.REQUEST_CONTEXT_KEY, new SecurityAccessContext("admin"));

  private final ResolverTestBase test = new ResolverTestBase();
  private CharacterRepository characterRepository;
  private CharacterFilmsRepository characterFilmsRepository;
  private FilmCharactersRepository filmCharactersRepository;
  private FilmsRepository filmsRepository;

  @BeforeEach
  void setUp() {
    characterRepository = new CharacterRepository();
    characterFilmsRepository = new CharacterFilmsRepository();
    filmCharactersRepository = new FilmCharactersRepository();
    filmsRepository = new FilmsRepository();
  }

  // tag::field_batch_resolver_example
  @Test
  void runFieldBatchResolverReturnsFilmCountForEachCharacterInBatch() {
    List<ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments>> inputs =
        characterRepository.findAll().stream()
            .limit(3)
            .map(character -> characterInputs(characterWithId(character.id())))
            .toList();

    List<FieldValue<Integer>> results =
        test.runFieldBatchResolver(new CharacterFilmCountResolver(characterFilmsRepository), inputs)
            .join();

    assertThat(results).hasSize(3);
    assertThat(results).allSatisfy(value -> assertThat(value.get()).isEqualTo(3));
  }

  // end::field_batch_resolver_example

  @Test
  void runFieldBatchResolverReturnsZeroFilmCountForUnknownCharacter() {
    List<FieldValue<Integer>> results =
        test.runFieldBatchResolver(
                new CharacterFilmCountResolver(characterFilmsRepository),
                List.of(characterInputs(characterWithId("999"))))
            .join();

    assertThat(results).hasSize(1);
    assertThat(results.get(0).get()).isEqualTo(0);
  }

  @Test
  void runFieldBatchResolverReturnsRichSummaryForMultipleCharacters() {
    var luke = characterRepository.findAll().get(0);
    var leia = characterRepository.findAll().get(1);
    var inputs =
        List.of(
            characterInputs(
                Character.builder(test.context())
                    .id(test.globalIDFor(Character.Reflection, luke.id()))
                    .name(luke.name())
                    .birthYear(luke.birthYear())
                    .homeworld(Planet.builder(test.context()).name("Tatooine").build())
                    .build()),
            characterInputs(
                Character.builder(test.context())
                    .id(test.globalIDFor(Character.Reflection, leia.id()))
                    .name(leia.name())
                    .birthYear(leia.birthYear())
                    .homeworld(null)
                    .build()));

    List<FieldValue<String>> results =
        test.runFieldBatchResolver(
                new CharacterRichSummaryResolver(characterFilmsRepository), inputs)
            .join();

    assertThat(results.stream().map(FieldValue::get))
        .containsExactly(
            "Luke Skywalker (19BBY) from Tatooine, appears in 3 films",
            "Princess Leia (19BBY) from Unknown world, appears in 3 films");
  }

  @Test
  void runFieldBatchResolverForFilmMainCharactersResolverReturnsCharactersPerFilm() {
    List<ResolverTestBase.FieldInputs<Film, Query, Arguments.NoArguments>> inputs =
        filmsRepository.getAllFilms().stream()
            .limit(2)
            .map(
                film ->
                    new ResolverTestBase.FieldInputs<Film, Query, Arguments.NoArguments>()
                        .objectValue(
                            Film.builder(test.context())
                                .id(test.globalIDFor(Film.Reflection, film.id()))
                                .build()))
            .toList();

    List<FieldValue<List<Character>>> results =
        test.runFieldBatchResolver(
                new FilmMainCharactersResolver(characterRepository, filmCharactersRepository),
                inputs)
            .join();

    assertThat(results).hasSize(2);
    assertThat(results).allSatisfy(value -> assertThat(value.get()).hasSize(5));
  }

  // tag::mutation_resolver_example
  @Test
  void runMutationFieldResolverCreateCharacterCreatesAndReturnsNewCharacter() {
    var inputs =
        new ResolverTestBase.FieldInputs<Mutation, Query, Mutation_CreateCharacter_Arguments>()
            .requestContext(ADMIN_REQUEST_CONTEXT)
            .arguments(
                Mutation_CreateCharacter_Arguments.builder(test.context())
                    .input(
                        CreateCharacterInput.builder(test.context())
                            .name("Ahsoka Tano")
                            .birthYear("36BBY")
                            .build())
                    .build());

    Character result =
        test.runMutationFieldResolver(new CreateCharacterMutation(characterRepository), inputs)
            .join();

    assertThat(result.getNameOrThrow()).isEqualTo("Ahsoka Tano");
    assertThat(result.getBirthYearOrThrow()).isEqualTo("36BBY");
  }

  // end::mutation_resolver_example

  @Test
  void runMutationFieldResolverCreateCharacterThrowsWhenAccessDenied() {
    // No request context, so the resolver sees a caller without admin access.
    var inputs =
        new ResolverTestBase.FieldInputs<Mutation, Query, Mutation_CreateCharacter_Arguments>()
            .arguments(
                Mutation_CreateCharacter_Arguments.builder(test.context())
                    .input(CreateCharacterInput.builder(test.context()).name("Palpatine").build())
                    .build());

    assertThatThrownBy(
            () ->
                test.runMutationFieldResolver(
                        new CreateCharacterMutation(characterRepository), inputs)
                    .join())
        .hasCauseInstanceOf(SecurityException.class);
  }

  @Test
  void runMutationFieldResolverUpdateCharacterNameRenamesExistingCharacter() {
    var character = characterRepository.findAll().get(0);

    Character result =
        test.runMutationFieldResolver(
                new UpdateCharacterNameMutation(characterRepository),
                updateNameInputs(character.id(), "Anakin Skywalker"))
            .join();

    assertThat(result.getNameOrThrow()).isEqualTo("Anakin Skywalker");
  }

  @Test
  void runMutationFieldResolverUpdateCharacterNameThrowsForUnknownId() {
    assertThatThrownBy(
            () ->
                test.runMutationFieldResolver(
                        new UpdateCharacterNameMutation(characterRepository),
                        updateNameInputs("999", "Nobody"))
                    .join())
        .hasCauseInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void runMutationFieldResolverDeleteCharacterRemovesCharacterAndReturnsTrue() {
    var character = characterRepository.findAll().get(0);
    var inputs =
        new ResolverTestBase.FieldInputs<Mutation, Query, Mutation_DeleteCharacter_Arguments>()
            .requestContext(ADMIN_REQUEST_CONTEXT)
            .arguments(
                Mutation_DeleteCharacter_Arguments.builder(test.context())
                    .id(test.globalIDFor(Character.Reflection, character.id()))
                    .build());

    Boolean result =
        test.runMutationFieldResolver(
                new DeleteCharacterMutation(
                    characterRepository, characterFilmsRepository, filmCharactersRepository),
                inputs)
            .join();

    assertThat(result).isTrue();
    assertThat(characterRepository.findById(character.id())).isNull();
  }

  @Test
  void runMutationFieldResolverAddCharacterToFilmLinksCharacterToFilm() {
    // Use a character not yet in film 1: add a fresh one first.
    var newCharacter =
        characterRepository.add(
            new com.example.starwars.modules.filmography.characters.models.Character(
                "", "Wedge Antilles", "21BBY", "brown", "male", "brown", 170, 77f, null, null));
    var inputs =
        new ResolverTestBase.FieldInputs<Mutation, Query, Mutation_AddCharacterToFilm_Arguments>()
            .requestContext(ADMIN_REQUEST_CONTEXT)
            .arguments(
                Mutation_AddCharacterToFilm_Arguments.builder(test.context())
                    .input(
                        AddCharacterToFilmInput.builder(test.context())
                            .filmId(test.globalIDFor(Film.Reflection, "1"))
                            .characterId(test.globalIDFor(Character.Reflection, newCharacter.id()))
                            .build())
                    .build());

    AddCharacterToFilmPayload result =
        test.runMutationFieldResolver(
                new AddCharacterToFilmMutation(
                    characterFilmsRepository,
                    filmCharactersRepository,
                    filmsRepository,
                    characterRepository),
                inputs)
            .join();

    assertThat(result.getFilmOrThrow().getIdOrThrow().getInternalID()).isEqualTo("1");
    assertThat(result.getCharacterOrThrow().getNameOrThrow()).isEqualTo("Wedge Antilles");
  }

  private Character characterWithId(String id) {
    return Character.builder(test.context()).id(test.globalIDFor(Character.Reflection, id)).build();
  }

  private ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments> characterInputs(
      Character character) {
    return new ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments>()
        .objectValue(character);
  }

  private ResolverTestBase.FieldInputs<Mutation, Query, Mutation_UpdateCharacterName_Arguments>
      updateNameInputs(String id, String name) {
    return new ResolverTestBase.FieldInputs<
            Mutation, Query, Mutation_UpdateCharacterName_Arguments>()
        .requestContext(ADMIN_REQUEST_CONTEXT)
        .arguments(
            Mutation_UpdateCharacterName_Arguments.builder(test.context())
                .id(test.globalIDFor(Character.Reflection, id))
                .name(name)
                .build());
  }
}
