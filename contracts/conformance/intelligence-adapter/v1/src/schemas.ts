// Compiles the v1 ResolveRequest and ResolveResponse schemas as JSON Schema Draft 2020-12, the
// form contract section 3 (Versioning) and section 8 (Schema) require II MS to validate against.
// loadSchemaSet is the only function here that reads a file, within the harness's input limits.
import { join } from "node:path";
import { Ajv2020 } from "ajv/dist/2020.js";
import type { AnySchemaObject, ErrorObject, Logger, ValidateFunction } from "ajv/dist/2020.js";
import formatsModule from "ajv-formats";
import { readJsonFile } from "./files.ts";
import { escapeToken, member } from "./json.ts";
import type { SchemaCheck, SchemaError, SchemaSet } from "./types.ts";

// ajv-formats is a CommonJS module whose default export is the plugin itself.
const addFormats = formatsModule.default;

export const DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema";
export const REQUEST_SCHEMA_FILE = "resolve-request.schema.json";
export const RESPONSE_SCHEMA_FILE = "resolve-response.schema.json";

/**
 * Ajv logs strict-mode findings it does not treat as errors (strictTypes defaults to "log").
 * Routing its logger into a list keeps them off the console and out of the CLI's output while
 * every strict check that fails compilation still throws.
 */
function noteLogger(notes: string[]): Logger {
  const note = (...parts: unknown[]): void => {
    notes.push(parts.map(String).join(" "));
  };
  return { log: note, warn: note, error: note };
}

function toSchemaError(error: ErrorObject): SchemaError {
  const missing: unknown = error.keyword === "required" ? member(error.params, "missingProperty") : undefined;
  const path = typeof missing === "string" ? `${error.instancePath}/${escapeToken(missing)}` : error.instancePath;
  return { keyword: error.keyword, path, message: error.message ?? `fails ${error.keyword}` };
}

function compileValidator(ajv: Ajv2020, which: "request" | "response", schema: unknown): ValidateFunction {
  if (member(schema, "$schema") !== DRAFT_2020_12) {
    throw new Error(`the ${which} schema does not declare $schema ${DRAFT_2020_12}`);
  }
  try {
    return ajv.compile(schema as AnySchemaObject);
  } catch (cause) {
    throw new Error(`the ${which} schema does not compile`, { cause });
  }
}

function compile(ajv: Ajv2020, which: "request" | "response", schema: unknown): SchemaCheck {
  const validate = compileValidator(ajv, which, schema);
  return (value) => (validate(value) ? [] : (validate.errors ?? []).map(toSchemaError));
}

/** Compiles both parsed schemas. Throws when either is not Draft 2020-12 or does not compile. */
export function createSchemaSet(requestSchema: unknown, responseSchema: unknown): SchemaSet {
  const compileNotes: string[] = [];
  // Ajv's default strict mode stays on; strictRequired stays off by default because both schemas
  // use `not` over `required: ["contractVersion"]` and `required: ["operation"]`, members they do
  // not declare.
  const ajv = new Ajv2020({ allErrors: true, logger: noteLogger(compileNotes) });
  addFormats(ajv);
  return {
    request: compile(ajv, "request", requestSchema),
    response: compile(ajv, "response", responseSchema),
    compileNotes,
  };
}

async function readSchema(schemaDir: string, file: string): Promise<unknown> {
  // The directory is the operator's argument, so the harness can run on any copy of the schemas.
  return readJsonFile(join(schemaDir, file), file);
}

/** Reads resolve-request.schema.json and resolve-response.schema.json from `schemaDir`. */
export async function loadSchemaSet(schemaDir: string): Promise<SchemaSet> {
  const [requestSchema, responseSchema] = await Promise.all([
    readSchema(schemaDir, REQUEST_SCHEMA_FILE),
    readSchema(schemaDir, RESPONSE_SCHEMA_FILE),
  ]);
  return createSchemaSet(requestSchema, responseSchema);
}
