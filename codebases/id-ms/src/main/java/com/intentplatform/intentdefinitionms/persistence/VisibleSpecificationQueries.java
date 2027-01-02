package com.intentplatform.intentdefinitionms.persistence;

import java.util.List;

/**
 * The two statements that answer a list for a caller who may see only a set of specification keys.
 * The keys travel as one array parameter, so a set of any size is one statement of fixed text. Both
 * calls take the filters of the plain list: a filter that is {@code null} or blank is absent, and
 * the status is the name of a {@link SpecificationLifecycleStatus}. Neither runs for a {@code null}
 * or empty key array; it is rejected, because a caller with no keys sees nothing and a caller with
 * every key takes the plain list.
 */
public interface VisibleSpecificationQueries {

  /**
   * The first {@code window} visible rows in creation order. Rows created at the same instant have
   * no defined order, as in the plain list.
   */
  List<IntentSpecificationRecord> findVisible(
      String[] keys, String status, String name, String version, int window);

  /** The number of visible rows, under the same predicates as {@link #findVisible}. */
  long countVisibleRows(String[] keys, String status, String name, String version);
}
