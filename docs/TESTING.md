# Testing

```sh
./gradlew :shared:jvmTest :server:test :composeApp:verifyRoborazziDebug :composeApp:assembleDebug :composeApp:lintDebug
```

## Layers, fastest first

Every row of [FEATURE-MAP.md](FEATURE-MAP.md) has an id in its **Test** column (`CC-EDIT-01`). A test carries the
id in its name with underscores (`CC_EDIT_01_splitCutsTheSelectedClipAtThePlayhead`); one test may cite more
than one id. A row that is **missing** names, in that column, the test to write with the feature.

| Layer | Where | Runs in | What it proves |
|---|---|---|---|
| Model | `shared/src/commonTest`, `composeApp/src/commonTest` | `:shared:jvmTest`, `testDebugUnitTest` | timeline operations behind each feature (split, trim, speed, freeze, crop, keyframes, captions…) |
| UI on the JVM | `composeApp/src/androidUnitTest/.../ui` | `testDebugUnitTest` | each gesture as real pointer input on the real editor, each feature through its own tool and panel |
| Screenshots | `EditorScreenshotTest`, goldens in `composeApp/src/androidUnitTest/screenshots` | `verifyRoborazziDebug` | the editor, every tool panel, landscape and the export sheet look as recorded |
| Server | `server/src/test` | `:server:test` | the server tools on real media, the export mapping (no watermark), MCP |
| Phone | `composeApp/src/androidInstrumentedTest` | `connectedDebugAndroidTest`, by hand | pair, import, edit and export to the gallery against a real server |
| Trace | `FeatureMapTraceTest` | `testDebugUnitTest` | every done or partial row has a test with its id, and every id a test cites is in the map |

**Why Robolectric and not `runComposeUiTest` in `commonTest`.** `composeApp` has Android and iOS targets but no
desktop one, so a common UI test would run only through the Android unit tests anyway. On Android, Compose
Multiplatform *is* Jetpack Compose: under Robolectric the androidx `createAndroidComposeRule` drives the real
composables with `performTouchInput` (drag, long press, pinch, swipe), with a real activity for system back
and recreation (`StateRestorationTester`). Roborazzi records screenshots from the same Robolectric run with
native graphics; Paparazzi needs an Android library module and does not see through the KMP source sets.

**How the UI tests see the app.** `FakePlatform` stands in for the phone (files, picker, uploads, gallery) and
`FakeServer` for the companion server (Ktor `MockEngine`: projects, assets, exports that finish on the second
poll, tools whose result the test sets). Assertions read what the user sees or the project the editor stored
on the phone, never private state. Surfaces without text are found by `TestTags` (timeline, preview, tool row,
tool panel), the only production change the tests need.

**Screenshots.** The goldens are mdpi (360×760 dp) so they stay small. After a wanted visual change:
`./gradlew :composeApp:recordRoborazziDebug`, look at the new images, commit them with the change.
`verifyRoborazziDebug` fails on any other difference; in CI the diffs are uploaded as `ui-test-reports`.

## Phone suite (opt-in, never in CI)
`PhoneEndToEndTest` pairs with a real server, imports a 3 s clip shipped with the test, splits and trims it,
exports and checks the file in the gallery, then deletes the video and the project. Without the server
arguments it does nothing. Run it on the USB test phone only:

```sh
./gradlew :composeApp:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.clapchatUrl=http://<server>:8790 \
  -Pandroid.testInstrumentationRunnerArguments.clapchatToken=<token>
```
With more than one device attached, pick the test phone with `ANDROID_SERIAL=<serial>`.

`CC_EDIT_09_CC_AUDIO_03_voiceAndExtractedSoundExportFromThePhone` records a take with the phone's microphone while
the phone plays a 1.5 kHz beep, takes a clip's sound out, exports and copies the video to `voice-over.mp4`: the beep
must sit where the take was placed and the extracted tone must be as loud as the kept one. Grant the microphone
first (`pm grant <app id> android.permission.RECORD_AUDIO`).

`CC_AUDIO_01_CC_AUDIO_02_CC_AUDIO_10_libraryMusicAndEffectExportAndStepDownUnderAVoice` adds library music and a sound
effect from the phone, a 1.5 kHz tone as a voice-over at 3 s, exports and copies the video to `audio-library.mp4`: the
music must drop by about 10 dB while the tone plays and come back after it, the effect must sound at 1 s.

`CC_AI_05_CC_CANVAS_01_reframeAndThreeFourFromThePhone` reframes a clip from the phone (skipped with a message in 9:16, one
undoable edit in 3:4) and checks that the 3:4 project lands in the gallery at 1080×1440.

`CC_EDIT_13_anOriginalOnTheServerIsAddedAndExportedFromThePhone` finds a video in the server's `CLAPCHAT_LINK_ROOTS`, adds it
without uploading anything and exports two seconds of it; without those folders it is skipped.

`CC_OVER_03_textFontsExportFromThePhone` makes three texts in three fonts on the phone, exports them through the
server and copies the video to the app's external files (`text-fonts.mp4`) to pull with `adb` and check frame by
frame; `-e keepProject true` leaves its project in the app to look at.

`CC_OVER_02_CC_OVER_06_stickersAndEffectsExportFromThePhone` adds a catalogue sticker that pops in, a flash, a shake
and a light leak, exports and copies the video to `stickers-effects.mp4`, to check frame by frame against the preview.
`LayerPhoneTest` lays a see-through video over crossfaded clips, both two levels brighter with every frame, and reads the
window back: the mix is right and the overlay is on the same frame when paused, and in step while playing. No server.
`PreviewShapeTest` plays clips and photos of four shapes, each with a white square in the middle, and jumps between them,
reading the window back every few milliseconds: the square must stay a square in every look. It needs no server.
`PreviewScrubTest` drags across 24 clips at 1, 5 and 20 seconds of video a second and back, and counts the pictures that
reach the surface: at least 20 a second and never a wait over 0.2 s. It needs no server; `-e scrubBase http://<host>:<port>/`
reads the clips over the network (any file server with ranges, holding the test's `transition-*.mp4`), the case that matters.
`VideoFxPreviewTest` runs the preview's effect shaders on the phone's GPU (Android 13+) and writes preview frames of
the export's test project to `fx-preview/`, to compare with the export's own frames.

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
  Reframe downloads the person model once (20 MB) and is checked on a portrait crossing a wall while a disc swings the
  other way: the view must follow the person only, and hold still when there is just the disc.
  Stabilize needs an ffmpeg with `libvidstab` (measured: a shaken portrait's frame-to-frame shift drops below a fifth
  of what it was); holding a subject still is measured on a toy that shakes over a background sliding on its own (under
  0.35 px a frame, from over 8), and on the same toy shaking across the right edge, whose marked far side must show whole in every frame; Remove background downloads the matting model once (15 MB) and checks the cut-out's alpha and colours. What stands
  still is checked on a drawn dashboard with shapes rushing by, 60 % mist and changing light: clear glass at exactly 0,
  the toy solid, the mist's opacity and white, a quiet piece of sky gone, and the two refusals.

## End-to-end export (real backend)
`EndToEndTest` renders through OpenChatCut and checks the files with ffprobe and ffmpeg. It is skipped
unless `CLAPCHAT_E2E=1`.

- `threeClipsToVertical1080p`: a real 9:16 video (H.264 1080×1920, audio present, expected duration).
- `CC_EXPORT_03_portrait4KPreservesSinglePixelDetail`: 2160×3840 H.264 with measurable contrast between
  alternating one-pixel lines along both axes, checked against the source to catch a 1080p intermediate.
- `CC_EDIT_05_aSpeedCurveExportsInStep`: a video that tells its own time, exported along a curve: every picture and beep
  is where the curve puts it (one frame of slack for the renderer's own rounding).
- `CC_EXPORT_03_a4KExportLooksLikeThe1080pOne`: text, blurred background and blur effect look the same in both sizes.
- `CC_CANVAS_01_threeFourExportsWholeAt1080x1440`: a 3:4 source in a 3:4 project, exported at 1080×1440 with both its
  side stripes in place, so nothing is cut.
- `lookFeaturesRenderWhereThePreviewShowsThem`: coloured test clips, then pixels read back from the MP4 at
  known times and places: a crop, a black-and-white filter with a fade, a blurred background, an overlay
  in the top right corner, a caption box, and the "Small" preset's 720×1280 size.
- `CC_OVER_03_textsRenderInTheirOwnFonts`: three texts in three fonts; the width of the letters in each frame
  matches the width the app's own font file gives (within 6 %), and differs from the default face's.
- `CC_OVER_02_CC_OVER_06_stickersAndEffectsRenderWhereThePreviewShowsThem`: a sticker's pop measured by its width
  in the frame, a flash by its brightness over time, and the shake by where a bar lands, each against the shared
  model's own numbers.
- `CC_OVER_10_…`: crossfades. Two plain colours, one zoomed and one cropped: the middle and all four corners of every
  frame follow the same even mix, and the length stays. Four 0.64 s clips in a row: no black anywhere. Blurred
  backgrounds: the copy used above the main track looks like OpenChatCut's own.
- `CC_AI_02_aCutOutPersonExportsOverTheClipBelow`: a portrait cut out with nothing behind it (Remove background, run
  by the server's own job) as an overlay over a magenta clip; in the exported frame the magenta must show around the
  head, where an opaque overlay would cover it. Needs the Python helper (`CLAPCHAT_PYTHON`).
- `CC_AI_07_aStabilizedClipExportsSteady`: the same shaky clip twice, the second stabilized (Strong); in the export the
  second half must move from frame to frame under a quarter of the first. Needs an ffmpeg with vid.stab on this side.
- `CLAPCHAT_E2E_OUTPUT=<dir>` keeps the rendered files (and the font frames) to look at. Each run deletes what it added
  to the shared media folder, the files tools made included.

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

## The two export engines

`FfmpegBackendTest` runs the [fast export](ARCHITECTURE.md#fast-export) on real media: what it refuses, frames at a cut, text,
levels, phone rotation, range and uneven frame times, falling back and cancelling.

`FastExportEndToEndTest` exports the same projects with both engines and compares every frame (SSIM at least 0.97, also over
the text alone), the sound's offset (within a frame) and loudness (within 0.5 dB), and prints both times. It needs the
variables of the real-backend suite above:

```sh
CLAPCHAT_FAST_E2E=1 ./gradlew :server:test --tests '*FastExportEndToEndTest*'
```

`CLAPCHAT_FAST_CASES` picks some of its cases by name (see `FastExportFixtures`), `CLAPCHAT_FAST_SOURCE` adds a `real` one made
from a long clip of yours, which is only read, and `CLAPCHAT_E2E_OUTPUT` keeps the pairs of videos.
