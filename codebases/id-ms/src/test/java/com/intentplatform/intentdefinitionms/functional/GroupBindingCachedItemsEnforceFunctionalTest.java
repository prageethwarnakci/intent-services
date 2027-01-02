package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Cached single items under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.10; capability {@code id-ms-group-binding},
 * requirement "Single items stay cached by request and the check follows the read"; ADR-021 13.2
 * and the cache rules of section 12). The read cache runs on a fake Redis, so the test sees the
 * entries and the commands. The application runs with the {@code mode-enforce} rules: {@code g1} is
 * bound to {@code hospital-slice}, {@code g2} to {@code campus-wifi}.
 *
 * <p>Single-item cache keys and entries stay as they are and are shared by every group. The row
 * check reads the cached body's {@code specKey} after the cache read and before the projection, so
 * a hidden row stays cached for the groups that may see it, the decision is written into no key,
 * and a {@code fields} list that omits {@code specKey} does not change the answer.
 */
class GroupBindingCachedItemsEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  private static String tokenOf(String group) {
    return GROUP_ONE.equals(group) ? busops() : devops();
  }

  private Reply retrieve(String group, String path) {
    return get(path, Request.with(tokenOf(group)).group(group));
  }

  static Stream<Arguments> ownerAndOtherGroup() {
    return Stream.of(
        Arguments.of(GROUP_TWO, GROUP_ONE, KEY_OF_GROUP_TWO),
        Arguments.of(GROUP_ONE, GROUP_TWO, KEY_OF_GROUP_ONE));
  }

  // ---- a bound row is as it was ----------------------------------------------------------------

  @ParameterizedTest(name = "{0} reads a row of {2} as before")
  @MethodSource("ownerAndOtherGroup")
  @DisplayName("Cached items: a bound row has the same body, ETag and cache headers as before")
  void aBoundRowHasTheSameBodyETagAndCacheHeadersAsBefore(String owner, String other, String key) {
    Seeded row = seedActive(key, markerName("cached-bound"));
    String path = SPEC_BASE + "/" + row.specId();

    // "As before": what a group with no entry, which meets no binding, is answered.
    Reply reference = get(path, Request.with(devops()).group(UNCONFIGURED_GROUP));
    Reply first = retrieve(owner, path);
    Reply second = retrieve(owner, path);

    for (Reply reply : List.of(first, second)) {
      assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
      assertThat(reply.body()).isEqualTo(reference.body());
      assertThat(reply.header("ETag")).isNotNull().isEqualTo(reference.header("ETag"));
      assertThat(reply.header("Content-Location")).isEqualTo(reference.header("Content-Location"));
      assertThat(reply.header("Last-Modified")).isEqualTo(reference.header("Last-Modified"));
      assertThat(reply.header("Content-Language")).isEqualTo("en-AU");
      assertThat(reply.header("X-Platform-Extension")).isEqualTo("true");
      assertThat(reply.header("Cache-Control")).matches("private, max-age=\\d+");
    }
    assertThat(itemCacheKeys()).as("the row is cached").isNotEmpty();
  }

  // ---- a hidden cached row stays cached for the group that may see it --------------------------

  @ParameterizedTest(name = "{0} owns the row, {1} does not")
  @MethodSource("ownerAndOtherGroup")
  @DisplayName(
      "Cached items: a hidden cached row stays cached for the bound group and hidden for the other")
  void aHiddenCachedRowStaysCachedForTheBoundGroup(String owner, String other, String key) {
    Seeded row = seedActive(key, markerName("cached-hidden"));
    String path = SPEC_BASE + "/" + row.specId();
    String unknownPath =
        SPEC_BASE + "/ispec-unknown-" + UUID.randomUUID().toString().substring(0, 8);
    Reply filled = retrieve(owner, path);
    assertThat(filled.status()).as(filled.shortBody()).isEqualTo(200);
    List<String> keysBefore = itemCacheKeys();
    assertThat(keysBefore).as("the owner's read cached the row").isNotEmpty();
    redis().resetCommandHistory();

    Reply hidden = retrieve(other, path);
    Reply unknown = retrieve(other, unknownPath);
    Reply again = retrieve(owner, path);

    assertThat(hidden.status()).as(hidden.shortBody()).isEqualTo(404);
    assertThat(snapshot(hidden, row.specId()))
        .as("hidden is answered as unknown")
        .isEqualTo(snapshot(unknown, unknownPath.substring(unknownPath.lastIndexOf('/') + 1)));
    assertThat(snapshot(hidden, row.specId()).carriesNoValidator()).isTrue();
    assertThat(itemCacheKeys()).as("the entry is still cached, none added").isEqualTo(keysBefore);
    assertThat(itemCacheKeys())
        .as("the group decision is in no cache key")
        .noneMatch(cacheKey -> cacheKey.contains(owner) || cacheKey.contains(other));
    assertThat(again.status()).isEqualTo(200);
    assertThat(again.body()).isEqualTo(filled.body());
    assertThat(again.header("ETag")).isEqualTo(filled.header("ETag"));
    assertThat(redis().dataCommandNames())
        .as("the hidden request and the bound repeat only read the cache")
        .noneMatch(
            name ->
                name.startsWith("SET")
                    || name.startsWith("PSET")
                    || name.equals("DEL")
                    || name.equals("UNLINK")
                    || name.equals("SCAN"));
  }

  // ---- a projection does not hide the key ------------------------------------------------------

  @ParameterizedTest(name = "fields={0}")
  @ValueSource(strings = {"name", "id,name", "href", "lifecycleStatus", "name,version"})
  @DisplayName(
      "Cached items: fields that omit specKey do not change the answer, by id and by draftId")
  void fieldsThatOmitTheKeyDoNotChangeTheAnswer(String fields) {
    Seeded row = seedActive(KEY_OF_GROUP_TWO, markerName("cached-fields"));
    String unknownSpecId = "ispec-unknown-" + UUID.randomUUID().toString().substring(0, 8);
    String unknownDraftId = "id-draft-unknown-" + UUID.randomUUID().toString().substring(0, 8);
    // g2 fills the cache first, so the hidden requests below are cache hits.
    retrieve(GROUP_TWO, SPEC_BASE + "/" + row.specId());
    retrieve(GROUP_TWO, SPEC_BASE + "/draft/" + row.draftId());

    Reply hiddenById = retrieve(GROUP_ONE, SPEC_BASE + "/" + row.specId() + "?fields=" + fields);
    Reply unknownById = retrieve(GROUP_ONE, SPEC_BASE + "/" + unknownSpecId + "?fields=" + fields);
    Reply hiddenByDraft =
        retrieve(GROUP_ONE, SPEC_BASE + "/draft/" + row.draftId() + "?fields=" + fields);
    Reply unknownByDraft =
        retrieve(GROUP_ONE, SPEC_BASE + "/draft/" + unknownDraftId + "?fields=" + fields);
    // The negative half: the bound group is served the projection, which has no specKey.
    Reply bound = retrieve(GROUP_TWO, SPEC_BASE + "/" + row.specId() + "?fields=" + fields);

    assertThat(hiddenById.status()).as(hiddenById.shortBody()).isEqualTo(404);
    assertThat(snapshot(hiddenById, row.specId())).isEqualTo(snapshot(unknownById, unknownSpecId));
    assertThat(hiddenByDraft.status()).as(hiddenByDraft.shortBody()).isEqualTo(404);
    assertThat(snapshot(hiddenByDraft, row.draftId()))
        .isEqualTo(snapshot(unknownByDraft, unknownDraftId));
    assertThat(bound.status()).as(bound.shortBody()).isEqualTo(200);
    assertThat(json(bound).has("specKey")).as("the projection omits specKey").isFalse();
  }
}
