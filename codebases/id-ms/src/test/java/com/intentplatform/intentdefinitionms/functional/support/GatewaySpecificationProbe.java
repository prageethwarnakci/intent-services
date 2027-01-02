package com.intentplatform.intentdefinitionms.functional.support;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.web.IntentSpecificationController;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only specification routes below {@code /tmf-api/intentManagement/v5} (OpenSpec change {@code
 * feat-1774-platform-binding-gateway-calls}, decision D3, step 5). The production routes of the
 * inbound TMF921 interface do not exist yet, so the group steps of a gateway call on specifications
 * are tested here: each route hands the request to the private API's controller, so the group
 * binding, the list filter, the shared cache and the audit record are those of the service. The
 * role rule of each route is declared on it as the private API's route table declares it for the
 * same operation ({@code busops} or {@code devops} to read and create, {@code devops} to delete a
 * draft), because the role rules of the TMF921 routes belong to those routes.
 *
 * <p>The routes are a test component, which component scanning skips: only {@link Config} registers
 * them. Import it into a {@code @SpringBootTest}.
 */
public final class GatewaySpecificationProbe {

  /** The collection route. */
  public static final String BASE = "/tmf-api/intentManagement/v5/probe/intentSpecification";

  private GatewaySpecificationProbe() {}

  /** The list of the rows named {@code name}. */
  public static String listPath(String name) {
    return BASE + "?offset=0&limit=20&name=" + name;
  }

  @TestComponent
  @RestController
  @RequestMapping(BASE)
  public static class Routes {

    private final IntentSpecificationController delegate;

    public Routes(IntentSpecificationController delegate) {
      this.delegate = delegate;
    }

    @PreAuthorize("hasAnyRole('BUSOPS', 'DEVOPS')")
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<ObjectNode>> list(
        @RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "20") int limit,
        @RequestParam(required = false) String name,
        @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl,
        HttpServletRequest request) {
      return delegate.listSpecifications(
          offset, limit, null, name, null, null, cacheControl, request);
    }

    @PreAuthorize("hasAnyRole('BUSOPS', 'DEVOPS')")
    @GetMapping(value = "/draft/{draftId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> retrieveDraft(
        @PathVariable String draftId,
        @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl,
        HttpServletRequest request) {
      return delegate.retrieveByDraftId(draftId, null, cacheControl, request);
    }

    @PreAuthorize("hasAnyRole('BUSOPS', 'DEVOPS')")
    @PostMapping(
        consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> create(
        @RequestBody ObjectNode body, HttpServletRequest request) {
      return delegate.createDraft(null, body, request);
    }

    @PreAuthorize("hasRole('DEVOPS')")
    @DeleteMapping("/draft/{draftId}")
    public ResponseEntity<Void> deleteDraft(
        @PathVariable String draftId,
        @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
      return delegate.deleteDraft(draftId, ifMatch);
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    Routes gatewaySpecificationProbeRoutes(IntentSpecificationController delegate) {
      return new Routes(delegate);
    }
  }
}
