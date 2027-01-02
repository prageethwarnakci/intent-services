package com.intentplatform.intentdefinitionms.persistence;

import java.util.List;
import java.util.Set;

/**
 * The names of the NaaS attributes of a definition, and the values of the stage a caller may set on
 * a DRAFT (ID MS Specification section 3.19, "NaaS attributes"). Each name is written here once;
 * the create, edit and view code use these constants.
 */
public final class NaasAttributeNames {

  public static final String NAAS_ID = "naasId";
  public static final String NAAS_MAJOR_VERSION = "naasMajorVersion";
  public static final String NAAS_LIFECYCLE_STATUS = "naasLifecycleStatus";
  public static final String NAAS_PUBLICATION_STATE = "naasPublicationState";
  public static final String NAAS_REQUESTED_STATUS = "naasRequestedStatus";
  public static final String NAAS_PUBLICATION_CODE = "naasPublicationCode";
  public static final String NAAS_PUBLICATION_MESSAGE = "naasPublicationMessage";

  /** A name no definition has; a caller that sends it is refused like any other NaaS attribute. */
  public static final String NAAS_VERSION = "naasVersion";

  /** The stage every DRAFT starts at. */
  public static final String STAGE_IN_STUDY = "In Study";

  public static final String STAGE_IN_DESIGN = "In Design";
  public static final String STAGE_IN_TEST = "In Test";
  public static final String STAGE_REJECTED = "Rejected";

  /** The stage of an activated definition; a caller never sets it on a DRAFT. */
  public static final String STAGE_ACTIVE = "Active";

  /** The stages a caller may set on a DRAFT, matched exactly, letter case and space included. */
  public static final List<String> DRAFT_STAGES =
      List.of(STAGE_IN_STUDY, STAGE_IN_DESIGN, STAGE_IN_TEST, STAGE_REJECTED);

  /**
   * The NaaS attributes a create may not send. A create sends {@code naasId} and {@code version}
   * only; ID MS sets the others.
   */
  public static final Set<String> NOT_ALLOWED_ON_CREATE =
      Set.of(
          NAAS_VERSION,
          NAAS_PUBLICATION_STATE,
          NAAS_PUBLICATION_CODE,
          NAAS_PUBLICATION_MESSAGE,
          NAAS_REQUESTED_STATUS,
          NAAS_LIFECYCLE_STATUS,
          NAAS_MAJOR_VERSION);

  private NaasAttributeNames() {}
}
