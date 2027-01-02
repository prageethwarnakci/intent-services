// ESLint flat configuration: typescript-eslint's type-checked rules plus eslint-plugin-security,
// which the TypeScript profile's verification lifecycle requires. The harness source under src/
// is held to the strict rule set, with every security finding an error, because it is the
// yardstick every adapter is measured against.
import { defineConfig, globalIgnores } from "eslint/config";
import security from "eslint-plugin-security";
import tseslint from "typescript-eslint";

const securityRulesAsErrors = Object.fromEntries(
  Object.keys(security.configs.recommended.rules).map((rule) => [rule, "error"]),
);

export default defineConfig(
  globalIgnores(["coverage/", "node_modules/"]),
  tseslint.configs.recommendedTypeChecked,
  security.configs.recommended,
  {
    languageOptions: {
      parserOptions: {
        projectService: { allowDefaultProject: ["eslint.config.js"] },
        tsconfigRootDir: import.meta.dirname,
      },
    },
    linterOptions: {
      reportUnusedDisableDirectives: "error",
    },
  },
  {
    files: ["src/**/*.ts"],
    extends: [tseslint.configs.strictTypeChecked],
    rules: securityRulesAsErrors,
  },
  {
    files: ["**/*.js"],
    extends: [tseslint.configs.disableTypeChecked],
  },
);
