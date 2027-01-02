package com.intentplatform.intentdefinitionms.security;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Set;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.DisabledException;
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.NotFoundException;

/**
 * The {@link ServicePublicKeySource} of a deployed tier: GetPublicKey by key id, with ID MS's own
 * role. The answer is a DER encoded SubjectPublicKeyInfo, parsed to a P-256 public key; a key of
 * any other type or curve is not usable and is never returned.
 *
 * <p>The store's answers map to the three outcomes of {@link PublicKeyLookup}. The key does not
 * exist, is disabled, or may not be read with this role: rejectable. A time-out, a throttle, a
 * server error, a key that is not a usable P-256 key and every other failure: not rememberable,
 * because the store has not said the key is missing or unreadable.
 */
public final class KmsServicePublicKeySource implements ServicePublicKeySource {

  /** Error codes by which KMS says the key does not exist or may not be read. */
  private static final Set<String> REJECTABLE_CODES =
      Set.of("NotFoundException", "AccessDeniedException", "DisabledException");

  private static final int P256_FIELD_BITS = 256;

  private final KmsClient client;

  public KmsServicePublicKeySource(KmsClient client) {
    this.client = client;
  }

  @Override
  public PublicKeyLookup publicKeyFor(String kid) {
    GetPublicKeyResponse response;
    try {
      response = client.getPublicKey(request -> request.keyId(kid));
    } catch (NotFoundException | DisabledException missing) {
      return PublicKeyLookup.rejectable();
    } catch (KmsException failure) {
      return REJECTABLE_CODES.contains(errorCode(failure))
          ? PublicKeyLookup.rejectable()
          : PublicKeyLookup.notRememberable();
    } catch (RuntimeException failure) {
      return PublicKeyLookup.notRememberable();
    }
    return parse(response);
  }

  private static String errorCode(KmsException failure) {
    return failure.awsErrorDetails() == null ? null : failure.awsErrorDetails().errorCode();
  }

  private static PublicKeyLookup parse(GetPublicKeyResponse response) {
    if (response == null || response.publicKey() == null) {
      return PublicKeyLookup.notRememberable();
    }
    try {
      PublicKey key =
          KeyFactory.getInstance("EC")
              .generatePublic(new X509EncodedKeySpec(response.publicKey().asByteArray()));
      if (key instanceof ECPublicKey ec
          && ec.getParams().getCurve().getField().getFieldSize() == P256_FIELD_BITS
          && isP256(ec)) {
        return PublicKeyLookup.found(key);
      }
      return PublicKeyLookup.notRememberable();
    } catch (GeneralSecurityException | RuntimeException notUsable) {
      return PublicKeyLookup.notRememberable();
    }
  }

  /** A 256 bit prime field is also the field of secp256k1; the group order tells them apart. */
  private static boolean isP256(ECPublicKey key) {
    return P256_ORDER.equals(key.getParams().getOrder());
  }

  private static final java.math.BigInteger P256_ORDER =
      new java.math.BigInteger(
          "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);
}
