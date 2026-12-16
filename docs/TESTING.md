# Testing

```sh
./gradlew :shared:jvmTest :server:test :composeApp:assembleDebug
```

- `shared` — timeline operations, undo/redo, JSON round-trip and schema checks, the geometry shared by the
  preview and the export, tool results becoming edits, address selection (`FeaturesTest`).
- `server` — API, resumable uploads with real ffmpeg proxies, exports through a fake backend, the MCP endpoint.
- OpenChatCut adapter (`OpenChatCutBackendTest`) — exports against a stand-in that keeps OpenChatCut's own rules:
  a source end past the asset's last frame is refused, and media imported in a discarded edit session disappear.
  Needs `ffmpeg` and `ffprobe` on `PATH`. Without an Android SDK, add `-Pclapchat.serverOnly=true`.
- server tools (`ToolsTest`) — every tool on real media. Captions, filler words and reframe need the Python
  helper's packages (`server/tools/setup-venv.sh` makes `server/tools/.venv`, which the tests pick up; or set
  `CLAPCHAT_PYTHON`) and `espeak-ng` for test speech (or `CLAPCHAT_TEST_ESPEAK`). They use the `tiny` Whisper model,
  downloaded once into the Hugging Face cache.

## End-to-end export (real backend)
`EndToEndTest` renders through OpenChatCut and checks the files with ffprobe and ffmpeg. It is skipped
unless `CLAPCHAT_E2E=1`.

- `threeClipsToVertical1080p`: a real 9:16 video (H.264 1080×1920, audio present, expected duration).
- `lookFeaturesRenderWhereThePreviewShowsThem`: coloured test clips, then pixels read back from the MP4 at
  known times and places: a crop, a black-and-white filter with a fade, a blurred background, an overlay
  in the top right corner, a caption box, and the "Small" preset's 720×1280 size.
- `CLAPCHAT_E2E_OUTPUT=<dir>` keeps the rendered files to look at.

```sh
CLAPCHAT_E2E=1 \
CLAPCHAT_MEDIA_DIR=/path/shared/with/openchatcut \
OPENCHATCUT_MEDIA_DIR=/where/openchatcut/sees/it \
OPENCHATCUT_URL=http://127.0.0.1:5199 \
OPENCHATCUT_MCP_TOKEN=... \
./gradlew :server:test --tests '*EndToEndTest*'
```

It creates its own OpenChatCut project and prints its id at the end so you can delete it. Never point it at a
project you care about.
