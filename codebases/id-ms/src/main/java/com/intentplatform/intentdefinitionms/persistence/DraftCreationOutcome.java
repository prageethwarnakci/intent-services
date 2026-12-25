package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** The created draft's response body and stored ETag, both taken from the write transaction. */
public record DraftCreationOutcome(ObjectNode body, String etag) {}
