package com.intentplatform.intentcontrollerms.web;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.persistence.CallbackUrlValidator;
import java.net.InetAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:ichubsubscriptioncontroller;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HubSubscriptionControllerTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  private static final String CREATE_REQUEST =
      """
      {
        "callback": "https://ime.example.com/listener/intent/events",
        "query": "eventType=IntentStatusChangeEvent",
        "@type": "EventSubscription"
      }
      """;

  // CREATE_REQUEST above uses https://ime.example.com/..., which CallbackUrlValidator's
  // fail-closed DNS guard would otherwise need to resolve for real. Stub only that fixture
  // hostname to a safe public-looking address and delegate every other hostname to the platform
  // resolver, so the validation logic still runs rather than being bypassed.
  @BeforeEach
  void stubCallbackHostnameResolution() throws Exception {
    when(hostnameResolver.resolve(anyString()))
        .thenAnswer(
            invocation -> {
              String hostname = invocation.getArgument(0);
              return "ime.example.com".equals(hostname)
                  ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
                  : InetAddress.getAllByName(hostname);
            });
  }

  /**
   * The hub routes need HUBOPS or DEVOPS (spec section 26.1) and the creator is the token {@code
   * sub}, so every caller here is one real signed token with {@code sub} "tester" (a Spring
   * Security {@code user()} has no JWT {@code sub} for the owner to be read from).
   */
  private static RequestPostProcessor hubops() {
    String token = FunctionalTestJwtSupport.hubopsToken("tester");
    return request -> {
      request.addHeader("Authorization", "Bearer " + token);
      return request;
    };
  }

  @Test
  void createStrictSubscriptionReturns201WithStrictHeaders() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/hub")
                .with(hubops())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(CREATE_REQUEST))
        .andExpect(status().isCreated())
        .andExpect(header().exists("Location"))
        .andExpect(header().exists("ETag"))
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.callback").value("https://ime.example.com/listener/intent/events"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value(org.hamcrest.Matchers.startsWith("/intentManagement/v5/hub/")));
  }

  @Test
  void createDomainSubscriptionReturns201WithExtensionHeaders() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent/hub")
                .with(hubops())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(CREATE_REQUEST))
        .andExpect(status().isCreated())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value(org.hamcrest.Matchers.startsWith("/intentManagement/v5/intent/hub/")));
  }

  @Test
  void createSubscriptionWithMissingCallbackReturns400() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/hub")
                .with(hubops())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"@type\":\"EventSubscription\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  private String createDomainSubscriptionAndReturnId() throws Exception {
    String response =
        mockMvc
            .perform(
                post("/intentManagement/v5/intent/hub")
                    .with(hubops())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(CREATE_REQUEST))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(response).path("id").asText();
  }

  @Test
  void retrieveDomainSubscriptionReturns200WithCachingHeaders() throws Exception {
    String id = createDomainSubscriptionAndReturnId();

    mockMvc
        .perform(get("/intentManagement/v5/intent/hub/" + id).with(hubops()))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("Cache-Control", "private, max-age=300"))
        .andExpect(header().exists("ETag"))
        .andExpect(jsonPath("$.id").value(id));
  }

  @Test
  void retrieveDomainSubscriptionForUnknownIdReturns404() throws Exception {
    mockMvc
        .perform(get("/intentManagement/v5/intent/hub/sub-does-not-exist").with(hubops()))
        .andExpect(status().isNotFound())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  @Test
  void deleteDomainSubscriptionWithoutIfMatchReturns428() throws Exception {
    String id = createDomainSubscriptionAndReturnId();

    mockMvc
        .perform(delete("/intentManagement/v5/intent/hub/" + id).with(hubops()))
        .andExpect(status().is(428))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));
  }

  @Test
  void deleteDomainSubscriptionWithMismatchedIfMatchReturns412() throws Exception {
    String id = createDomainSubscriptionAndReturnId();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/hub/" + id)
                .with(hubops())
                .header("If-Match", "subscription-does-not-match-v1"))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));
  }

  @Test
  void deleteDomainSubscriptionReturns204AndSubsequentGetReturns404() throws Exception {
    String createResponse =
        mockMvc
            .perform(
                post("/intentManagement/v5/intent/hub")
                    .with(hubops())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(CREATE_REQUEST))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String id = objectMapper.readTree(createResponse).path("id").asText();
    String etag =
        mockMvc
            .perform(get("/intentManagement/v5/intent/hub/" + id).with(hubops()))
            .andReturn()
            .getResponse()
            .getHeader("ETag");

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/hub/" + id).with(hubops()).header("If-Match", etag))
        .andExpect(status().isNoContent())
        .andExpect(header().string("X-Platform-Extension", "true"));

    mockMvc
        .perform(get("/intentManagement/v5/intent/hub/" + id).with(hubops()))
        .andExpect(status().isNotFound());
  }

  @Test
  void deleteStrictSubscriptionReturns204WithStrictHeaders() throws Exception {
    String createResponse =
        mockMvc
            .perform(
                post("/intentManagement/v5/hub")
                    .with(hubops())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(CREATE_REQUEST))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String id = objectMapper.readTree(createResponse).path("id").asText();
    String etag =
        mockMvc
            .perform(get("/intentManagement/v5/intent/hub/" + id).with(hubops()))
            .andReturn()
            .getResponse()
            .getHeader("ETag");

    mockMvc
        .perform(delete("/intentManagement/v5/hub/" + id).with(hubops()).header("If-Match", etag))
        .andExpect(status().isNoContent())
        .andExpect(header().string("X-Platform-Extension", "false"));
  }
}
