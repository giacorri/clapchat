<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/readme/header-dark.svg">
  <img src="docs/readme/header-light.svg" alt="Clapchat: cut video on your phone, and let your own server render it." width="900">
</picture>

<p align="center">
  <a href="https://github.com/giacorri/clapchat/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/giacorri/clapchat?style=flat-square&label=release"></a>
  <a href="https://github.com/giacorri/clapchat/actions/workflows/ci-app.yml"><img alt="Android app build" src="https://img.shields.io/github/actions/workflow/status/giacorri/clapchat/ci-app.yml?branch=main&style=flat-square&label=app"></a>
  <a href="https://github.com/giacorri/clapchat/actions/workflows/ci-server.yml"><img alt="Server build" src="https://img.shields.io/github/actions/workflow/status/giacorri/clapchat/ci-server.yml?branch=main&style=flat-square&label=server"></a>
  <a href="LICENSE"><img alt="License: AGPL-3.0" src="https://img.shields.io/badge/license-AGPL--3.0-blue?style=flat-square"></a>
</p>

<p align="center">
  <b><a href="#start-here">Start here</a></b> ·
  <b><a href="#what-you-can-do">What you can do</a></b> ·
  <b><a href="#how-it-works">How it works</a></b> ·
  <b><a href="#run-the-server">Run the server</a></b> ·
  <b><a href="#build-the-app">Build the app</a></b> ·
  <b><a href="docs/ROADMAP.md">Roadmap</a></b> ·
  <b><a href="CONTRIBUTING.md">Contributing</a></b>
</p>

Clapchat is a phone video editor that stays light. You cut, trim and caption on the phone, like a good mobile
video editor; a small server of yours keeps the media, runs the heavy tools and asks
<img src="https://raw.githubusercontent.com/0xsline/OpenChatCut/main/public/openchatcut-icon.png" width="16" alt=""> [OpenChatCut](https://github.com/0xsline/OpenChatCut) to render the final video. Nothing is encoded on the phone.

<table>
  <tr>
    <td width="25%" align="center" valign="top"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/readme/icon-split-dark.svg"><img src="docs/readme/icon-split-light.svg" width="32" height="32" alt=""></picture><br><b>Edit by touch</b><br>Drag, pinch, split and trim on a real timeline, with undo for every change.</td>
    <td width="25%" align="center" valign="top"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/readme/icon-captions-dark.svg"><img src="docs/readme/icon-captions-light.svg" width="32" height="32" alt=""></picture><br><b>Captions in one tap</b><br>Word-timed captions from a speech model running on your own server.</td>
    <td width="25%" align="center" valign="top"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/readme/icon-server-dark.svg"><img src="docs/readme/icon-server-light.svg" width="32" height="32" alt=""></picture><br><b>Your server, your files</b><br>Media, previews and renders stay on a machine you own.</td>
    <td width="25%" align="center" valign="top"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/readme/icon-chat-dark.svg"><img src="docs/readme/icon-chat-light.svg" width="32" height="32" alt=""></picture><br><b>Agents welcome</b><br>Claude Code, Codex or any MCP agent can edit the same timeline, live on the phone.</td>
  </tr>
</table>

<p align="center">
  <img src="docs/readme/split.webp" alt="Splitting a clip at the playhead on the phone's timeline" width="250">
  <img src="docs/readme/captions.webp" alt="Adding automatic captions: the words appear on the preview, timed to the voice" width="250">
  <img src="docs/readme/export.webp" alt="Exporting: a progress ring fills, then the video is saved to the gallery" width="250">
</p>

> **Status: 0.2.** Android now, iOS scaffolded. Not affiliated with OpenChatCut.

## Start here

1. **Server:** on a machine with Docker and a running OpenChatCut, start Clapchat's server
   ([details below](#run-the-server)):
   ```sh
   cd deploy && cp .env.example .env    # set the server address, OpenChatCut's token and media folder
   docker compose up -d
   docker logs clapchat                 # shows the pairing QR code
   ```
2. **Phone:** install the APK from the [latest release](https://github.com/giacorri/clapchat/releases/latest).
3. **Pair:** scan the QR code from the server log, or type the address and token. Then pick videos from the
   gallery and start cutting.

## What you can do

| On the timeline | On each clip | Server tools |
|---|---|---|
| Drag to scroll, pinch to zoom, tap to select | Speed 0.25–4×, volume, audio fades | Automatic captions, four styles |
| Long-press to reorder, handles to trim | Crop, rotate, mirror, blurred background | Cut silences and "ehm" |
| Split, delete, duplicate | Seven filters, brightness, contrast, saturation, warmth | Clean audio |
| Undo and redo for every change | Keyframes for position, zoom and opacity | Smooth slow motion (frame interpolation) |
| Transitions: cut, crossfade, slide, zoom | Text layers with outline, box and capitals | Reverse, freeze frame |
| Overlays (picture in picture), a music track | Fade in and out | Reframe that follows the person |

Every server tool is an ordinary edit: it shows up on the timeline and undo takes it back.

- **Formats** 9:16, 3:4, 1:1 and 16:9. **Export presets:** social, smooth 60 fps, YouTube, small, and under 16 MB
  for messaging; rendered on the server with real progress, then saved to the phone's gallery.
- **Home and away:** the app knows several server addresses (home network and VPN), picks the one that
  answers, and resumes uploads after a dropped connection.
- **Next:** a chat with the editing agent, typed or spoken, is the core of the next release
  ([roadmap](docs/ROADMAP.md)).

## How it works

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/readme/how-it-works-dark.svg?v=4">
  <img src="docs/readme/how-it-works-light.svg?v=4" alt="How it works: the phone sends edits and uploads to your Clapchat server; the server sends the timeline to OpenChatCut over MCP; OpenChatCut renders an MP4; previews and the finished video come back to the phone. AI agents (the in-app chat, Claude Code, Codex) edit the same timeline over MCP, and the phone shows each edit live." width="900">
</picture>

The app and the server share one project model, so timeline rules (trim limits, transitions, speed) are the
same code on both sides. The app is Kotlin and Compose Multiplatform; the server is Kotlin and Ktor in a
Docker image. More in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Run the server

You need Docker and a running OpenChatCut (tested with v0.2.18 and its main branch at bc6aaaf4) with its external MCP token.

```sh
cd deploy
cp .env.example .env      # set CLAPCHAT_PUBLIC_URL, OPENCHATCUT_MCP_TOKEN, OPENCHATCUT_MEDIA_DIR
docker compose up -d
docker logs clapchat       # shows the pairing QR code
```

Mount the media folder into OpenChatCut too, inside its `AGENT_IMPORT_ROOTS`. Every setting, the GPU options
and the speech models are in [docs/SERVER.md](docs/SERVER.md).

## Build the app

JDK 21 and the Android SDK (API 36).

```sh
./gradlew :composeApp:assembleDebug                                      # the app
./gradlew :shared:jvmTest :server:test :composeApp:verifyRoborazziDebug   # the tests
```

Releases are signed with a key kept outside the repository: see [docs/RELEASING.md](docs/RELEASING.md).
How the tests are layered, and the end-to-end export test, are in [docs/TESTING.md](docs/TESTING.md).

## Project

- [Style guide](docs/STYLE.md): mandatory for UI, motion and words.
- [Roadmap](docs/ROADMAP.md): what comes next.
- [Contributing](CONTRIBUTING.md) · [Code of conduct](CODE_OF_CONDUCT.md) · [Security](SECURITY.md)

Licensed under the [GNU AGPL-3.0](LICENSE), like OpenChatCut: if you change Clapchat and share it or run it
for others over a network, share your source too. Clapchat contains none of OpenChatCut's code and talks to it
only over its MCP and HTTP endpoints. The OpenChatCut mark in the diagram belongs to its authors and only names
the project.
