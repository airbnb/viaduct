package com.example.starwars.service.viaduct;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.starwars.common.ExternalDataClient;
import com.example.starwars.modules.filmography.FilmArchiveClient;
import com.example.starwars.modules.universe.UniverseCatalogClient;
import io.micronaut.context.BeanContext;
import io.micronaut.context.annotation.Prototype;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import viaduct.service.api.spi.CodeInjector;

final class MicronautTenantModuleInjectorFactoryTest {
  private BeanContext beanContext;
  private MicronautTenantModuleInjectorFactory factory;

  @BeforeEach
  void setUp() {
    beanContext = BeanContext.run();
    factory = new MicronautTenantModuleInjectorFactory(beanContext);
  }

  @AfterEach
  void tearDown() {
    beanContext.close();
  }

  @Test
  void bootstrapResolvesABeanWhoseQualifiedDependencyIsBoundByANamedImplementation()
      throws InterruptedException {
    CodeInjector injector = bootstrap("filmography");

    ExternalDataClient client = injector.getProvider(FilmographyClientHolder.class).get().client;

    assertThat(client).isInstanceOf(FilmArchiveClient.class);
    assertThat(client.fetchData("42")).isEqualTo("film-archive-service:42");
  }

  @Test
  void eachTenantsQualifiedDependencyResolvesToADistinctInstanceForTheSameRequestedType()
      throws InterruptedException {
    CodeInjector injector = bootstrap("filmography");

    ExternalDataClient filmographyClient =
        injector.getProvider(FilmographyClientHolder.class).get().client;
    ExternalDataClient universeClient =
        injector.getProvider(UniverseClientHolder.class).get().client;

    assertThat(filmographyClient).isInstanceOf(FilmArchiveClient.class);
    assertThat(universeClient).isInstanceOf(UniverseCatalogClient.class);
    assertThat(filmographyClient).isNotSameAs(universeClient);
  }

  @Test
  void bootstrapReturnsTheSameInjectorForEveryTenant() throws InterruptedException {
    assertThat(bootstrap("filmography")).isSameAs(bootstrap("universe"));
  }

  // TenantModuleInjectorFactory.bootstrap is a Kotlin suspend function.
  private CodeInjector bootstrap(String tenantName) throws InterruptedException {
    return BuildersKt.runBlocking(
        EmptyCoroutineContext.INSTANCE,
        (scope, continuation) -> factory.bootstrap(tenantName, null, continuation));
  }

  /** A stand-in resolver-shaped bean that requires the filmography-qualified client. */
  @Prototype
  static final class FilmographyClientHolder {
    final ExternalDataClient client;

    @Inject
    FilmographyClientHolder(@Named("filmography") ExternalDataClient client) {
      this.client = client;
    }
  }

  /** A stand-in resolver-shaped bean that requires the universe-qualified client. */
  @Prototype
  static final class UniverseClientHolder {
    final ExternalDataClient client;

    @Inject
    UniverseClientHolder(@Named("universe") ExternalDataClient client) {
      this.client = client;
    }
  }
}
