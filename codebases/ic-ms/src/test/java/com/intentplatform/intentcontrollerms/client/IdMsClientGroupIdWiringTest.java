package com.intentplatform.intentcontrollerms.client;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The real application, started the way every existing test starts it, holds the lookup group
 * {@code platform-ic-ms} with no {@code intent.id-ms.group-id} set (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.2; capability {@code ic-ms-group-rules-file},
 * requirement "The lookup group is configured and checked").
 *
 * <p>{@code src/test/resources/application.yml} shadows the main {@code application.yml} entirely
 * and sets no group id, so the value read here can only come from the code of {@link
 * IdMsClientProperties}.
 */
@SpringBootTest
class IdMsClientGroupIdWiringTest {

  @Autowired private IdMsClientProperties properties;

  @Test
  @DisplayName("Application: with no group id set the lookup group is platform-ic-ms")
  void withNoGroupIdSetTheLookupGroupIsThePlatformGroup() {
    assertThat(properties.groupId()).isEqualTo("platform-ic-ms");
  }
}
