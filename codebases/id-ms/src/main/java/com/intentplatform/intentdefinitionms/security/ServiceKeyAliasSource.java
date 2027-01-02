package com.intentplatform.intentdefinitionms.security;

import java.util.List;

/**
 * Where ID MS reads which key id is now behind each of the three service signing aliases, for the
 * reconciliation of its key cache.
 */
public interface ServiceKeyAliasSource {

  /** The three aliases that hold the service signing keys. */
  List<String> ALIASES =
      List.of("alias/ime-kms-green-key", "alias/ime-kms-blue-key", "alias/ime-kms-purple-key");

  /**
   * The key id now behind {@code alias}.
   *
   * @throws ServiceKeyAliasReadException when the read fails or is throttled
   */
  String keyIdBehind(String alias) throws ServiceKeyAliasReadException;
}
