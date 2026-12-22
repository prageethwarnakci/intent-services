# Intelligence adapter contract-conformance harness, v1

This package checks the Intelligence Adapter Contract: Knowledge Resolution, contract major v1, on bodies, bindings and the adapter lookup alone. It holds pure reference checkers, a fixture runner and a CLI. It calls no adapter and no II MS; the live-adapter suites reuse these checkers.

## Versions

| Tool    | Version                                     |
| ------- | ------------------------------------------- |
| Node.js | 24.12.0, from `baseline/intent/devbox.json` |
| npm     | 11.6.2, bundled with that Node.js           |

Every dependency is pinned exactly in `package.json` and locked in `package-lock.json`, per the TypeScript version baseline, sections 2 and 2A. There is no build step: Node.js runs `src/cli.ts` with its built-in type stripping, so the source uses erasable TypeScript syntax only.

## Run

From this directory, inside `devbox shell` or with the devbox Node.js on `PATH`:

| Command                                                                         | What it does                                                       |
| ------------------------------------------------------------------------------- | ------------------------------------------------------------------ |
| `npm ci`                                                                        | Installs the locked dependencies.                                  |
| `npm test`                                                                      | Runs the Vitest suite.                                             |
| `npm run coverage`                                                              | Runs the suite with the coverage thresholds of `vitest.config.ts`. |
| `npm run lint`                                                                  | ESLint with `typescript-eslint` and `eslint-plugin-security`.      |
| `npm run format:check`                                                          | Prettier check.                                                    |
| `npm run typecheck`                                                             | `tsc` type check; nothing is emitted.                              |
| `npm run conformance -- --schemas <dir> --examples <dir> [--format text\|json]` | Runs every fixture under `<dir>/valid` and `<dir>/invalid`.        |

For the repository's copy:

```sh
npm run conformance -- --schemas ../../../schemas/intelligence-adapter/v1 --examples ../../../examples/intelligence-adapter/v1
```

The CLI exits 0 when every fixture behaved as expected, 1 when at least one did not, and 2 on a usage or input error. An input error includes a JSON file over 4,194,304 bytes, nested deeper than 64 levels, not valid UTF-8 or starting with a byte order mark, and a `.json` entry in `valid/` or `invalid/` that is not a regular file. Its output names files, rule ids and JSON Pointer paths, never a fixture body, and escapes control characters in names and paths printed as text.

The fixture test reads the repository's v1 copies by default; `CONFORMANCE_SCHEMAS` and `CONFORMANCE_EXAMPLES` point it at another copy, such as a published one.

## Rules and fixtures

The rule catalogue lists each rule and its contract and acceptance-criterion backing.

- A fixture's name selects its schema: `resolve-<kind>-<case>.json`, with the kind `request` or `response`.
- A response is also checked against the valid request whose case is the longest prefix of its own. A response with no such request gets its schema and the tree rules only.
- `expected-failures.json` gives each invalid fixture its rule and path, and the Ajv keyword for a schema rule.
- An invalid fixture with no entry, or an entry with no fixture, fails the run.
- A request's `context` is measured as compact UTF-8 JSON: the UTF-8 bytes of `JSON.stringify` of the parsed value, so a fixture's own whitespace does not count. Over 65,536 bytes fails `REQ_CONTEXT_SIZE_LIMIT`.
- A request that was valid before v1 defined `context` is now invalid if its `context` is not an object or exceeds 64 KiB (Intelligence Adapter Contract: Knowledge Resolution, section 3, Versioning).
