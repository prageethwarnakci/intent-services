package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

/**
 * A request sent exactly once over a socket. The HTTP client of the functional tests waits {@code
 * Retry-After} and re-sends a request that was answered {@code 503}, which runs the request twice
 * and makes a test that expects a {@code 503} wait 30 seconds; a failure test that must report what
 * the first answer was uses this instead. A {@code PATCH} is sent as a merge patch.
 */
public final class GroupSendOnce {

  private GroupSendOnce() {}

  public static Reply send(int port, HttpMethod method, String path, Request request) {
    HttpEntity<String> entity = request.toEntity();
    HttpHeaders headers = new HttpHeaders();
    headers.putAll(entity.getHeaders());
    if (HttpMethod.PATCH.equals(method) && entity.getBody() != null) {
      headers.setContentType(MediaType.parseMediaType("application/merge-patch+json"));
    }
    return GroupRawWire.sendOnce(
        port, method.name(), path, headers, entity.getBody(), request.correlationId());
  }
}
