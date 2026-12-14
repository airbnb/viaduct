package com.example.starwars.modules.filmography;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.modules.filmography.films.models.FilmCastData;
import com.example.starwars.modules.filmography.films.models.FilmCharactersRepository;
import com.example.starwars.modules.filmography.films.resolvers.FilmCastDataResolver;
import com.example.starwars.modules.filmography.films.resolvers.FilmDisplayTitleResolver;
import com.example.starwars.modules.filmography.films.resolvers.FilmProductionDetailsResolver;
import com.example.starwars.modules.filmography.films.resolvers.FilmSummaryResolver;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.java.api.testing.ResolverTestBase;
import viaduct.java.api.types.Arguments;
import viaduct.java.grts.Film;
import viaduct.java.grts.Query;

/** Unit tests for the field resolvers of the Film type. */
final class FilmResolverUnitTests {
  private final ResolverTestBase test = new ResolverTestBase();
  private FilmCharactersRepository filmCharactersRepository;

  @BeforeEach
  void setUp() {
    filmCharactersRepository = new FilmCharactersRepository();
  }

  @Test
  void filmDisplayTitleResolverReturnsTitle() {
    Film film = Film.builder(test.context()).title("Star Wars: A New Hope").build();

    String result = test.runFieldResolver(new FilmDisplayTitleResolver(), inputs(film)).join();

    assertThat(result).isEqualTo("Star Wars: A New Hope");
  }

  @Test
  void filmSummaryResolverFormatsEpisodeTitleAndDirector() {
    Film film =
        Film.builder(test.context())
            .title("The Empire Strikes Back")
            .episodeID(5)
            .director("Irvin Kershner")
            .build();

    String result = test.runFieldResolver(new FilmSummaryResolver(), inputs(film)).join();

    assertThat(result).isEqualTo("Episode 5: The Empire Strikes Back (Directed by Irvin Kershner)");
  }

  @Test
  void filmProductionDetailsResolverFormatsProductionFields() {
    Film film =
        Film.builder(test.context())
            .title("Return of the Jedi")
            .director("Richard Marquand")
            .producers(List.of("Howard Kazanjian", "George Lucas", "Rick McCallum"))
            .releaseDate("1983-05-25")
            .build();

    String result = test.runFieldResolver(new FilmProductionDetailsResolver(), inputs(film)).join();

    assertThat(result)
        .isEqualTo(
            "Return of the Jedi was released on 1983-05-25, directed by Richard Marquand"
                + " and produced by Howard Kazanjian, George Lucas, Rick McCallum");
  }

  @Test
  void filmProductionDetailsResolverHandlesNullProducers() {
    Film film =
        Film.builder(test.context())
            .title("Rogue One")
            .director("Gareth Edwards")
            .producers(null)
            .releaseDate("2016-12-16")
            .build();

    String result = test.runFieldResolver(new FilmProductionDetailsResolver(), inputs(film)).join();

    assertThat(result)
        .isEqualTo(
            "Rogue One was released on 2016-12-16, directed by Gareth Edwards"
                + " and produced by Unknown producers");
  }

  @Test
  void filmCastDataResolverReturnsCharacterIdsFromRepository() {
    Film film =
        Film.builder(test.context())
            .id(test.globalIDFor(Film.Reflection, "1"))
            .title("A New Hope")
            .build();

    Object result =
        test.runFieldResolver(new FilmCastDataResolver(filmCharactersRepository), inputs(film))
            .join();

    assertThat(result).isEqualTo(new FilmCastData(List.of("1", "2", "3", "4", "5")));
  }

  private ResolverTestBase.FieldInputs<Film, Query, Arguments.NoArguments> inputs(Film film) {
    return new ResolverTestBase.FieldInputs<Film, Query, Arguments.NoArguments>().objectValue(film);
  }
}
