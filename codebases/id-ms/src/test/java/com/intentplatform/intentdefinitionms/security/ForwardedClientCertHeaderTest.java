package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The reader of one {@code X-Forwarded-Client-Cert} value (decision D2 of the OpenSpec change
 * {@code feat-1774-platform-binding-gateway-calls}). The request-level cases are in {@code
 * GatewayCallAuthenticationTest}; these pin the reader's own rules.
 */
class ForwardedClientCertHeaderTest {

  private static final String ID = XForwardedClientCert.GATEWAY_IDENTITY;

  @Test
  void theUriOfTheOneElementIsReturnedAsWritten() {
    assertThat(ForwardedClientCertHeader.uriOfSingleElement(XForwardedClientCert.oneElement(ID)))
        .contains(ID);
    assertThat(ForwardedClientCertHeader.uriOfSingleElement("URI=" + ID)).contains(ID);
  }

  @Test
  void aQuotedCommaOrSemicolonIsText() {
    assertThat(
            ForwardedClientCertHeader.uriOfSingleElement(
                XForwardedClientCert.quotedCommaBeforeUri(ID)))
        .contains(ID);
  }

  @Test
  void anEscapedQuoteInsideQuotesDoesNotCloseThem() {
    assertThat(ForwardedClientCertHeader.uriOfSingleElement("Subject=\"CN=a\\\",URI=x\";URI=" + ID))
        .contains(ID);
    // The escaped quote leaves the quote open to the end: unreadable.
    assertThat(ForwardedClientCertHeader.uriOfSingleElement("Subject=\"CN=a\\\";URI=" + ID))
        .isEmpty();
    assertThat(ForwardedClientCertHeader.uriOfSingleElement("Subject=\"CN=a\\")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ",",
        ";",
        "URI=",
        "URI",
        "=x",
        "URI=a;URI=b",
        "URI=a;Uri=b",
        "uri=a",
        "URI=a,URI=a",
        "URI=a;",
        "URI=\"a"
      })
  void aValueThatDoesNotNameExactlyOnePeerNamesNone(String value) {
    assertThat(ForwardedClientCertHeader.uriOfSingleElement(value)).isEmpty();
  }

  @Test
  void noValueNamesNoPeer() {
    assertThat(ForwardedClientCertHeader.uriOfSingleElement(null)).isEmpty();
  }
}
