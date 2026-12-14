package com.example.starwars.modules.filmography;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.modules.filmography.characters.models.CharacterRepository;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterAppearanceDescriptionResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterDisplayNameResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterDisplaySummaryResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterFormattedDescriptionResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterNodeResolver;
import com.example.starwars.modules.filmography.characters.resolvers.CharacterStatsResolver;
import com.example.starwars.modules.filmography.characters.resolvers.ProfileFieldResolver;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.resolvers.FieldValue;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.api.types.Arguments;
import viaduct.java.grts.Character;
import viaduct.java.grts.Character_CharacterProfile_Arguments;
import viaduct.java.grts.Character_CharacterStats_Arguments;
import viaduct.java.grts.Character_FormattedDescription_Arguments;
import viaduct.java.grts.Query;
import viaduct.java.grts.Species;

/** Unit tests for the field resolvers and the node resolver of the Character type. */
final class CharacterResolverUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private CharacterRepository characterRepository;

  @BeforeEach
  void setUp() {
    characterRepository = new CharacterRepository();
  }

  // tag::field_resolver_example
  @Test
  void displayNameResolverReturnsNameCorrectly() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments>()
            .objectValue(Character.builder(test.context()).name("Leia Organa").build());

    String result = test.runFieldResolver(new CharacterDisplayNameResolver(), inputs).join();

    assertThat(result).isEqualTo("Leia Organa");
  }

  // end::field_resolver_example

  @Test
  void displaySummaryResolverReturnsFormattedNameAndBirthYear() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments>()
            .objectValue(
                Character.builder(test.context()).name("Darth Vader").birthYear("41.9BBY").build());

    String result = test.runFieldResolver(new CharacterDisplaySummaryResolver(), inputs).join();

    assertThat(result).isEqualTo("Darth Vader (41.9BBY)");
  }

  @Test
  void appearanceDescriptionResolverReturnsAppearanceString() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Arguments.NoArguments>()
            .objectValue(
                Character.builder(test.context())
                    .name("Obi-Wan Kenobi")
                    .eyeColor("blue")
                    .hairColor("gray")
                    .build());

    String result =
        test.runFieldResolver(new CharacterAppearanceDescriptionResolver(), inputs).join();

    assertThat(result).isEqualTo("Obi-Wan Kenobi has blue eyes and gray hair");
  }

  @Test
  void characterProfileResolverReturnsBasicProfileWhenDetailsNotIncluded() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Character_CharacterProfile_Arguments>()
            .arguments(Character_CharacterProfile_Arguments.builder(test.context()).build())
            .objectValue(Character.builder(test.context()).name("C-3PO").build());

    String result = test.runFieldResolver(new ProfileFieldResolver(), inputs).join();

    assertThat(result).isEqualTo("Character Profile: C-3PO (basic info only)");
  }

  @Test
  void characterStatsResolverReturnsFullStatsWhenInValidAgeRange() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Character_CharacterStats_Arguments>()
            .arguments(
                Character_CharacterStats_Arguments.builder(test.context())
                    .minAge(10)
                    .maxAge(100)
                    .build())
            .objectValue(
                Character.builder(test.context())
                    .name("Ahsoka Tano")
                    .birthYear("36BBY")
                    .height(170)
                    .species(Species.builder(test.context()).name("Togruta").build())
                    .build());

    String result = test.runFieldResolver(new CharacterStatsResolver(), inputs).join();

    assertThat(result)
        .isEqualTo(
            "Stats for Ahsoka Tano (Age range: 10-100), Born: 36BBY, Height: 170cm,"
                + " Species: Togruta");
  }

  @Test
  void characterStatsResolverStillShowsMinimalInfoForInvalidAgeRange() {
    var inputs =
        new ResolverTestBase.FieldInputs<Character, Query, Character_CharacterStats_Arguments>()
            .arguments(
                Character_CharacterStats_Arguments.builder(test.context())
                    .minAge(500)
                    .maxAge(1000)
                    .build())
            .objectValue(
                Character.builder(test.context())
                    .name("Yoda")
                    .birthYear("896BBY")
                    .height(66)
                    .species(Species.builder(test.context()).name("Yoda's species").build())
                    .build());

    String result = test.runFieldResolver(new CharacterStatsResolver(), inputs).join();

    assertThat(result)
        .isEqualTo(
            "Stats for Yoda (Age range: 500-1000), Born: 896BBY, Height: 66cm,"
                + " Species: Yoda's species");
  }

  // tag::field_resolver_with_arguments_example
  @Test
  void formattedDescriptionResolverReturnsFullDescriptionForDetailedFormat() {
    var inputs =
        new ResolverTestBase.FieldInputs<
                Character, Query, Character_FormattedDescription_Arguments>()
            .arguments(
                Character_FormattedDescription_Arguments.builder(test.context())
                    .format("detailed")
                    .build())
            .objectValue(
                Character.builder(test.context())
                    .name("Padmé Amidala")
                    .birthYear("46BBY")
                    .eyeColor("brown")
                    .hairColor("brown")
                    .build());

    String result =
        test.runFieldResolver(new CharacterFormattedDescriptionResolver(), inputs).join();

    assertThat(result).isEqualTo("Padmé Amidala (born 46BBY) - brown eyes, brown hair");
  }

  // end::field_resolver_with_arguments_example

  @Test
  void formattedDescriptionResolverReturnsYearOnly() {
    Character character =
        Character.builder(test.context()).name("Qui-Gon Jinn").birthYear("92BBY").build();

    String result =
        test.runFieldResolver(
                new CharacterFormattedDescriptionResolver(),
                formattedDescriptionInputs(character, "year-only"))
            .join();

    assertThat(result).isEqualTo("Qui-Gon Jinn (born 92BBY)");
  }

  @Test
  void formattedDescriptionResolverReturnsAppearanceOnly() {
    Character character =
        Character.builder(test.context()).name("Rey").eyeColor("hazel").hairColor("brown").build();

    String result =
        test.runFieldResolver(
                new CharacterFormattedDescriptionResolver(),
                formattedDescriptionInputs(character, "appearance-only"))
            .join();

    assertThat(result).isEqualTo("Rey - hazel eyes, brown hair");
  }

  @Test
  void formattedDescriptionResolverReturnsNameByDefault() {
    var inputs =
        new ResolverTestBase.FieldInputs<
                Character, Query, Character_FormattedDescription_Arguments>()
            .arguments(Character_FormattedDescription_Arguments.builder(test.context()).build())
            .objectValue(Character.builder(test.context()).name("BB-8").build());

    String result =
        test.runFieldResolver(new CharacterFormattedDescriptionResolver(), inputs).join();

    assertThat(result).isEqualTo("BB-8");
  }

  @Test
  void characterProfileResolverReturnsBasicProfileWhenIncludeDetailsIsFalse() {
    String result =
        test.runFieldResolver(new ProfileFieldResolver(), profileInputs(luke(), false)).join();

    assertThat(result).isEqualTo("Character Profile: Luke Skywalker (basic info only)");
  }

  @Test
  void characterProfileResolverReturnsFullProfileWhenIncludeDetailsIsTrue() {
    String result =
        test.runFieldResolver(new ProfileFieldResolver(), profileInputs(luke(), true)).join();

    assertThat(result)
        .isEqualTo("Character Profile: Luke Skywalker, Born: 19BBY, Height: 172cm, Mass: 77.0kg");
  }

  // tag::character_node_resolver_multiple_ids
  @Test
  void characterBatchNodeResolverResolvesMultipleIds() {
    List<ResolverTestBase.NodeInputs<Character>> inputs =
        Stream.of("1", "2")
            .map(id -> test.globalIDFor(Character.Reflection, id))
            .map(ResolverTestBase.NodeInputs::new)
            .toList();

    List<FieldValue<Character>> results =
        test.runNodeBatchResolver(new CharacterNodeResolver(characterRepository), inputs).join();

    assertThat(results)
        .extracting(result -> result.get().getNameOrThrow())
        .containsExactly("Luke Skywalker", "Princess Leia");
  }

  // end::character_node_resolver_multiple_ids

  private Character luke() {
    return Character.builder(test.context())
        .name("Luke Skywalker")
        .birthYear("19BBY")
        .height(172)
        .mass(77.0)
        .build();
  }

  private ResolverTestBase.FieldInputs<Character, Query, Character_CharacterProfile_Arguments>
      profileInputs(Character character, boolean includeDetails) {
    return new ResolverTestBase.FieldInputs<
            Character, Query, Character_CharacterProfile_Arguments>()
        .arguments(
            Character_CharacterProfile_Arguments.builder(test.context())
                .includeDetails(includeDetails)
                .build())
        .objectValue(character);
  }

  private ResolverTestBase.FieldInputs<Character, Query, Character_FormattedDescription_Arguments>
      formattedDescriptionInputs(Character character, String format) {
    return new ResolverTestBase.FieldInputs<
            Character, Query, Character_FormattedDescription_Arguments>()
        .arguments(
            Character_FormattedDescription_Arguments.builder(test.context()).format(format).build())
        .objectValue(character);
  }
}
