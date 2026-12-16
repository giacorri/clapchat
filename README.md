<img src="docs/brand/clapchat-icon.svg" width="96" alt="Clapchat icon: a speech bubble under a clapper bar">

# Clapchat

**A phone video editor that stays light: you cut on the phone, your own server does the heavy work.**
Clapchat is a mobile companion for [OpenChatCut](https://github.com/0xsline/OpenChatCut): the app edits a
timeline and plays light previews; a small companion server stores the media, makes the previews and asks
OpenChatCut to render the final video. Nothing is encoded on the phone.

> Status: **0.2: the free basics plus server tools (captions, silences, slow motion, reframe).** Android now, iOS scaffolded. Not affiliated with OpenChatCut.

[What it does](#what-it-does) · [How it works](#how-it-works) · [Run the server](#run-the-server) ·
[Build the app](#build-the-app) · [Roadmap](docs/ROADMAP.md) · [Contributing](CONTRIBUTING.md)

## What it does

- Projects list, autosaved; a new project starts from gallery videos and photos.
- Vertical preview that plays, streamed from the server with the cuts applied.
- Touch timeline: drag to scroll, pinch to zoom, tap to select, long-press to reorder, handles to trim,
  Split at the playhead, Delete, Duplicate.
- Per clip: speed 0.25–4×, volume and audio fades, transition into the next clip (cut, crossfade, slide,
  zoom), crop, rotate, mirror, blurred background, filters and colour (brightness, contrast, saturation,
  warmth), fades, keyframes for position, zoom and opacity (drag and pinch on the preview).
- Overlays (picture in picture), several text layers with outline, box and capitals, a music track.
- Server tools, each an ordinary undoable edit: automatic captions with word timing (local Whisper) in
  four styles, cut silences and "ehm", clean audio, smooth slow motion (GPU frame interpolation), reverse,
  freeze frame, follow-the-subject reframe from horizontal to vertical.
- Formats 9:16, 16:9, 1:1. Undo and redo for every change.
- Several server addresses (home and VPN): the app picks the one that answers and switches on its own;
  uploads run in the background and resume after a dropped connection.
- Export presets (social, smooth 60 fps, YouTube, small, under 15 MB for messaging) rendered on the server
  with real progress, then saved to the phone's gallery.
- The timeline is also an **MCP server**: any agent (Claude Code, Codex, …) can read and edit it, and the
  phone shows those edits live, undoable. A chat with the editing agent is the core of the next release.

## How it works

```
 phone (Clapchat app)                companion server (this repo)              OpenChatCut
 ─────────────────────              ────────────────────────────              ───────────
 timeline, undo, preview  ──HTTP──▶ projects (JSON), uploads,      ──MCP──▶  renders the timeline
 uploads in background              proxies (ffmpeg), exports,               to MP4
 saves exports to gallery ◀──────── MCP endpoint for agents
```

- **App** — Kotlin Multiplatform + Compose Multiplatform. Shared UI and model; Android uses Media3 for the
  preview (a playlist of clipped proxies); iOS has the same interfaces with AVFoundation stubs.
- **Companion server** — Kotlin/Ktor in a Docker image. It shares the project model with the app, so the
  timeline rules (trim limits, transitions, speed) are the same code on both sides. The editing backend sits
  behind one interface: OpenChatCut's frequent API changes stay in one file.
- **Project model** — one versioned JSON schema ([`Model.kt`](shared/src/commonMain/kotlin/app/clapchat/shared/model/Model.kt)),
  ready for layers, keyframes and typed effects.

More in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Run the server

You need Docker and a running OpenChatCut (tested with v0.2.18) with its external MCP token.

```sh
cd deploy
cp .env.example .env      # set CLAPCHAT_PUBLIC_URL, OPENCHATCUT_MCP_TOKEN, OPENCHATCUT_MEDIA_DIR
docker compose up -d
docker logs clapchat       # shows the pairing QR code
```

The media folder must be mounted into OpenChatCut too, inside its `AGENT_IMPORT_ROOTS`. Every setting is
described in [docs/SERVER.md](docs/SERVER.md).

## Build the app

JDK 21 and the Android SDK (API 36).

```sh
./gradlew :composeApp:assembleDebug        # app
./gradlew :shared:jvmTest :server:test :composeApp:verifyRoborazziDebug   # tests
```

Pair the app by scanning the QR code from the server log, or enter the server address and token by hand.
Releases are signed with a key kept outside the repository: see [docs/RELEASING.md](docs/RELEASING.md).

## Project

- [Style guide](docs/STYLE.md) — mandatory for UI, motion and words.
- [Roadmap](docs/ROADMAP.md) — what comes after 0.1.
- [Contributing](CONTRIBUTING.md) · [Code of conduct](CODE_OF_CONDUCT.md) · [Security](SECURITY.md)

Licensed under the [Apache License 2.0](LICENSE). OpenChatCut is AGPL-3.0; Clapchat contains none of its
code and talks to it only over its MCP and HTTP endpoints.
