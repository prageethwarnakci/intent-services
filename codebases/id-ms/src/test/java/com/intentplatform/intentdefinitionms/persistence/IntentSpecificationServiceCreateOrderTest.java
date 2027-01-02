package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.TrackLimitProperties;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.SpecKeyTooLongException;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.math.BigInteger;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * The order of the checks of a create and of its locks (OpenSpec change {@code
 * feat-1770-id-ms-major-tracks}, tasks 2.1 to 2.3; ID MS specification section 5.1 and section
 * 3.19, Create; design brief sections 5.3 and 6). The repositories and the lock are mocks, so each
 * test shows which read, lock or write a refusal did or did not reach.
 */
class IntentSpecificationServiceCreateOrderTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SPEC_KEY = "order-spec";
  private static final String PLAIN_ID = "ispec-order-spec";
  private static final String NAAS_ID = UUID.randomUUID().toString();

  private IntentSpecificationRecordRepository repository;
  private NaasMajorTrackRepository tracks;
  private GroupBindingGuard groupBinding;
  private LineageIdLock lock;
  private IntentSpecificationService service;

  @BeforeEach
  void setUp() {
    repository = mock(IntentSpecificationRecordRepository.class);
    tracks = mock(NaasMajorTrackRepository.class);
    groupBinding = mock(GroupBindingGuard.class);
    lock = mock(LineageIdLock.class);
    when(repository.saveAndFlush(any(IntentSpecificationRecord.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(tracks.saveAndFlush(any(NaasMajorTrack.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(tracks.findByNaasIdForUpdate(anyString())).thenReturn(Optional.empty());
    when(tracks.findHighestNaasMajorVersion(anyString())).thenReturn(Optional.empty());
    service =
        new IntentSpecificationService(
            repository,
            tracks,
            mock(IntentSpecificationWebhookEventService.class),
            new IntentSpecificationPayloadValidator(),
            mock(IdMsAuditService.class),
            mock(IdMsMetricsService.class),
            groupBinding,
            lock,
            new TrackLimitProperties(3),
            JSON);
  }

  private static ObjectNode request(String naasId, String version) {
    ObjectNode node = JSON.createObjectNode();
    node.put("specKey", SPEC_KEY);
    if (naasId != null) {
      node.put("naasId", naasId);
    }
    if (version != null) {
      node.put("version", version);
    }
    node.put("name", "Order");
    return node;
  }

  private static NaasMajorTrack track(String specKey, long major) {
    return new NaasMajorTrack("ispec-track", specKey, NAAS_ID, BigInteger.valueOf(major));
  }

  private static String reasonOf(Throwable failure) {
    return ((ValidationFailedException) failure).getReason();
  }

  @Test
  @DisplayName("Order: a NaaS attribute is refused before any lock or any read")
  void naasAttributeReachesNothing() {
    ObjectNode request = request(NAAS_ID, "v1.0.0");
    request.put("naasLifecycleStatus", "In Study");
    request.put("id", "ispec-x");

    assertThatThrownBy(() -> service.createDraft(request))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            failure -> assertThat(reasonOf(failure)).isEqualTo("NAAS_ATTRIBUTE_NOT_ALLOWED"));
    verifyNoInteractions(lock, tracks);
    verify(repository, never()).saveAndFlush(any());
  }

  @Test
  @DisplayName("Order: a server-managed field alone is the 400, and reaches no lock")
  void serverManagedFieldAlone() {
    ObjectNode request = request(NAAS_ID, "v1.0.0");
    request.put("id", "ispec-x");

    assertThatThrownBy(() -> service.createDraft(request)).isInstanceOf(ServiceException.class);
    verifyNoInteractions(lock, tracks);
  }

  @Test
  @DisplayName("Order: the specKey rules and its length are judged before the lock")
  void specKeyRulesBeforeTheLock() {
    ObjectNode missing = request("NOT-A-UUID", "bad");
    missing.remove("specKey");
    ObjectNode tooLong = request("NOT-A-UUID", "bad");
    tooLong.put("specKey", "k".repeat(257));

    assertThatThrownBy(() -> service.createDraft(missing))
        .isInstanceOf(ValidationFailedException.class);
    assertThatThrownBy(() -> service.createDraft(tooLong))
        .isInstanceOf(SpecKeyTooLongException.class)
        .hasMessageContaining("256");
    verifyNoInteractions(lock, tracks);
  }

  @Test
  @DisplayName("Order: an invalid naasId is refused before the lock and before the version")
  void naasIdInvalidBeforeTheLock() {
    assertThatThrownBy(() -> service.createDraft(request("ABC", "bad")))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("NAAS_ID_INVALID"));
    verifyNoInteractions(lock, tracks);
  }

  @Test
  @DisplayName("Order: the create lock on the plain id is taken before the track row is locked")
  void createLockBeforeTrackLock() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track(SPEC_KEY, 1)));

    service.createDraft(request(NAAS_ID, "v1.1.0"));

    InOrder order = inOrder(lock, tracks, repository);
    order.verify(lock).lock(PLAIN_ID);
    order.verify(tracks).findByNaasIdForUpdate(NAAS_ID);
    order.verify(repository).saveAndFlush(any(IntentSpecificationRecord.class));
  }

  @Test
  @DisplayName("Order: a new track is flushed before its first definition, and both are flushed")
  void newTrackIsFlushedFirst() {
    service.createDraft(request(NAAS_ID, "v1.0.0"));

    InOrder order = inOrder(lock, tracks, repository);
    order.verify(lock).lock(PLAIN_ID);
    order.verify(tracks).saveAndFlush(any(NaasMajorTrack.class));
    order.verify(repository).saveAndFlush(any(IntentSpecificationRecord.class));
    verify(repository, never()).save(any(IntentSpecificationRecord.class));
    verify(tracks, never()).save(any(NaasMajorTrack.class));
  }

  @Test
  @DisplayName("Order: the naasId of another specKey is refused before any version rule is read")
  void otherSpecKeyBeforeTheVersion() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track("other-key", 1)));

    assertThatThrownBy(() -> service.createDraft(request(NAAS_ID, "bad")))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("NAAS_ID_IN_USE"));
    verify(repository, never()).existsBySpecIdAndVersion(anyString(), anyString());
    verify(repository, never()).saveAndFlush(any());
    verify(tracks, never()).saveAndFlush(any());
  }

  @Test
  @DisplayName("Order: a fully retired track, a RETIRED row and no ACTIVE row, is NAAS_ID_IN_USE")
  void fullyRetiredTrack() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track(SPEC_KEY, 1)));
    when(repository.existsBySpecIdAndLifecycleStatus(
            "ispec-track", SpecificationLifecycleStatus.RETIRED))
        .thenReturn(true);

    assertThatThrownBy(() -> service.createDraft(request(NAAS_ID, "v1.1.0")))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("NAAS_ID_IN_USE"));
    verify(repository, never()).saveAndFlush(any());
  }

  @Test
  @DisplayName("Order: a track with a RETIRED row and an ACTIVE row is still joined")
  void retiredRowWithActiveRowIsJoined() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track(SPEC_KEY, 1)));
    when(repository.existsBySpecIdAndLifecycleStatus(
            "ispec-track", SpecificationLifecycleStatus.RETIRED))
        .thenReturn(true);
    when(repository.existsBySpecIdAndLifecycleStatus(
            "ispec-track", SpecificationLifecycleStatus.ACTIVE))
        .thenReturn(true);

    assertThat(service.createDraft(request(NAAS_ID, "v1.1.0")).body().path("id").asText())
        .isEqualTo("ispec-track");
  }

  @Test
  @DisplayName("Order: VERSION_INVALID, then VERSION_IN_USE, then the shape rules, then the limit")
  void versionThenShapeThenLimit() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track(SPEC_KEY, 1)));
    when(repository.existsBySpecIdAndVersion("ispec-track", "v1.0.0")).thenReturn(true);
    when(repository.countBySpecIdAndLifecycleStatus(
            "ispec-track", SpecificationLifecycleStatus.DRAFT))
        .thenReturn(3L);
    ObjectNode invalidVersion = request(NAAS_ID, "v2.0.0");
    invalidVersion.put("name", " ");
    ObjectNode inUse = request(NAAS_ID, "v1.0.0");
    inUse.put("name", " ");
    ObjectNode shape = request(NAAS_ID, "v1.1.0");
    shape.put("name", " ");
    ObjectNode limit = request(NAAS_ID, "v1.1.0");

    assertThatThrownBy(() -> service.createDraft(invalidVersion))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("VERSION_INVALID"));
    assertThatThrownBy(() -> service.createDraft(inUse))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("VERSION_IN_USE"));
    verify(repository, never())
        .countBySpecIdAndLifecycleStatus(anyString(), any(SpecificationLifecycleStatus.class));
    assertThatThrownBy(() -> service.createDraft(shape))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("VALIDATION_FAILED"));
    verify(repository, never())
        .countBySpecIdAndLifecycleStatus(anyString(), any(SpecificationLifecycleStatus.class));
    assertThatThrownBy(() -> service.createDraft(limit))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("DRAFT_LIMIT_REACHED"));
    verify(repository, never()).saveAndFlush(any());
  }

  @Test
  @DisplayName("ID-AC-151: a track with room for one more takes a create")
  void roomForOneMore() {
    when(tracks.findByNaasIdForUpdate(NAAS_ID)).thenReturn(Optional.of(track(SPEC_KEY, 1)));
    when(repository.countBySpecIdAndLifecycleStatus(
            "ispec-track", SpecificationLifecycleStatus.DRAFT))
        .thenReturn(2L);

    service.createDraft(request(NAAS_ID, "v1.1.0"));

    verify(repository).saveAndFlush(any(IntentSpecificationRecord.class));
  }

  @Test
  @DisplayName("Order: the next major is one above the highest the specKey ever had")
  void nextMajorIsOneAboveTheHighest() {
    when(tracks.findHighestNaasMajorVersion(SPEC_KEY))
        .thenReturn(Optional.of(BigInteger.valueOf(4)));

    assertThatThrownBy(() -> service.createDraft(request(NAAS_ID, "v4.0.0")))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("VERSION_INVALID"));
    assertThatThrownBy(() -> service.createDraft(request(NAAS_ID, "v5.1.0")))
        .satisfies(failure -> assertThat(reasonOf(failure)).isEqualTo("VERSION_INVALID"));
    assertThat(
            service.createDraft(request(NAAS_ID, "v5.0.0")).body().path("naasMajorVersion").asInt())
        .isEqualTo(5);
  }

  @Test
  @DisplayName("Order: the group check keeps its place, before the lock")
  void groupCheckFirst() {
    service.createDraft(request(NAAS_ID, "v1.0.0"));

    InOrder order = inOrder(groupBinding, lock);
    order.verify(groupBinding).checkCreate(SPEC_KEY);
    order.verify(lock).lock(PLAIN_ID);
  }

  @Test
  @DisplayName("Order: Location is a server-managed field of a create, and reaches no lock")
  void locationIsServerManaged() {
    ObjectNode request = request(NAAS_ID, "v1.0.0");
    request.put("Location", "/somewhere");

    assertThatThrownBy(() -> service.createDraft(request))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("Location");
    verifyNoInteractions(lock, tracks);
  }

  @Test
  @DisplayName("Order: the lower-case etag is not a server-managed field, so the create goes on")
  void lowerCaseEtagIsNotServerManaged() {
    ObjectNode request = request(NAAS_ID, "v1.0.0");
    request.put("etag", "anything");

    service.createDraft(request);

    verify(lock).lock(PLAIN_ID);
  }

  @Test
  @DisplayName(
      "Order: the specKey is trimmed by the Unicode White_Space set before the group check")
  void specKeyIsTrimmedByTheWhiteSpaceSet() {
    ObjectNode request = request(NAAS_ID, "v1.0.0");
    request.put("specKey", "\u00a0\u3000" + SPEC_KEY + "\u2003");

    var outcome = service.createDraft(request);

    verify(groupBinding).checkCreate(SPEC_KEY);
    verify(lock).lock(PLAIN_ID);
    assertThat(outcome.body().path("specKey").asText()).isEqualTo(SPEC_KEY);
  }

  @Test
  @DisplayName(
      "Order: a specKey of only White_Space, or with U+0000 or a lone surrogate, is unusable")
  void unusableSpecKeys() {
    for (String key : new String[] {"\u00a0\u3000", "a\u0000b", "a\ud800b"}) {
      ObjectNode request = request(NAAS_ID, "v1.0.0");
      request.put("specKey", key);

      assertThatThrownBy(() -> service.createDraft(request))
          .isInstanceOf(ValidationFailedException.class)
          .hasMessageContaining("specKey is required");
    }
    verifyNoInteractions(lock, tracks);
  }

  @Test
  @DisplayName("Order: the 256-character limit counts after the White_Space trim")
  void lengthCountsAfterTheTrim() {
    ObjectNode atLimit = request(NAAS_ID, "v1.0.0");
    atLimit.put("specKey", "\u00a0a" + "-".repeat(254) + "b\u3000");
    ObjectNode over = request(NAAS_ID, "v1.0.0");
    over.put("specKey", "\u00a0a" + "-".repeat(255) + "b\u3000");

    service.createDraft(atLimit);
    assertThatThrownBy(() -> service.createDraft(over))
        .isInstanceOf(SpecKeyTooLongException.class)
        .hasMessageContaining("256");
  }
}
