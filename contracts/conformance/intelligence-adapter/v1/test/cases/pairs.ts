// Request and response pairs built from the v1 valid fixtures. Each call reads the files again,
// so every test gets its own copies to mutate.
import { type JsonObject, validFixture } from "./repo.ts";

export interface Pair {
  readonly request: JsonObject;
  readonly response: JsonObject;
}

/**
 * resolve, hospital: one location service node with all three target kinds and an sla, and two
 * access-resource nodes; a profile declaring its resource types, roles, relationship types and
 * target names, with no classSla. The request asks for 200 candidates and seven knowledge kinds,
 * profile last.
 */
export function hospitalResolvePair(): Pair {
  return {
    request: validFixture("resolve-request-hospital.json"),
    response: validFixture("resolve-response-hospital.json"),
  };
}

/**
 * resolve, box migration, in the linked form: nine node objects (BOX_MIGRATION_NODE_COUNT) under six
 * top-level nodes. box-1 holds its port and box-2 its two ports in contains; spe-1 stands alone; svc-1,
 * svc-3 and svc-5 are each written once, at the top level, with supportedBy links to their boxes and
 * carriedOn links to their ports. The profile declares both types with the meaning containment, all
 * three target kinds, and a classSla for critical-gold, standard and best-effort, each holding
 * minAvailabilityPercent only. The request asks for 500 candidates.
 */
export function boxMigrationResolvePair(): Pair {
  return {
    request: validFixture("resolve-request-box-migration.json"),
    response: validFixture("resolve-response-box-migration.json"),
  };
}

/** Every node object of the linked box-migration response: box-1 2, box-2 3, spe-1 1, three services 3. */
export const BOX_MIGRATION_NODE_COUNT = 9;

interface Link {
  readonly type: string;
  readonly resourceId: string;
}

/**
 * resolve, box migration, in the nested form the tree-rule fixtures keep: the linked response with
 * each service moved, without its relationships, into every port it is carriedOn, in link order. So
 * svc-1 and svc-5 sit in box-1's port and svc-3 repeats identically in both ports of box-2: ten node
 * objects (NESTED_BOX_MIGRATION_NODE_COUNT) under three top-level nodes, box-1, box-2 and spe-1, and
 * no containment link. The profile and the request are the linked pair's.
 */
export function nestedBoxMigrationResolvePair(): Pair {
  const { request, response } = boxMigrationResolvePair();
  const knowledge = response.knowledge as JsonObject;
  const resources = knowledge.resources as JsonObject[];
  const ports = new Map<unknown, JsonObject>();
  for (const device of resources) {
    for (const port of (device.contains as JsonObject[] | undefined) ?? []) ports.set(port.resourceId, port);
  }
  for (const service of resources.filter((node) => node.resourceType === "service")) {
    const { relationships, ...bare } = service;
    for (const link of relationships as Link[]) {
      const port = ports.get(link.resourceId);
      if (link.type !== "carriedOn" || port === undefined) continue;
      port.contains = [...((port.contains as JsonObject[] | undefined) ?? []), structuredClone(bare)];
    }
  }
  knowledge.resources = resources.filter((node) => node.resourceType !== "service");
  return { request, response };
}

/** Every node object of the nested box-migration response, each repeat counted: box-1 4, box-2 5, spe-1 1. */
export const NESTED_BOX_MIGRATION_NODE_COUNT = 10;

/**
 * The test's own count of node objects in knowledge.resources and every contains, at any depth,
 * each repeat included: the reading of contract section 4 the fixtures are counted against.
 */
export function countNodes(response: unknown): number {
  const count = (list: unknown): number =>
    Array.isArray(list)
      ? list.reduce<number>(
          (total, node) =>
            node !== null && typeof node === "object" && !Array.isArray(node)
              ? total + 1 + count((node as Record<string, unknown>).contains)
              : total,
          0,
        )
      : 0;
  const knowledge = (response as Record<string, unknown> | null)?.knowledge;
  return count((knowledge as Record<string, unknown> | undefined)?.resources);
}

/**
 * The valid request an invalid response fixture pairs with when no request case is a prefix of its
 * own. The call has no operation (contract section 3, Call), so there is one default for every
 * response.
 */
export const DEFAULT_REQUEST = "resolve-request-hospital.json";
