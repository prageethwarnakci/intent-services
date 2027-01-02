package com.intentplatform.intentdefinitionms.security;

import java.util.Set;

/**
 * The service names whose tokens are verified by the service decoder instead of the normal one. A
 * token whose {@code iss} is exactly one of these names is a service token. A seam, so the decoder
 * choice does not depend on where the names are loaded from.
 */
public interface ServiceIssuerNames {

  /** The listed service names; empty when no service is listed. Never {@code null}. */
  Set<String> names();
}
