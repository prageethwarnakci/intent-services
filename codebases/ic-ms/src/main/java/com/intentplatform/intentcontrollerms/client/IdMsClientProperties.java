package com.intentplatform.intentcontrollerms.client;

import com.intentplatform.intentcontrollerms.authorization.GroupIdSyntax;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * {@code serviceJwt*} fields configure the shared static secret IC MS uses to mint its own
 * short-lived Bearer JWT when calling ID MS's JWT-authenticated {@code GET
 * intentSpecification/{id}} route (see {@link IdMsSpecificationLookupClient}). This is a known,
 * temporary trust mechanism -- both services currently share a symmetric secret out of band. It is
 * intended to be replaced with mTLS-based service-to-service trust; see
 * ic-ms/ic_ms_specification.md section 26 and the audit-and-traceability "gaps to carry forward"
 * entry for the tracked follow-up.
 *
 * <p>{@code groupId} ({@code intent.id-ms.group-id}, environment variable {@code
 * INTENT_ID_MS_GROUP_ID}) is the group IC MS asserts on the specification lookup, defaulting to
 * {@code platform-ic-ms}. A value outside the group id syntax stops start-up. This record only
 * carries the setting.
 */
@ConfigurationProperties(prefix = "intent.id-ms")
public record IdMsClientProperties(
    String baseUrl,
    Duration activeSpecificationCacheTtl,
    String serviceJwtSecret,
    String serviceJwtIssuer,
    String serviceJwtAudience,
    String serviceJwtRole,
    String groupId) {

  private static final int MIN_HS256_SECRET_BYTES = 32;

  /** The group IC MS asserts on the specification lookup when none is configured. */
  static final String DEFAULT_GROUP_ID = "platform-ic-ms";

  /**
   * The constructor from before {@code groupId} existed: the lookup group is the default. Kept so
   * existing callers compile unchanged.
   */
  public IdMsClientProperties(
      String baseUrl,
      Duration activeSpecificationCacheTtl,
      String serviceJwtSecret,
      String serviceJwtIssuer,
      String serviceJwtAudience,
      String serviceJwtRole) {
    this(
        baseUrl,
        activeSpecificationCacheTtl,
        serviceJwtSecret,
        serviceJwtIssuer,
        serviceJwtAudience,
        serviceJwtRole,
        null);
  }

  // Two public constructors leave Spring Boot with no constructor to bind; this one is named.
  @ConstructorBinding
  public IdMsClientProperties {
    baseUrl = baseUrl == null || baseUrl.isBlank() ? "http://localhost:8080" : baseUrl;
    activeSpecificationCacheTtl =
        activeSpecificationCacheTtl == null ? Duration.ofMinutes(5) : activeSpecificationCacheTtl;
    if (serviceJwtSecret == null || serviceJwtSecret.isBlank()) {
      throw new IllegalArgumentException(
          "intent.id-ms.service-jwt-secret is required outside the local profile");
    }
    if (serviceJwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_HS256_SECRET_BYTES) {
      throw new IllegalArgumentException(
          "intent.id-ms.service-jwt-secret must be at least "
              + MIN_HS256_SECRET_BYTES
              + " bytes (UTF-8) for HS256 signing");
    }
    if (serviceJwtIssuer == null || serviceJwtIssuer.isBlank()) {
      throw new IllegalArgumentException(
          "intent.id-ms.service-jwt-issuer is required outside the local profile");
    }
    if (serviceJwtAudience == null || serviceJwtAudience.isBlank()) {
      throw new IllegalArgumentException(
          "intent.id-ms.service-jwt-audience is required outside the local profile");
    }
    serviceJwtRole = serviceJwtRole == null || serviceJwtRole.isBlank() ? "devops" : serviceJwtRole;
    // A blank value is an unset one, as for the settings above. The value is kept as given: it is
    // valid after ASCII lower-casing, and the receiving side folds the header the same way.
    groupId = groupId == null || groupId.isBlank() ? DEFAULT_GROUP_ID : groupId;
    if (!GroupIdSyntax.isValid(groupId)) {
      // The value is not echoed: it is operator input and may carry control characters.
      throw new IllegalArgumentException(
          "intent.id-ms.group-id must be 2 to 128 letters, digits, '.', '_' or '-', starting with"
              + " a letter or digit");
    }
  }
}
