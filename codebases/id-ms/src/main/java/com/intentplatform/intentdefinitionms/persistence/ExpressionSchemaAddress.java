package com.intentplatform.intentdefinitionms.persistence;

import java.net.URI;
import java.util.regex.Pattern;

/**
 * The address test of ID MS specification section 3.5, applied to the string only: nothing is
 * fetched or resolved.
 *
 * <p>The address is compared as written, without decoding or normalising. It must be the project
 * URL (with or without the default port 443) followed by {@code
 * /-/raw/<schema>-v<semver>/<schema>/<schema>.v<semver>.expression.schema.json}. {@code <schema>}
 * is one or more of the lower-case letters {@code a} to {@code z}, the digits {@code 0} to {@code
 * 9} and {@code -}, and {@code <semver>} is {@code MAJOR.MINOR.PATCH}, each part a whole number in
 * decimal digits with no leading zero, with no pre-release or build part. No accepted address can
 * therefore hold a space, a control character, a query, a fragment, a dot segment, a backslash or a
 * percent-encoding after the project path.
 *
 * <p>Repetition is checked by splitting on the separator, never by a repeated regex group, so the
 * cost stays linear in the length of the address.
 */
final class ExpressionSchemaAddress {

  private static final String RAW = "/-/raw/";
  private static final String FILE_SUFFIX = ".expression.schema.json";
  private static final Pattern SCHEMA_NAME = Pattern.compile("[a-z0-9-]++");
  private static final Pattern NUMBER = Pattern.compile("0|[1-9][0-9]*+");

  private final String prefix;
  private final String prefixWithPort;

  /** The project URL is already validated by the settings record. */
  ExpressionSchemaAddress(String projectUrl) {
    URI project = URI.create(projectUrl);
    String origin = "https://" + project.getHost();
    this.prefix = origin + project.getRawPath() + RAW;
    this.prefixWithPort = origin + ":443" + project.getRawPath() + RAW;
  }

  boolean matches(String address) {
    String file;
    if (address.startsWith(prefix)) {
      file = address.substring(prefix.length());
    } else if (address.startsWith(prefixWithPort)) {
      file = address.substring(prefixWithPort.length());
    } else {
      return false;
    }
    String[] segments = file.split("/", -1);
    if (segments.length != 3) {
      return false;
    }
    String tag = segments[0];
    String schema = segments[1];
    String tagStart = schema + "-v";
    if (!isSchemaName(schema) || !tag.startsWith(tagStart)) {
      return false;
    }
    String version = tag.substring(tagStart.length());
    return isSemanticVersion(version) && segments[2].equals(schema + ".v" + version + FILE_SUFFIX);
  }

  private static boolean isSchemaName(String schema) {
    return SCHEMA_NAME.matcher(schema).matches();
  }

  /** Three whole numbers without leading zeros; no pre-release and no build part. */
  private static boolean isSemanticVersion(String version) {
    String[] core = version.split("\\.", -1);
    return core.length == 3 && allMatch(core, NUMBER);
  }

  private static boolean allMatch(String[] parts, Pattern form) {
    for (String part : parts) {
      if (!form.matcher(part).matches()) {
        return false;
      }
    }
    return true;
  }
}
