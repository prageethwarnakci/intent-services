package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.DescribeKeyRequest;
import software.amazon.awssdk.services.kms.model.DescribeKeyResponse;
import software.amazon.awssdk.services.kms.model.DisabledException;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.NotFoundException;

/** The KMS implementations of the two key sources, against a stubbed SDK client. */
class KmsServiceKeySourcesTest {

  private static final String KID = ServiceEs256Tokens.KID_GREEN;

  private final KmsClient client = mock(KmsClient.class);

  private static KmsException kms(int status, String code) {
    return (KmsException)
        KmsException.builder()
            .statusCode(status)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
            .message(code)
            .build();
  }

  private void getPublicKeyThrows(RuntimeException failure) {
    when(client.getPublicKey(any(Consumer.class))).thenThrow(failure);
  }

  private void getPublicKeyReturns(byte[] der) {
    when(client.getPublicKey(any(Consumer.class)))
        .thenReturn(GetPublicKeyResponse.builder().publicKey(SdkBytes.fromByteArray(der)).build());
  }

  private PublicKeyLookup lookup() {
    return new KmsServicePublicKeySource(client).publicKeyFor(KID);
  }

  @Test
  @DisplayName("KMS public key: a P-256 SPKI answer is parsed to the public key")
  void aP256KeyIsFound() {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();
    getPublicKeyReturns(pair.getPublic().getEncoded());

    PublicKeyLookup result = lookup();

    assertThat(result.outcome()).isEqualTo(PublicKeyLookup.Outcome.FOUND);
    assertThat(result.key().getEncoded()).isEqualTo(pair.getPublic().getEncoded());
  }

  @Test
  @DisplayName("KMS public key: the key id is the one asked for")
  void theRequestCarriesTheKeyId() {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();
    org.mockito.ArgumentCaptor<Consumer<GetPublicKeyRequest.Builder>> captor =
        org.mockito.ArgumentCaptor.forClass(Consumer.class);
    when(client.getPublicKey(captor.capture()))
        .thenReturn(
            GetPublicKeyResponse.builder()
                .publicKey(SdkBytes.fromByteArray(pair.getPublic().getEncoded()))
                .build());

    lookup();

    GetPublicKeyRequest.Builder builder = GetPublicKeyRequest.builder();
    captor.getValue().accept(builder);
    assertThat(builder.build().keyId()).isEqualTo(KID);
  }

  @Test
  @DisplayName("KMS public key: NotFound is rejectable")
  void notFoundIsRejectable() {
    getPublicKeyThrows(NotFoundException.builder().message("no such key").build());
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.REJECTABLE);
  }

  @Test
  @DisplayName("KMS public key: AccessDenied is rejectable")
  void accessDeniedIsRejectable() {
    getPublicKeyThrows(kms(400, "AccessDeniedException"));
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.REJECTABLE);
  }

  @Test
  @DisplayName("KMS public key: a disabled key is rejectable")
  void aDisabledKeyIsRejectable() {
    getPublicKeyThrows(DisabledException.builder().message("disabled").build());
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.REJECTABLE);
  }

  @Test
  @DisplayName("KMS public key: throttling is not rememberable")
  void throttlingIsNotRememberable() {
    getPublicKeyThrows(kms(400, "ThrottlingException"));
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
  }

  @Test
  @DisplayName("KMS public key: a time-out is not rememberable")
  void aTimeoutIsNotRememberable() {
    getPublicKeyThrows(SdkClientException.create("Unable to execute HTTP request: timed out"));
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
  }

  @Test
  @DisplayName("KMS public key: a server error is not rememberable")
  void aServerErrorIsNotRememberable() {
    getPublicKeyThrows(kms(503, "KMSInternalException"));
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
  }

  @Test
  @DisplayName("KMS public key: any other failure is not rememberable")
  void anyOtherFailureIsNotRememberable() {
    getPublicKeyThrows(new IllegalStateException("boom"));
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
  }

  @Test
  @DisplayName("KMS public key: a key that is not P-256 is not usable")
  void aKeyThatIsNotP256IsNotUsable() throws Exception {
    for (String curve : new String[] {"secp384r1", "secp256k1"}) {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      try {
        generator.initialize(new ECGenParameterSpec(curve));
      } catch (java.security.InvalidAlgorithmParameterException unavailable) {
        continue;
      }
      getPublicKeyReturns(generator.generateKeyPair().getPublic().getEncoded());
      assertThat(lookup().foundKey()).as(curve).isEmpty();
    }
    KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
    rsa.initialize(2048);
    getPublicKeyReturns(rsa.generateKeyPair().getPublic().getEncoded());
    assertThat(lookup().foundKey()).isEmpty();
  }

  @Test
  @DisplayName("KMS public key: an answer that is not a public key is not usable")
  void garbageIsNotUsable() {
    getPublicKeyReturns(new byte[] {1, 2, 3});
    assertThat(lookup().outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
  }

  // ---- aliases ----------------------------------------------------------------------------

  private void describeReturns(String alias, String keyId) {
    when(client.describeKey(any(Consumer.class)))
        .thenAnswer(
            call -> {
              Consumer<DescribeKeyRequest.Builder> consumer = call.getArgument(0);
              DescribeKeyRequest.Builder builder = DescribeKeyRequest.builder();
              consumer.accept(builder);
              assertThat(builder.build().keyId()).isEqualTo(alias);
              return DescribeKeyResponse.builder()
                  .keyMetadata(KeyMetadata.builder().keyId(keyId).build())
                  .build();
            });
  }

  @Test
  @DisplayName("KMS aliases: each of the three alias names is described and its key id returned")
  void theThreeAliasReadsReturnTheKeyIds() throws Exception {
    KmsServiceKeyAliasSource aliases = new KmsServiceKeyAliasSource(client);
    for (String alias : ServiceKeyAliasSource.ALIASES) {
      String keyId = "mrk-" + "%032x".formatted(alias.hashCode() & 0xffffffffL);
      describeReturns(alias, keyId);
      assertThat(aliases.keyIdBehind(alias)).isEqualTo(keyId);
    }
    assertThat(ServiceKeyAliasSource.ALIASES).hasSize(3);
  }

  @Test
  @DisplayName(
      "KMS aliases: throttling, a time-out, a server error and a missing alias fail the read")
  void aFailedAliasReadIsAnException() {
    KmsServiceKeyAliasSource aliases = new KmsServiceKeyAliasSource(client);
    for (RuntimeException failure :
        new RuntimeException[] {
          kms(400, "ThrottlingException"),
          SdkClientException.create("timed out"),
          kms(500, "KMSInternalException"),
          NotFoundException.builder().message("no alias").build(),
          kms(400, "AccessDeniedException")
        }) {
      when(client.describeKey(any(Consumer.class))).thenThrow(failure);
      assertThatThrownBy(() -> aliases.keyIdBehind("alias/ime-kms-green-key"))
          .isInstanceOf(ServiceKeyAliasReadException.class);
    }
  }

  @Test
  @DisplayName("KMS aliases: an answer with no key id fails the read")
  void anAnswerWithNoKeyIdFailsTheRead() {
    when(client.describeKey(any(Consumer.class))).thenReturn(DescribeKeyResponse.builder().build());
    assertThatThrownBy(() -> new KmsServiceKeyAliasSource(client).keyIdBehind("alias/x"))
        .isInstanceOf(ServiceKeyAliasReadException.class);
  }

  // ---- tier wiring ------------------------------------------------------------------------

  @Configuration(proxyBeanMethods = false)
  static class Support {
    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }

    @Bean
    org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
        jwtAuthenticationConverter() {
      return new org.springframework.security.oauth2.server.resource.authentication
          .JwtAuthenticationConverter();
    }

    @Bean
    ServiceIssuerNames serviceIssuerNames() {
      return () -> java.util.Set.of("ic-ms");
    }
  }

  private ApplicationContextRunner runner(String profile) {
    return new ApplicationContextRunner()
        .withPropertyValues("spring.profiles.active=" + profile)
        .withBean(KmsClient.class, () -> client)
        .withConfiguration(
            UserConfigurations.of(
                Support.class,
                KmsServiceKeyConfiguration.class,
                ServiceJwtDecoderConfiguration.DeployedTier.class,
                ServiceKeyReconciliationConfiguration.class));
  }

  @Test
  @DisplayName("KMS wiring: the deployed tier has the KMS sources and the reconciliation")
  void theProdProfileHasTheKmsBeans() {
    runner("prod")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(ServicePublicKeySource.class))
                  .isInstanceOf(KmsServicePublicKeySource.class);
              assertThat(context.getBean(ServiceKeyAliasSource.class))
                  .isInstanceOf(KmsServiceKeyAliasSource.class);
              assertThat(context).hasSingleBean(ServiceKeyReconciliation.class);
              assertThat(context).hasSingleBean(ServiceKeyCache.class);
              assertThat(context).hasSingleBean(ServiceKeyMetrics.class);
            });
  }

  @Test
  @DisplayName("KMS wiring: the local and kind profiles have none of them")
  void localAndKindHaveNoKmsBeans() {
    for (String profile : new String[] {"local", "kind"}) {
      runner(profile)
          .run(
              context -> {
                assertThat(context).doesNotHaveBean(ServicePublicKeySource.class);
                assertThat(context).doesNotHaveBean(ServiceKeyAliasSource.class);
                assertThat(context).doesNotHaveBean(ServiceKeyReconciliation.class);
              });
    }
  }
}
