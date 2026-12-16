# Contributing to Clapchat

Thanks for your interest. Clapchat is maintained by one person; contributions are welcome at the maintainer's
discretion, so a short conversation first saves everyone time.

## How to propose a change
1. **Open an issue first** — a bug with steps to reproduce, or a feature with the problem it solves. Wait for
   a go-ahead before writing a large change.
2. Fork, branch, and keep the change focused: one concern per pull request.
3. Follow the [style guide](docs/STYLE.md) — it is **mandatory** for UI, animations and wording.
4. Run the checks: `./gradlew :shared:jvmTest :server:test :composeApp:verifyRoborazziDebug :composeApp:assembleDebug :composeApp:lintDebug`.
5. Open a pull request that says what changes and why, with screenshots or a short video for UI work.

## Commits
- [Conventional Commits](https://www.conventionalcommits.org/): `feat(timeline): snap trims to the playhead`.
- **Sign off every commit** (`git commit -s`), certifying the [Developer Certificate of Origin](https://developercertificate.org/).
  Why DCO and not a CLA: it is lightweight, keeps your copyright with you, and gives the project a clear
  record that each contribution may be shared under Apache-2.0 — which matters for a project that talks to
  AGPL software and must never absorb code from it.
- Never paste code from OpenChatCut or other copyleft projects.

## For maintainers: two-level git
- Work in local `wip/*` branches; they are never pushed.
- Land on `main` only clean, squashed Conventional Commits — one per coherent change, each building and
  passing the checks above. Contributor pull requests are squash-merged.
- Only `main` and release tags are pushed to the public repository.

## Code of conduct
Everyone taking part follows the [code of conduct](CODE_OF_CONDUCT.md).
