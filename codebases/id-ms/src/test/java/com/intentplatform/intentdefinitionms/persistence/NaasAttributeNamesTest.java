package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The names of the NaaS attributes of a definition (ID MS Specification section 3.19, "NaaS
 * attributes"). A name is written once, here, and the create, edit and view code use the constants.
 */
class NaasAttributeNamesTest {

  @Test
  @DisplayName("The names are the JSON names of the contract")
  void theNamesAreTheContractNames() {
    assertThat(NaasAttributeNames.NAAS_ID).isEqualTo("naasId");
    assertThat(NaasAttributeNames.NAAS_MAJOR_VERSION).isEqualTo("naasMajorVersion");
    assertThat(NaasAttributeNames.NAAS_LIFECYCLE_STATUS).isEqualTo("naasLifecycleStatus");
    assertThat(NaasAttributeNames.NAAS_PUBLICATION_STATE).isEqualTo("naasPublicationState");
    assertThat(NaasAttributeNames.NAAS_REQUESTED_STATUS).isEqualTo("naasRequestedStatus");
    assertThat(NaasAttributeNames.NAAS_PUBLICATION_CODE).isEqualTo("naasPublicationCode");
    assertThat(NaasAttributeNames.NAAS_PUBLICATION_MESSAGE).isEqualTo("naasPublicationMessage");
    assertThat(NaasAttributeNames.NAAS_VERSION).isEqualTo("naasVersion");
  }

  @Test
  @DisplayName("A create may send only naasId and version; every other NaaS attribute is refused")
  void theAttributesACreateMayNotSend() {
    assertThat(NaasAttributeNames.NOT_ALLOWED_ON_CREATE)
        .containsExactlyInAnyOrder(
            "naasVersion",
            "naasPublicationState",
            "naasPublicationCode",
            "naasPublicationMessage",
            "naasRequestedStatus",
            "naasLifecycleStatus",
            "naasMajorVersion");
  }

  @Test
  @DisplayName("The stages a caller may set on a DRAFT are the four of the contract, with a space")
  void theDraftStages() {
    assertThat(NaasAttributeNames.DRAFT_STAGES)
        .containsExactly("In Study", "In Design", "In Test", "Rejected");
    assertThat(NaasAttributeNames.STAGE_IN_STUDY).isEqualTo("In Study");
  }
}
