package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * PostgreSQL in the deployed profiles (OpenSpec change {@code cache-refresh-at-lifecycle}, task
 * 2.4; ADR-020): TLS with full server verification whatever the URL held in the secret says. A port
 * of the id-ms test, with the same mechanism.
 *
 * <p>The mechanism the service must use: Hikari data-source properties in {@code
 * application-prod.yml}, {@code spring.datasource.hikari.data-source-properties.sslmode:
 * verify-full} and {@code ...sslrootcert} bound to the platform trust file setting {@code
 * INTENT_DATASOURCE_SSL_ROOT_CERT} (the placeholder is not resolved here, so the test reads the
 * text the profile holds). The local profile (an in-memory database, no TLS) stays as it is, and so
 * does the kind profile, which has no TLS parameters (its own test covers that).
 */
class ProdDatasourceTlsPropertiesTest {

  private static final String DATA_SOURCE_PROPERTIES =
      "spring.datasource.hikari.data-source-properties";

  @Test
  @DisplayName("ADR-020: the prod profile sets the Hikari data-source property sslmode=verify-full")
  void prodProfileRequiresServerVerifiedTls() throws IOException {
    Map<String, String> dataSourceProperties = dataSourceProperties("application-prod.yml");

    assertThat(dataSourceProperties).containsEntry("sslmode", "verify-full");
  }

  @Test
  @DisplayName(
      "ADR-020: the prod profile takes the trust file from the platform setting"
          + " INTENT_DATASOURCE_SSL_ROOT_CERT")
  void prodProfileTrustsThePlatformTrustFile() throws IOException {
    Map<String, String> dataSourceProperties = dataSourceProperties("application-prod.yml");

    assertThat(dataSourceProperties)
        .extractingByKey("sslrootcert")
        .asString()
        .contains("INTENT_DATASOURCE_SSL_ROOT_CERT");
  }

  @Test
  @DisplayName(
      "guard (passes today): the local profile keeps its in-memory database and no sslmode")
  void localProfileIsUnchanged() throws IOException {
    Map<String, String> dataSourceProperties = dataSourceProperties("application-local.yml");
    Binder binder = binder("application-local.yml");

    assertThat(dataSourceProperties).doesNotContainKey("sslmode");
    assertThat(binder.bind("spring.datasource.url", String.class).orElse(""))
        .startsWith("jdbc:h2:mem:");
    assertThat(binder.bind("spring.datasource.driver-class-name", String.class).orElse(""))
        .isEqualTo("org.h2.Driver");
  }

  private static Map<String, String> dataSourceProperties(String resource) throws IOException {
    return binder(resource)
        .bind(DATA_SOURCE_PROPERTIES, Bindable.mapOf(String.class, String.class))
        .orElse(Map.of());
  }

  private static Binder binder(String resource) throws IOException {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader().load(resource, new ClassPathResource(resource));
    return new Binder(ConfigurationPropertySources.from(sources));
  }
}
