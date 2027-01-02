// The resource tree of a response (contract section 4): the nodes in knowledge.resources and in
// every contains at any depth, and the tree rules of section 8 that no schema can express, with
// the classSla keys of knowledge.profile under RESP_SLA_UNKNOWN_TARGET, containment links under
// RESP_CONTAINMENT_UNRESOLVED and RESP_CONTAINMENT_CYCLE, and a node anywhere else in the body
// under RESP_NODE_MISPLACED. They need no request, so they run on any status, and on a body that
// fails its schema: every read tolerates any shape, and every walk is iterative, so a
// malformed tree never throws. Messages name the rule only, never a resourceId, key or type from
// the body. Resource ids, the resourceId of a node or of a relationship item, compare with ASCII
// letters folded in RESP_NODE_CYCLE, RESP_NODE_CONFLICT, RESP_CONTAINMENT_UNRESOLVED and
// RESP_CONTAINMENT_CYCLE (contract section 4, Rules; II-AC-058); every other value, a resourceId
// inside an unknown member included, compares exactly.
import { isDeepStrictEqual } from "node:util";
import { items, member, memberAt, pointer } from "./json.ts";
import type { Violation } from "./types.ts";

/** One node object of the tree and where it sits. */
export interface TreeNode {
  readonly node: object;
  /** Unescaped JSON Pointer tokens of the node, from the body's root. */
  readonly at: readonly (string | number)[];
  /** The node whose contains holds this one; undefined for a top-level node. */
  readonly parent: TreeNode | undefined;
}

function isObject(value: unknown): value is object {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

const ASCII_CAPITAL = /[A-Z]/g;
const ASCII_CASE_OFFSET = 0x20;

/**
 * A resource id with its ASCII letters folded (contract section 4, Rules): each code unit A to Z
 * (U+0041 to U+005A) becomes a to z, and every other code unit stays as it is. It is not a locale
 * or Unicode case mapping, which also maps letters outside ASCII (the Kelvin sign to k, ſ to S):
 * the contract folds ASCII letters only, so the rule is the same in every language.
 */
function foldId(id: string): string {
  return id.replace(ASCII_CAPITAL, (letter) => String.fromCharCode(letter.charCodeAt(0) + ASCII_CASE_OFFSET));
}

/** A shallow copy of `value`, own members only, with its resourceId folded when it is text. */
function copyWithFoldedId(value: object): Record<string, unknown> {
  const copy = Object.fromEntries(Object.entries(value as Record<string, unknown>));
  const id = member(copy, "resourceId");
  if (typeof id === "string") copy.resourceId = foldId(id);
  return copy;
}

/**
 * A copy of `node` for RESP_NODE_CONFLICT's comparison, with every resource id in it folded: its
 * own resourceId, those of the nodes in its contains at any depth, and those of their relationship
 * items, whatever the relationship type. Only those objects and their contains and relationships
 * arrays are copied; every other member is kept as it is, so it still compares exactly, a
 * resourceId inside an unknown member included. Iterative, like every walk here.
 */
function withFoldedIds(node: object): Record<string, unknown> {
  const root = copyWithFoldedId(node);
  const pending = [root];
  for (let copy = pending.pop(); copy !== undefined; copy = pending.pop()) {
    const relationships = member(copy, "relationships");
    if (Array.isArray(relationships)) {
      copy.relationships = relationships.map((item: unknown) => (isObject(item) ? copyWithFoldedId(item) : item));
    }
    const contains = member(copy, "contains");
    if (Array.isArray(contains)) {
      copy.contains = contains.map((child: unknown) => {
        if (!isObject(child)) return child;
        const childCopy = copyWithFoldedId(child);
        pending.push(childCopy);
        return childCopy;
      });
    }
  }
  return root;
}

/**
 * Every node object of the tree in depth-first pre-order, each repeat included. Only
 * knowledge.resources and contains are followed; an item that is not an object, and a contains
 * that is not an array, are skipped.
 */
export function treeNodes(response: unknown): TreeNode[] {
  const nodes: TreeNode[] = [];
  const pending: TreeNode[] = [];
  const pushChildren = (list: unknown, at: readonly (string | number)[], parent: TreeNode | undefined): void => {
    // Pushed last to first, so the first child is visited first.
    const children = [...items(list).entries()].filter(([, child]) => isObject(child)).reverse();
    for (const [index, child] of children) pending.push({ node: child as object, at: [...at, index], parent });
  };
  pushChildren(memberAt(response, ["knowledge", "resources"]), ["knowledge", "resources"], undefined);
  for (let next = pending.pop(); next !== undefined; next = pending.pop()) {
    nodes.push(next);
    pushChildren(member(next.node, "contains"), [...next.at, "contains"], next);
  }
  return nodes;
}

/**
 * RESP_SLA_UNKNOWN_TARGET: one violation per target-name key that is not an own member of
 * knowledge.profile.targetNames, with no profile or no targetNames map making every key unknown.
 * The keys are those of each node's sla and those inside each knowledge.profile.classSla entry;
 * classSla is checked whenever it is an object, with or without knowledge.resources, and its
 * resource-class keys are not target names, so they are not checked. A value that is not an
 * object is skipped.
 */
function slaViolations(response: unknown, nodes: readonly TreeNode[]): Violation[] {
  const targetNames = memberAt(response, ["knowledge", "profile", "targetNames"]);
  const known = (key: string): boolean => isObject(targetNames) && Object.hasOwn(targetNames, key);
  const unknownKeys = (values: unknown, at: readonly (string | number)[]): Violation[] => {
    if (!isObject(values)) return [];
    return Object.keys(values)
      .filter((key) => !known(key))
      .map((key) => ({
        rule: "RESP_SLA_UNKNOWN_TARGET" as const,
        path: pointer(...at, key),
        message: "an sla or classSla key is not a name in knowledge.profile.targetNames",
      }));
  };
  const classSla = memberAt(response, ["knowledge", "profile", "classSla"]);
  const classes = isObject(classSla) ? Object.entries(classSla) : [];
  return [
    ...nodes.flatMap(({ node, at }) => unknownKeys(member(node, "sla"), [...at, "sla"])),
    ...classes.flatMap(([resourceClass, values]) =>
      unknownKeys(values, ["knowledge", "profile", "classSla", resourceClass]),
    ),
  ];
}

/**
 * The folded resourceIds of a node's ancestors. Only text can match a node's own, so an ancestor
 * whose resourceId is not text adds none.
 */
function ancestorIds(entry: TreeNode): string[] {
  const ids: string[] = [];
  for (let parent = entry.parent; parent !== undefined; parent = parent.parent) {
    const id = member(parent.node, "resourceId");
    if (typeof id === "string") ids.push(foldId(id));
  }
  return ids;
}

/**
 * RESP_NODE_CYCLE and RESP_NODE_CONFLICT, in one walk in pre-order, with resourceIds folded. A
 * node whose resourceId is one of its ancestors' is a cycle: it is reported once, not compared,
 * and the walk skips everything under it. Any other repeat of a resourceId is compared with its
 * first occurrence, key order ignored, every member included and every resource id in both folded
 * (withFoldedIds), and reported when it differs. A node whose resourceId is not text takes part in
 * neither rule; the schema reports it.
 */
function identityViolations(nodes: readonly TreeNode[]): Violation[] {
  const first = new Map<string, object>();
  const skipped = new Set<TreeNode>();
  const violations: Violation[] = [];
  for (const entry of nodes) {
    if (entry.parent !== undefined && skipped.has(entry.parent)) {
      skipped.add(entry);
      continue;
    }
    const written = member(entry.node, "resourceId");
    if (typeof written !== "string") continue;
    const id = foldId(written);
    if (ancestorIds(entry).includes(id)) {
      skipped.add(entry);
      violations.push({
        rule: "RESP_NODE_CYCLE",
        path: pointer(...entry.at),
        message: "a node's resourceId is also the resourceId of one of its ancestors",
      });
      continue;
    }
    const earlier = first.get(id);
    if (earlier === undefined) first.set(id, entry.node);
    else if (!isDeepStrictEqual(withFoldedIds(earlier), withFoldedIds(entry.node))) {
      violations.push({
        rule: "RESP_NODE_CONFLICT",
        path: pointer(...entry.at),
        message: "a repeated resourceId's node differs from its first occurrence",
      });
    }
  }
  return violations;
}

/**
 * The containment types: the own keys of knowledge.profile.relationshipTypes whose meaning is
 * exactly "containment". With no profile or no relationshipTypes map, there are none.
 */
function containmentTypes(response: unknown): ReadonlySet<string> {
  const types = memberAt(response, ["knowledge", "profile", "relationshipTypes"]);
  if (!isObject(types)) return new Set();
  return new Set(
    Object.entries(types)
      .filter(([, type]) => member(type, "meaning") === "containment")
      .map(([name]) => name),
  );
}

/** A containment link: a relationship item, on a placed node, whose type is a containment type. */
interface ContainmentLink {
  readonly from: TreeNode;
  /** The resourceId it names as the container of `from`, as written. */
  readonly target: string;
  readonly at: readonly (string | number)[];
}

/** The containment links on `nodes`; an item that is not an object, or names no text, is skipped. */
function containmentLinks(nodes: readonly TreeNode[], types: ReadonlySet<string>): ContainmentLink[] {
  return nodes.flatMap((entry) =>
    [...items(member(entry.node, "relationships")).entries()].flatMap(([index, item]) => {
      const type = member(item, "type");
      const target = member(item, "resourceId");
      if (typeof type !== "string" || !types.has(type) || typeof target !== "string") return [];
      return [{ from: entry, target, at: [...entry.at, "relationships", index] }];
    }),
  );
}

/**
 * The strongly connected group of every vertex, where `edges.at(v)` holds the out-edges of vertex
 * v, by an iterative Tarjan walk, so a long chain needs no call stack. Groups are numbered from 0.
 */
function componentsOf(edges: readonly (readonly number[])[]): Map<number, number> {
  const order = new Map<number, number>();
  const low = new Map<number, number>();
  const component = new Map<number, number>();
  const stack: number[] = [];
  const open = new Set<number>();
  let groups = 0;
  const enter = (vertex: number): void => {
    low.set(vertex, order.size);
    order.set(vertex, order.size);
    stack.push(vertex);
    open.add(vertex);
  };
  for (const root of edges.keys()) {
    if (order.has(root)) continue;
    enter(root);
    const frames = [{ vertex: root, next: 0 }];
    for (let frame = frames.at(-1); frame !== undefined; frame = frames.at(-1)) {
      const target = edges.at(frame.vertex)?.at(frame.next);
      if (target !== undefined) {
        frame.next += 1;
        if (!order.has(target)) {
          enter(target);
          frames.push({ vertex: target, next: 0 });
        } else if (open.has(target)) {
          low.set(frame.vertex, Math.min(low.get(frame.vertex) ?? 0, order.get(target) ?? 0));
        }
        continue;
      }
      frames.pop();
      const vertexLow = low.get(frame.vertex) ?? 0;
      const parent = frames.at(-1);
      if (parent !== undefined) low.set(parent.vertex, Math.min(low.get(parent.vertex) ?? 0, vertexLow));
      if (vertexLow !== order.get(frame.vertex)) continue;
      for (let popped = stack.pop(); popped !== undefined; popped = stack.pop()) {
        open.delete(popped);
        component.set(popped, groups);
        if (popped === frame.vertex) break;
      }
      groups += 1;
    }
  }
  return component;
}

/**
 * RESP_CONTAINMENT_UNRESOLVED and RESP_CONTAINMENT_CYCLE, with resourceIds folded. A containment
 * link on a placed node whose resourceId names no placed node is unresolved, reported at its
 * relationship item, once per occurrence of the node that carries it. The container graph has a
 * vertex per placed folded resourceId, numbered in pre-order of first occurrence, a nesting edge
 * from each child to its parent and a link edge from each node to the container its folded
 * resourceId names. A strongly connected group that holds a link edge is a cycle that needs a
 * link; it is reported once, at its lowest-numbered node, the first in document order. A cycle of
 * nesting alone is RESP_NODE_CYCLE's to report.
 */
function containmentViolations(response: unknown, nodes: readonly TreeNode[]): Violation[] {
  const types = containmentTypes(response);
  if (types.size === 0) return [];
  const vertex = new Map<string, number>();
  const firstAt: (readonly (string | number)[])[] = [];
  const edges: number[][] = [];
  const vertexOfId = (id: unknown): number | undefined => (typeof id === "string" ? vertex.get(foldId(id)) : undefined);
  const vertexOf = (entry: TreeNode | undefined): number | undefined => vertexOfId(member(entry?.node, "resourceId"));
  for (const entry of nodes) {
    const written = member(entry.node, "resourceId");
    if (typeof written !== "string") continue;
    const id = foldId(written);
    if (vertex.has(id)) continue;
    vertex.set(id, firstAt.length);
    firstAt.push(entry.at);
    edges.push([]);
  }
  for (const entry of nodes) {
    const child = vertexOf(entry);
    const parent = vertexOf(entry.parent);
    if (child !== undefined && parent !== undefined) edges.at(child)?.push(parent);
  }
  const violations: Violation[] = [];
  const linkEdges: (readonly [number, number])[] = [];
  for (const link of containmentLinks(nodes, types)) {
    const container = vertexOfId(link.target);
    if (container === undefined) {
      violations.push({
        rule: "RESP_CONTAINMENT_UNRESOLVED",
        path: pointer(...link.at),
        message: "a containment link names no placed node in the response",
      });
      continue;
    }
    const contained = vertexOf(link.from);
    if (contained === undefined) continue;
    edges.at(contained)?.push(container);
    linkEdges.push([contained, container]);
  }
  const component = componentsOf(edges);
  const cyclic = new Set(
    linkEdges
      .filter(([contained, container]) => component.get(contained) === component.get(container))
      .map(([contained]) => component.get(contained)),
  );
  const reported = new Set<number | undefined>();
  for (const [index, at] of firstAt.entries()) {
    const group = component.get(index);
    if (!cyclic.has(group) || reported.has(group)) continue;
    reported.add(group);
    violations.push({
      rule: "RESP_CONTAINMENT_CYCLE",
      path: pointer(...at),
      message: "a node is its own container through nesting and containment links",
    });
  }
  return violations;
}

/** True for the contract's node: an object with both resourceId and resourceType. */
function isNode(value: object): boolean {
  return member(value, "resourceId") !== undefined && member(value, "resourceType") !== undefined;
}

/** One value of the placement walk and where it sits. */
interface PlacementEntry {
  readonly value: unknown;
  readonly at: readonly (string | number)[];
  /** For an object, whether it sits in a placed position; for an array, whether its items do. */
  readonly placed: boolean;
}

/**
 * RESP_NODE_MISPLACED: one violation per node outside a placed position, found by an iterative walk
 * of the whole body. The placed positions are those treeNodes walks: the items of
 * knowledge.resources under the body's knowledge, and the items of the contains of an object in a
 * placed position. The walk does not descend into a misplaced node, so the outermost one is
 * reported once; the other rules read treeNodes only, so they do not check its data.
 */
function misplacedViolations(response: unknown): Violation[] {
  const violations: Violation[] = [];
  const pending: PlacementEntry[] = [{ value: response, at: [], placed: false }];
  for (let next = pending.pop(); next !== undefined; next = pending.pop()) {
    const { value, at, placed } = next;
    if (Array.isArray(value)) {
      for (const [index, item] of value.entries()) {
        pending.push({ value: item, at: [...at, index], placed: placed && isObject(item) });
      }
      continue;
    }
    if (!isObject(value)) continue;
    if (!placed && isNode(value)) {
      violations.push({
        rule: "RESP_NODE_MISPLACED",
        path: pointer(...at),
        message: "a node sits outside knowledge.resources and the contains of a placed node",
      });
      continue;
    }
    const isKnowledge = at.length === 1 && at[0] === "knowledge";
    for (const [key, child] of Object.entries(value)) {
      const holdsPlaced =
        Array.isArray(child) && ((placed && key === "contains") || (isKnowledge && key === "resources"));
      pending.push({ value: child, at: [...at, key], placed: holdsPlaced });
    }
  }
  return violations;
}

/** The tree rules over `response` and the nodes treeNodes found in it. */
export function treeViolations(response: unknown, nodes: readonly TreeNode[]): Violation[] {
  return [
    ...slaViolations(response, nodes),
    ...identityViolations(nodes),
    ...containmentViolations(response, nodes),
    ...misplacedViolations(response),
  ];
}
