package com.intentplatform.intentdefinitionms.functional.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The request and the expectations that the service-token tests share. The route is the protected
 * test route of {@code SecurityConfigTest}, a {@code GET} under the specification base that the
 * roles {@code busops} and {@code devops} may call, so a test that uses it imports {@code
 * SecurityConfigTest.PrivateController}.
 */
public final class ServiceTokenRequests {

  /** A {@code GET} route that {@code busops} and {@code devops} may call and no other role. */
  public static final String PROTECTED_ROUTE = "/intentManagement/v5/intentSpecification/private";

  private ServiceTokenRequests() {}

  /** Calls the protected route with the token as a bearer token. */
  public static ResultActions callWith(MockMvc mockMvc, String token) throws Exception {
    return mockMvc.perform(
        get(PROTECTED_ROUTE).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
  }

  /** The token authenticates and its role may call the route. */
  public static void assertAccepted(MockMvc mockMvc, String token) throws Exception {
    callWith(mockMvc, token).andExpect(status().isOk());
  }

  /**
   * The governed {@code 401} that every authentication failure gets: status, the challenge, the
   * governed headers and the error body with {@code UNAUTHORIZED} and {@code
   * AUTHENTICATION_REQUIRED}, as {@code ErrorModelFunctionalTest} asserts them over HTTP.
   */
  public static void assertGovernedUnauthorized(ResultActions result) throws Exception {
    result
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
        .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"))
        .andExpect(jsonPath("$.status").value(401))
        .andExpect(
            jsonPath("$.referenceError").value("https://ime.example.com.au/errors/UNAUTHORIZED"))
        .andExpect(jsonPath("$['@type']").value("Error"));
  }
}
