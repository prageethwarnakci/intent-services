import { defineConfig } from "vitest/config";

// Coverage thresholds sit above the coverage policy's 80 / 70 floor because every line of the
// harness is validation logic, the policy's "critical logic" case.
export default defineConfig({
  test: {
    include: ["test/**/*.test.ts"],
    coverage: {
      provider: "v8",
      include: ["src/**/*.ts"],
      thresholds: {
        lines: 90,
        statements: 90,
        functions: 90,
        branches: 80,
      },
    },
  },
});
