package com.intentplatform.intentdefinitionms.persistence;

/**
 * The record a retire made {@code RETIRED}: its specification id, version and draft id, so callers
 * can refresh the read cache entries that name it after the commit.
 */
public record RetiredSpecification(String specId, String version, String draftId) {}
