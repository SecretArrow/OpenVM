# Contributing to OpenVM

Thank you for considering a contribution. OpenVM is developed in a strict,
spec-driven way: the source of truth is [`SPEC.md`](SPEC.md), and builds happen only in
GitHub Actions. Please read this file before opening a pull request.

## 1. Spec-driven workflow

- [`SPEC.md`](SPEC.md) is **authoritative**. Every change must be consistent with its
  pins (versions, package/namespace names, CI contracts, bridge protocol, UI rules).
  If your change requires changing a pin, state that explicitly in your pull request and
  update `SPEC.md` in the same commit — a change that silently diverges from `SPEC.md`
  will be rejected.
- Features are implemented for **both platforms** (Android and Desktop) unless the
  difference comes from the host engine itself (for example: `directBackend()` on desktop
  versus the in-app Wisp proxy on Android). Note any intentional platform difference in
  the pull request description.
- New behavior must come with tests following the testing contract in `SPEC.md` §3:
  engine unit tests (`node:test`) for shared logic, real-VM e2e (`*.e2e.mjs`) for boot /
  exec / network behavior, pure-JVM Kotlin tests for the Android app (no emulator on CI),
  and desktop tests for the Electron app.
- UI language is Indonesian (`id`); code identifiers and comments are English. The UI
  rules are hard requirements: **no Snackbar, no Toast, no popup/dialog for status** —
  status appears as inline status chips and through the notification system — and the UI
  must respect insets (`enableEdgeToEdge()` + WindowInsets-driven padding).

## 2. CI-only builds (no local builds)

This project has a **no-local-builds policy**: nothing is compiled, bundled, or packaged
on contributor machines.

- Do not run `npm install`, `npm run build`, `gradle`, `docker`, or any packaging step
  locally, and do not commit generated artifacts (engine bundles, `unkernel.wasm`,
  `openvm-distro.erofs`, APKs — all of these are CI outputs and are gitignored).
- Large assets are produced by CI: the distro image by the `distro/` pipeline, engine
  bundles by esbuild, Android assets by `.github/scripts/prepare-android-assets.mjs`.
  The committed repository contains none of these files by design.
- **Push to `main`** triggers the full CI pipeline (engine lint + unit + real-VM e2e,
  distro build + distro e2e, Android lint + unit, desktop tests) and publishes a
  prerelease. **Pushing a tag `v*`** produces the signed stable release. See
  [`docs/RELEASE.md`](docs/RELEASE.md) for the exact flow, required GitHub secrets, and
  the APK naming matrix.
- There is no committed Gradle wrapper; CI installs Gradle 8.11.1 via `gradle-actions`.
  Verify your Kotlin/Java changes by reasoning plus the JVM unit tests that CI runs —
  do not try to reproduce the Android build locally.
- A pull request is only complete when CI is green. Reviewers look at the CI run, not at
  local output.

## 3. Autofix workflow

CI runs an autofix pass on `main` for mechanical, safe fixes:

- **What it does:** applies `eslint --fix` to `engine/` and `webui/` and normalizes
  obvious formatting; it never changes logic, versions, pins, `SPEC.md`, workflows, or
  anything under `android/` or `distro/`.
- **When it runs:** on `main` after CI lint fails, and it re-pushes the fixed commits.
  If a fix cannot be applied mechanically, CI fails normally and a human must fix it.
- **Commit style:** autofix commits are `chore(autofix): <what was fixed>` and contain
  only the mechanical changes described above.
- Autofix output still goes through the full CI pipeline, so every fix is verified before
  it lands. You never need to run formatters locally.

## 4. Commits and branches

- **Branch:** development happens on `main` only. Work on short-lived branches and open
  pull requests against `main`; keep pull requests focused — one feature or fix each.
- **Commit messages:** [Conventional Commits](https://www.conventionalcommits.org/):
  `feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`, `ci:`, with an optional
  scope, for example `feat(android): restart action on vm_events notification` or
  `fix(engine): validate vm.cpus range in config merge`. Write the subject in English,
  imperative mood, no trailing period.
- Keep each commit self-contained and buildable by CI; never mix generated artifacts
  into a commit.

## 5. Docs and licensing

- If you add or upgrade a bundled component, update [`THIRD-PARTY.md`](THIRD-PARTY.md):
  add a row to the table with the verified license and source URL, and ship the license
  text verbatim in `docs/licenses/` (fetched from upstream — never reconstructed from
  memory). GPL components additionally require the compliance approach in `THIRD-PARTY.md`
  to be extended.
- Changes to Android practices should reference the applied skills in
  [`docs/ANDROID_SKILLS_APPLIED.md`](docs/ANDROID_SKILLS_APPLIED.md) so the mapping from
  guidance to code stays accurate.
