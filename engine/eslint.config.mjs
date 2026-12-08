import globals from "globals";

/** @type {import("eslint").Linter.Config[]} */
export default [
  {
    files: ["src/**/*.mjs", "test/**/*.mjs"],
    languageOptions: {
      ecmaVersion: 2024,
      sourceType: "module",
      globals: {
        ...globals.node,
      },
    },
    rules: {
      "no-unused-vars": "warn",
      "prefer-const": "error",
      "no-var": "error",
    },
  },
];
