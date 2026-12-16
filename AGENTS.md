# Agent rules for Clapchat

This is the source of the rules for coding agents; `CLAUDE.md` only includes this file.

## Language
Everything in this repository is in **English**: code, comments, commit messages, docs, issues, PRs, UI text.

## Read first
- [docs/STYLE.md](docs/STYLE.md) — **mandatory** for any UI, animation or user-facing text.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — modules, data flow, the backend interface.
- [docs/ROADMAP.md](docs/ROADMAP.md) — keep the model and API ready for what comes next.

## Conventions
- **Conventional Commits** (`feat:`, `fix:`, `docs:`, `refactor:`, `test:`, `build:`, `ci:`, `chore:`), with a scope
  when useful (`feat(timeline): …`). One coherent change per commit; each commit builds and passes tests.
- Comments only for what the code cannot say: a non-obvious invariant, a workaround with a link, a surprising
  decision. Never paraphrase the code.
- **Configurable, nothing personal**: settings come from the environment or the app's settings with sane
  defaults. No host names, IPs, paths, accounts or tokens of anyone's setup in code or committed config.
  Local values live in untracked files (`deploy/.env`, `local.properties`).
- **One place for each rule**: limits live in `Limits`, API paths in `ApiPaths`, colours in `Palette`/`docs/STYLE.md`.
  Cite them; never copy them.
- The editing backend is reached only through `EditingBackend`; anything specific to OpenChatCut stays in
  `OpenChatCutBackend.kt`. Never copy OpenChatCut code (AGPL-3.0).
- Model changes keep old documents readable: bump `Project.SCHEMA` and add a migration in `ProjectJson`.
- Tests prove behaviour; never skip, empty or loosen a test to make it pass.

## Two-level git
- Messy work happens on **local branches** (`wip/*`), which are **never pushed**.
- `main` receives only **clean, squashed Conventional Commits**, one per coherent change, each building and
  passing the checks below.
- Only `main` and release tags are ever pushed to the public repository.
- No AI attribution in commits, PRs or files.

## Checks before a commit on main
```sh
./gradlew :shared:jvmTest :server:test :composeApp:verifyRoborazziDebug :composeApp:assembleDebug :composeApp:lintDebug
```
The end-to-end export test needs a real backend; see [docs/TESTING.md](docs/TESTING.md).
