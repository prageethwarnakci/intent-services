package com.intentplatform.intentdefinitionms.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Properties under {@code intent.expression-schema}. {@code projectUrl} ({@code
 * INTENT_EXPRESSION_SCHEMA_PROJECT_URL}) is the schemas project that the activation address test
 * judges {@code expressionSpecification.iri} against (ID MS specification section 3.5). IC MS holds
 * the same value.
 *
 * <p>The default lives in the record, so every context that binds it gets it. The value must be an
 * {@code https} URL with a host and a project path, and without user information, a port other than
 * 443, a query, a fragment, a dot segment, a percent-encoding or a character a URI path cannot hold
 * (non-ASCII included); anything else stops start-up. Trailing slashes are dropped.
 */
@ConfigurationProperties(prefix = "intent.expression-schema")
public record ExpressionSchemaProperties(String projectUrl) {

  public static final String DEFAULT_PROJECT_URL =
      "https://git.example.com/example/group/ime/intents/intent-definition-schemas";

  private static final int HTTPS_PORT = 443;

  /** RFC 3986 {@code pchar} without percent-encoding, and the segment separator; ASCII only. */
  private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._~!$&'()*+,;=:@/-]++");

  public ExpressionSchemaProperties {
    projectUrl = projectUrl == null ? DEFAULT_PROJECT_URL : projectUrl;
    while (projectUrl.endsWith("/")) {
      projectUrl = projectUrl.substring(0, projectUrl.length() - 1);
    }
    URI uri = parse(projectUrl);
    boolean valid =
        uri != null
            && "https".equals(uri.getScheme())
            && uri.getHost() != null
            && uri.getRawUserInfo() == null
            && (uri.getPort() == -1 || uri.getPort() == HTTPS_PORT)
            && uri.getRawQuery() == null
            && uri.getRawFragment() == null
            && !uri.getRawPath().isEmpty()
            && PATH.matcher(uri.getRawPath()).matches()
            && uri.equals(uri.normalize());
    if (!valid) {
      // The value is left out on purpose: it may hold user information, and this message is logged.
      throw new IllegalArgumentException(
          "intent.expression-schema.project-url is not a usable https project URL: it needs a host"
              + " and a project path, and no user information, port other than 443, query, fragment,"
              + " dot segment, percent-encoding or character a URI path cannot hold.");
    }
  }

  /** {@code null} when unparseable: the parser's exception quotes the value, so it is not kept. */
  private static URI parse(String projectUrl) {
    try {
      return new URI(projectUrl);
    } catch (URISyntaxException exception) {
      return null;
    }
  }
}
