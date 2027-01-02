package com.intentplatform.intentintelligencems.adapter.client;

import java.util.Optional;

/**
 * The port that supplies the service token for an adapter audience. The client asks once per
 * attempt; an empty answer sends no request and is retried like any unavailable outcome (plan B13).
 */
public interface ServiceTokenProvider {

  /** The token for the audience (adapter.&lt;adapterId&gt;), or empty when none can be issued. */
  Optional<String> tokenFor(String audience);
}
