package com.intentplatform.intentdefinitionms.security;

import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.DescribeKeyResponse;

/**
 * The {@link ServiceKeyAliasSource} of a deployed tier: DescribeKey by alias name, with ID MS's own
 * role, answers the key id now behind the alias. Any failure, including a throttle, is an
 * unsuccessful read, so the reconciliation it belongs to is incomplete.
 */
public final class KmsServiceKeyAliasSource implements ServiceKeyAliasSource {

  private final KmsClient client;

  public KmsServiceKeyAliasSource(KmsClient client) {
    this.client = client;
  }

  @Override
  public String keyIdBehind(String alias) throws ServiceKeyAliasReadException {
    DescribeKeyResponse response;
    try {
      response = client.describeKey(request -> request.keyId(alias));
    } catch (RuntimeException failure) {
      throw new ServiceKeyAliasReadException("read of " + alias + " failed", failure);
    }
    String keyId =
        response == null || response.keyMetadata() == null ? null : response.keyMetadata().keyId();
    if (keyId == null || keyId.isBlank()) {
      throw new ServiceKeyAliasReadException("no key id behind " + alias);
    }
    return keyId;
  }
}
