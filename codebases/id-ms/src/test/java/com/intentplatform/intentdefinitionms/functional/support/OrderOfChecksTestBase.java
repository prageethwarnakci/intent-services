package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.api.SoftAssertions;

/**
 * Shared base of the tests of the order of the checks (issue 1774, step 6; ID-AC-113; ID MS
 * Specification section 3.15, "Evaluation order"). A test states one request per pair of adjacent
 * checks: the request fails both, and the earlier check's answer is the one expected. {@link Steps}
 * gathers every pair of a test, so one run reports every pair that is out of order.
 *
 * <p>The rules are those of {@link PlatformBindingFunctionalTestBase}: the platform group {@code
 * plat1} (bound service token, role {@code busops}), the ordinary group {@code ord1} (role {@code
 * busops}, key {@link #ORDINARY_KEY}) and {@code dev1} (role {@code devops}, no key).
 */
public abstract class OrderOfChecksTestBase extends PlatformBindingFunctionalTestBase {

  /** A body larger than the request size limit of the application (1 MiB by default). */
  protected static String oversizedBody() {
    return "{\"specKey\": \"" + "x".repeat(1_100_000) + "\"}";
  }

  /** The private route of a draft that no row holds. */
  protected static String unknownDraftPath() {
    return SPEC_BASE + "/draft/" + unknownRow().draftId();
  }

  protected static String devopsPersonToken() {
    return GroupTestTokens.withRoles(List.of("devops"), PERSON);
  }

  /** Every row of the specification table, for a before and after comparison. */
  protected long rowCount() {
    return recordRepository.count();
  }

  protected IntentSpecificationRecord rowOfDraft(String draftId) {
    return recordRepository.findByDraftId(draftId).orElseThrow();
  }

  /** The answers of the pairs of one test, checked together. */
  protected final class Steps {
    private final SoftAssertions soft = new SoftAssertions();
    private final List<String> labels = new ArrayList<>();

    public Steps() {}

    /**
     * The reply is {@code status} with the error {@code code} and, when given, the {@code reason}.
     */
    public Steps expect(String label, Reply reply, int status, String code, String reason) {
      labels.add(label);
      soft.assertThat(reply.status())
          .as("%s: status of %s", label, reply.shortBody())
          .isEqualTo(status);
      if (code != null) {
        soft.assertThat(reply.body() == null ? "" : json(reply).path("code").asText())
            .as("%s: code", label)
            .isEqualTo(code);
      }
      if (reason != null) {
        soft.assertThat(reply.body() == null ? "" : json(reply).path("reason").asText())
            .as("%s: reason", label)
            .isEqualTo(reason);
      }
      return this;
    }

    public Steps expect(String label, Reply reply, int status, String code) {
      return expect(label, reply, status, code, null);
    }

    /** The reply is a success of {@code status}. */
    public Steps served(String label, Reply reply, int status) {
      labels.add(label);
      soft.assertThat(reply.status())
          .as("%s: status of %s", label, reply.shortBody())
          .isEqualTo(status);
      return this;
    }

    public Steps that(String label, boolean holds) {
      labels.add(label);
      soft.assertThat(holds).as(label).isTrue();
      return this;
    }

    public int count() {
      return labels.size();
    }

    public void verify() {
      soft.assertThat(labels).as("the pairs that ran").isNotEmpty();
      soft.assertAll();
    }
  }
}
