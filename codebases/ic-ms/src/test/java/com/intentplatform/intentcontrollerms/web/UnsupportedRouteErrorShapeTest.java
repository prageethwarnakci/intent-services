package com.intentplatform.intentcontrollerms.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleStatus;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * RED tests (decision A, ADR-021 era error shapes): unsupported routes must answer with the
 * platform error body and X-Platform-Extension false, not fall into the catch-all 500. Mirrors the
 * ID MS handlers for NoResourceFound / MethodNotSupported / MediaTypeNotSupported /
 * MediaTypeNotAcceptable. Tests labelled CONTROL already pass today.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icunsupportedroute;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class UnsupportedRouteErrorShapeTest {

  private static final String BASE = "/intentManagement/v5";
  private static final String SEEDED_ID = "INT-ROUTE-SHAPE-001";
  private static final MediaType MERGE_PATCH_JSON =
      MediaType.valueOf("application/merge-patch+json");

  @Autowired private MockMvc mockMvc;
  @Autowired private IntentRecordRepository intentRepository;

  private void seedIntent() {
    if (intentRepository.existsById(SEEDED_ID)) {
      return;
    }
    intentRepository.save(
        new IntentRecord(
            SEEDED_ID,
            IntentLifecycleStatus.ACTIVE,
            false,
            "seed",
            "ispec-1",
            "{\"id\":\"" + SEEDED_ID + "\",\"name\":\"Seed Intent\"}"));
  }

  private static ResultActions expectPlatformError(
      ResultActions result, int status, String code, String reason) throws Exception {
    return result
        .andExpect(status().is(status))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value(code))
        .andExpect(jsonPath("$.reason").value(reason))
        .andExpect(jsonPath("$.status").value(status))
        .andExpect(jsonPath("$.message").isNotEmpty());
  }

  // ---- unknown path -> 404 RESOURCE_NOT_FOUND / ROUTE_NOT_FOUND ----

  @Test
  void unknownPathReturns404RouteNotFound() throws Exception {
    expectPlatformError(
        mockMvc.perform(get(BASE + "/no-such-resource").with(user("tester").roles("DEVOPS"))),
        404,
        "RESOURCE_NOT_FOUND",
        "ROUTE_NOT_FOUND");
  }

  @Test
  void unknownNestedPathUnderIntentReturns404RouteNotFound() throws Exception {
    seedIntent();
    expectPlatformError(
        mockMvc.perform(
            get(BASE + "/intent/" + SEEDED_ID + "/no-such-child")
                .with(user("tester").roles("DEVOPS"))),
        404,
        "RESOURCE_NOT_FOUND",
        "ROUTE_NOT_FOUND");
  }

  @Test
  void controlUnknownIntentStillReturnsExistingIntentNotFound() throws Exception {
    // CONTROL: passes today.
    expectPlatformError(
        mockMvc.perform(
            get(BASE + "/intent/INT-DOES-NOT-EXIST").with(user("tester").roles("DEVOPS"))),
        404,
        "RESOURCE_NOT_FOUND",
        "INTENT_NOT_FOUND");
  }

  // ---- unsupported method -> 405 METHOD_NOT_ALLOWED with Allow ----

  @Test
  void deleteOnIntentReportCollectionReturns405WithAllow() throws Exception {
    seedIntent();
    expectPlatformError(
            mockMvc.perform(
                delete(BASE + "/intent/" + SEEDED_ID + "/intentReport")
                    .with(user("tester").roles("DEVOPS"))),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")))
        .andExpect(header().string("Allow", not(containsString("DELETE"))));
  }

  @Test
  void deleteOnSingleIntentReportReturns405WithAllow() throws Exception {
    seedIntent();
    expectPlatformError(
            mockMvc.perform(
                delete(BASE + "/intent/" + SEEDED_ID + "/intentReport/IR-1")
                    .with(user("tester").roles("DEVOPS"))),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")))
        .andExpect(header().string("Allow", not(containsString("DELETE"))));
  }

  @Test
  void postOnIntentReportCollectionReturns405WithAllow() throws Exception {
    seedIntent();
    expectPlatformError(
            mockMvc.perform(
                post(BASE + "/intent/" + SEEDED_ID + "/intentReport")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")));
  }

  @Test
  void putOnIntentCollectionReturns405WithAllow() throws Exception {
    expectPlatformError(
            mockMvc.perform(
                put(BASE + "/intent")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")))
        .andExpect(header().string("Allow", containsString("POST")));
  }

  @Test
  void deleteOnIntentCollectionReturns405WithAllow() throws Exception {
    expectPlatformError(
            mockMvc.perform(delete(BASE + "/intent").with(user("tester").roles("DEVOPS"))),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("POST")));
  }

  @Test
  void postOnSingleIntentReturns405WithAllow() throws Exception {
    seedIntent();
    expectPlatformError(
            mockMvc.perform(
                post(BASE + "/intent/" + SEEDED_ID)
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")))
        .andExpect(header().string("Allow", containsString("DELETE")));
  }

  @Test
  void putOnHealthReturns405WithAllow() throws Exception {
    expectPlatformError(
            mockMvc.perform(put("/health").with(user("tester").roles("DEVOPS"))),
            405,
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED")
        .andExpect(header().string("Allow", containsString("GET")));
  }

  // ---- unsupported Content-Type -> 415 ----

  @Test
  void patchWithPlainJsonContentTypeReturns415() throws Exception {
    seedIntent();
    expectPlatformError(
        mockMvc.perform(
            patch(BASE + "/intent/" + SEEDED_ID)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "irrelevant")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\"}")),
        415,
        "UNSUPPORTED_MEDIA_TYPE",
        "UNSUPPORTED_MEDIA_TYPE");
  }

  @Test
  void postIntentWithTextPlainContentTypeReturns415() throws Exception {
    expectPlatformError(
        mockMvc.perform(
            post(BASE + "/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.TEXT_PLAIN)
                .content("not json")),
        415,
        "UNSUPPORTED_MEDIA_TYPE",
        "UNSUPPORTED_MEDIA_TYPE");
  }

  // ---- unacceptable Accept -> 406 ----

  @Test
  void getIntentWithUnproducibleAcceptReturns406() throws Exception {
    seedIntent();
    expectPlatformError(
        mockMvc.perform(
            get(BASE + "/intent/" + SEEDED_ID)
                .with(user("tester").roles("DEVOPS"))
                .accept(MediaType.APPLICATION_XML)),
        406,
        "NOT_ACCEPTABLE",
        "NOT_ACCEPTABLE");
  }

  @Test
  void getIntentReportListWithUnproducibleAcceptReturns406() throws Exception {
    seedIntent();
    expectPlatformError(
        mockMvc.perform(
            get(BASE + "/intent/" + SEEDED_ID + "/intentReport")
                .with(user("tester").roles("DEVOPS"))
                .accept(MediaType.APPLICATION_XML)),
        406,
        "NOT_ACCEPTABLE",
        "NOT_ACCEPTABLE");
  }

  @Test
  void controlMergePatchContentTypeIsStillAccepted() throws Exception {
    // CONTROL: the correct media type is not rejected as 415 (the request fails later on If-Match).
    seedIntent();
    mockMvc
        .perform(
            patch(BASE + "/intent/" + SEEDED_ID)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "irrelevant")
                .contentType(MERGE_PATCH_JSON)
                .content("{\"name\":\"x\"}"))
        .andExpect(status().is(not(415)));
  }

  // ---- unauthenticated controls: 401 still wins with its Bearer challenge ----

  @Test
  void controlUnauthenticatedUnknownPathStill401WithBearerChallenge() throws Exception {
    mockMvc
        .perform(get(BASE + "/no-such-resource"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", containsString("Bearer")));
  }

  @Test
  void controlUnauthenticatedUnsupportedMethodStill401WithBearerChallenge() throws Exception {
    mockMvc
        .perform(delete(BASE + "/intent"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", containsString("Bearer")));
  }

  @Test
  void controlUnauthenticatedUnsupportedMediaTypeStill401WithBearerChallenge() throws Exception {
    mockMvc
        .perform(
            patch(BASE + "/intent/" + SEEDED_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", containsString("Bearer")));
  }
}
