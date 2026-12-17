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

## Building a feature
Each step names where the text feature (fonts, colour, styles, gestures) did it; copy that shape.
1. **See how a good mobile video editor does it**: the row in [docs/FEATURE-MAP.md](docs/FEATURE-MAP.md) and its
   sources; private layout notes stay outside the repo. Never name that app in code, docs or commits.
2. **Pick the small touches** that make it feel finished (rich choices shown, not named; natural gestures;
   memory of the last choice; live preview; undo; clear empty and waiting states). Text: styles drawn in their
   own look, fonts in their own face, recent colours, a new text taking the last look, ✕ putting it all back.
3. **Model and server mapping first, so preview = export**: the fields in `shared` (bump `Project.SCHEMA`), the
   look as numbers both renderers read, the server mapping beside it. Text: `TextStyle.fontFamily`,
   `shared/.../model/TextLook.kt` (`TextFonts`, `TextColors`, `TextPreset`, `TextMetrics`),
   `OccMapping.textProps` in the server. Only offer what the backend can render (`TextFonts` = OpenChatCut's catalog).
4. **UI and gestures** in the editor's own panels and preview, following [docs/STYLE.md](docs/STYLE.md).
   Text: `ui/TextPanel.kt`, `ui/TextFaces.kt` (`StyledText`), `ui/Preview.kt` (gestures, `snapText`).
5. **Tests per layer, named with the FEATURE-MAP ids** as [docs/TESTING.md](docs/TESTING.md) says: model
   (`TextLookTest`), pure UI logic (`TextSnapTest`), server mapping (`OccMappingTest`, `OpenChatCutBackendTest`),
   UI with real pointer input (`EditorFeaturesTest`, `EditorGesturesTest`), screenshots (`EditorScreenshotTest`).
   Update the map's row and its evidence in the same change.
6. **Prove it on the test phone with exported frames**: a real export through the real backend, frames read
   with ffmpeg against what the app shows (`EndToEndTest.CC_OVER_03_textsRenderInTheirOwnFonts`,
   `PhoneEndToEndTest.CC_OVER_03_textFontsExportFromThePhone`). Clean the test data after.
7. **After-screenshots**: record the new goldens, look at every one, commit them with the change
   (`panel_text*.png`, `preview_styled_texts.png`).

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
