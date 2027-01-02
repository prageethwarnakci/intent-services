package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class XForwardedClientCertTest {

  @Test
  void oneElementHoldsTheUriAsAField() {
    String value = XForwardedClientCert.oneElement(XForwardedClientCert.GATEWAY_IDENTITY);

    assertThat(value).contains(";URI=" + XForwardedClientCert.GATEWAY_IDENTITY);
    assertThat(value).doesNotContain(",");
  }

  @Test
  void twoElementsAreSeparatedByOneComma() {
    String value =
        XForwardedClientCert.twoElements(
            XForwardedClientCert.GATEWAY_IDENTITY, XForwardedClientCert.OTHER_IDENTITY);

    assertThat(value.split(",")).hasSize(2);
    assertThat(value).contains(XForwardedClientCert.GATEWAY_IDENTITY);
    assertThat(value).contains(XForwardedClientCert.OTHER_IDENTITY);
  }

  @Test
  void aQuotedValueHoldsACommaAndASemicolonAsText() {
    String value = XForwardedClientCert.quotedCommaBeforeUri(XForwardedClientCert.GATEWAY_IDENTITY);

    assertThat(value).contains("\"CN=peer,O=a;b\"");
    assertThat(value).endsWith("URI=" + XForwardedClientCert.GATEWAY_IDENTITY);
  }

  @Test
  void theUnreadableValueHasAnUnterminatedQuote() {
    assertThat(XForwardedClientCert.unreadable().chars().filter(c -> c == '"').count()).isOdd();
  }

  @Test
  void aRepeatedHeaderKeepsBothValuesInOrder() {
    assertThat(XForwardedClientCert.repeated("a", "b")).containsExactly("a", "b");
  }

  @Test
  void theTwoUriFieldsAreInOneElement() {
    String value = XForwardedClientCert.twoUriFields("x", "y");

    assertThat(value).isEqualTo("URI=x;URI=y");
  }
}
