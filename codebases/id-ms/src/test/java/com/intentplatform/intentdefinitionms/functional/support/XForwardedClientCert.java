package com.intentplatform.intentdefinitionms.functional.support;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds {@code X-Forwarded-Client-Cert} header values for the gateway-call tests (OpenSpec change
 * {@code feat-1774-platform-binding-gateway-calls}). An element is a list of {@code key=value}
 * fields separated by semicolons; several elements are separated by commas; a value may be quoted
 * and then holds commas and semicolons as text. The builder writes what a test asks for and checks
 * nothing, so a test can also build a value that the service must not read as a gateway call.
 */
public final class XForwardedClientCert {

  /** The name of the header. */
  public static final String HEADER = "X-Forwarded-Client-Cert";

  /** A mesh identity that a test uses as the configured gateway identity. */
  public static final String GATEWAY_IDENTITY = "spiffe://cluster.local/ns/gateway/sa/tmf-gateway";

  /** A mesh identity of another workload. */
  public static final String OTHER_IDENTITY = "spiffe://cluster.local/ns/other/sa/other-peer";

  private XForwardedClientCert() {}

  /** One element with a {@code Hash} field and the given URI. */
  public static String element(String uri) {
    return "Hash=" + "0123456789abcdef".repeat(4) + ";URI=" + uri;
  }

  /** One element that holds only the URI field. */
  public static String uriOnly(String uri) {
    return "URI=" + uri;
  }

  /** The value of a request whose one element names {@code uri}. */
  public static String oneElement(String uri) {
    return element(uri);
  }

  /** Two elements, the first naming {@code first}, the second {@code second}. */
  public static String twoElements(String first, String second) {
    return element(first) + "," + element(second);
  }

  /** One element with two URI fields. */
  public static String twoUriFields(String first, String second) {
    return "URI=" + first + ";URI=" + second;
  }

  /** One element with no URI field. */
  public static String noUriField() {
    return "Hash=" + "0123456789abcdef".repeat(4) + ";Subject=\"CN=peer\"";
  }

  /**
   * One element whose subject is a quoted value holding a comma and a semicolon, followed by the
   * URI field; a reader that splits on every comma or semicolon sees the wrong fields.
   */
  public static String quotedCommaBeforeUri(String uri) {
    return "Subject=\"CN=peer,O=a;b\";URI=" + uri;
  }

  /** A quoted value that holds the gateway identity as text, while the real URI is another. */
  public static String gatewayIdentityOnlyInsideQuotes(String gatewayIdentity, String realUri) {
    return "Subject=\"x,URI=" + gatewayIdentity + "\";URI=" + realUri;
  }

  /** A value with an unterminated quote. */
  public static String unreadable() {
    return "URI=\"" + GATEWAY_IDENTITY;
  }

  /** The URI field with an empty value. */
  public static String emptyUri() {
    return "URI=";
  }

  /** The values of a repeated header, one per header line, in order. */
  public static List<String> repeated(String first, String second) {
    List<String> values = new ArrayList<>();
    values.add(first);
    values.add(second);
    return List.copyOf(values);
  }
}
