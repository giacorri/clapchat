# A good mobile video editor vs Clapchat

Where Clapchat stands against a good mobile video editor, to decide what to build next. Read on 16 Dec 2026 against
`corsia/mappa` (commit `e4d8263`).

**How to read it**
- *Good mobile editor side*: only a good mobile editor's own pages (the editor's website, App Store listing). **Confirmed** = a editor help page says it;
  **unconfirmed** = not found on a editor help page. Free/Pro only where a source says it; otherwise "n/s" (not stated).
  a good mobile editor's own pages contradict each other on Pro (see [Export](#6-export-and-share)).
- *Clapchat side*: **done**, **partial** (what is missing), **missing**; evidence as `file:line`.
  Code was read only; no device was used.
- Path shorthands: `UI` = `composeApp/src/commonMain/kotlin/app/clapchat/app/ui`,
  `OPS` = `shared/src/commonMain/kotlin/app/clapchat/shared/model/TimelineOps.kt`,
  `MODEL` = `shared/src/commonMain/kotlin/app/clapchat/shared/model/Model.kt`,
  `SRV` = `server/src/main/kotlin/app/clapchat/server`.
- "Server" = needs the companion server (ffmpeg, Whisper, RIFE, OpenCV); the rest runs on the phone.

## Sources (good mobile editors)

| Key | URL |
|---|---|
| A | (editor help page) |
| B | (editor help page) |
| C | (App Store page) (App Store listing) |
| Speed | (editor help page) , (editor help page) |
| Reverse | (editor help page) |
| Extract audio | (editor help page) |
| Vertical | (editor help page) |
| Overlay | (editor help page) |
| Stickers | (editor help page) |
| Captions | (editor help page) |
| iOS features | (editor help page) |
| Voice-over | (editor help page) |
| Voice effects | (editor help page) |
| Beats | (editor help page) |
| AutoCut | (editor help page) |
| Remove BG / chroma | (editor help page) |
| Stabilise | (editor help page) |
| Keyframes | (editor help page) |
| Export | (editor help page) , (editor help page) , (editor help page) |
| Pro | (editor help page) , (editor help page) |

The Google Play listing could not be read, so nothing here rests on it.

## 1. Editing basics

| Feature | Good mobile editor (source, plan) | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Split at playhead | Playhead + **Split** (A; n/s) | **done** | `UI/EditorScreen.kt:272`, `OPS:128` | `CC-EDIT-01` |
| Trim | Drag clip edges (A; n/s) | **done** (edges draggable; right edge snaps to playhead) | `UI/Timeline.kt:169-170`, `:304-318`, `OPS:119` | `CC-EDIT-02` |
| Reorder clips | Press and hold, drag (A; n/s) | **done** (long press, squares glide to slots) | `UI/Timeline.kt:236-243`, `:320-327`, `OPS:112` | `CC-EDIT-03` |
| Clip numbers | Not found (unconfirmed) | **done**: every clip carries its place in the sequence, from 1, and the clip under the playhead is named beside the time, so one can be pointed at in words; the agent reads the same number | `UI/Timeline.kt` (`drawClipNumber`), `OPS` (`clipNumberAt`) | `CC-EDIT-15` |
| Speed, constant | Slider 1.25x, 1.5x, 2x… (Speed; **Free**) | **done** 0.25x-4x on a log slider that snaps to 0.5/1/2x | `UI/SpeedPanel.kt` (`ConstantControls`), `OPS:17-18,152` | `CC-EDIT-04` |
| Speed curves | Curve presets Montage, Hero (Speed; **Free**) | **done**: Speed > **Curve** gives a clip one of six drawn presets (Montage, Hero, Bullet, Jump cut, Ramp in, Ramp out) or a curve of one's own: points dragged on a graph from 0.1x to 8x, added at the playhead and deleted, 1x snapping; the sound follows at its own pitch or is turned off in place; the clip shows its length before and after and draws its curve on the timeline. The points sit on the source, so trimming and splitting keep the curve. The preview changes speed as it plays; for the export the server renders the clip along the same curve first | `shared/.../model/SpeedCurve.kt`, `OPS` (`setSpeedCurve`), `UI/SpeedPanel.kt`, `ExoPreviewPlayer.kt` (`setSpeed`), `SRV/SpeedCurves.kt`, `SRV/TimeStretch.kt`, `SRV/tools/VideoTools.kt` (`retime`), `SRV/TimelineMcp.kt` (`set_speed_curve`) | `CC-EDIT-05` |
| Freeze frame | Mentioned only, no mobile steps (Reverse page; unconfirmed) | **done** (server renders the still; inserted as a 2 s image clip) | `UI/EditorScreen.kt:284`, `OPS:341`, `SRV/tools/ToolService.kt:249` | `CC-EDIT-06` |
| Reverse | **Reverse** button (Reverse page; n/s) | **done** (server, any length, a piece at a time) | `UI/EditorScreen.kt:283`, `SRV/tools/VideoTools.kt:58-80` | `CC-EDIT-07` |
| Volume / mute | Volume control (A; n/s) | **done** (0-200 %, mute, per clip, overlay and music) | `UI/Sheets.kt:144-160`, `OPS:160-171` | `CC-EDIT-08` |
| Detach / extract audio | Tap clip > **Extract audio** (Extract audio; n/s) | **done**: a clip with sound > **Extract audio** puts its sound on a lane under the video at the same place and length (trim and speed kept, its sound fades move with it), mutes the clip and selects the new sound; it moves, trims, splits, changes volume and fades and deletes by itself; one undo puts it all back; the agent can do it too (`extract_audio`); the export plays it from an audio-only copy of the clip's file, so it never sounds twice | `OPS` (`extractAudio`, `sounds`, `soundRows`), `UI/EditorScreen.kt` (tool), `UI/Timeline.kt` (`drawSound`), `SRV/Services.kt` (`ExportService`, audio copy), `SRV/backend/OpenChatCutBackend.kt` (`audioLayers`), `SRV/TimelineMcp.kt` | `CC-EDIT-09` |
| Replace clip | Not found on any editor help page (unconfirmed) | **partial** (the operation exists for server tools only; no picker) | `OPS:331`, `:425`; not wired in `UI/EditorScreen.kt` | `CC-EDIT-10` |
| Duplicate / delete | Standard toolbar (C: "trim, split, merge, arrange"; n/s) | **done**, on a clip both show without swiping the toolbar; deleting a clip under the playhead leaves the playhead at the start of what follows | `UI/EditorScreen.kt:288-289` | `CC-EDIT-11` |
| Undo / redo | Not documented on the pages read (unconfirmed) | **done**, drags merge into one step | `UI/EditorScreen.kt:206-207`, `shared/.../model/History.kt` | `CC-EDIT-12` |
| Add originals from the server's disks | n/a | **done**: with folders allowed on the server, **Originals** beside Add browses them (picture from the camera's light copy, date, length) and adds a video as a clip after the one at the playhead, one undo step, nothing copied; the panel stays open to add more; a disk that is not connected or does not answer is said plainly | `UI/OriginalsPanel.kt`, `SRV/Originals.kt` | `CC-EDIT-13` |
| Long server work told first | n/a | **done**: a tool that would take more than half a minute says how long and waits for Start; then the time left beside its progress, and Stop; no longest clip, refused only when the disk cannot hold its files | `EditorModel.runTool`, `SRV/tools/ToolCosts.kt`, `SRV/Advance.kt` | `CC-EDIT-14` |

## 2. Canvas

| Feature | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Format / aspect ratio | Aspect ratio at the bottom, 9:16 or landscape (Vertical; n/s) | **done** 9:16, 3:4, 1:1, 16:9; **partial**: no 4:5 project format (only as a crop shape) | `MODEL` `AspectFormat`, `UI/Sheets.kt` (`FormatSheet`) | `CC-CANVAS-01` |
| Background (colour, blur, image) | Only a blur claim, no menu path; availability varies (Vertical, background page; **unconfirmed**) | **partial**: blurred fill 0-100, no colour or image | `UI/ToolSheets.kt:141-145`, `MODEL` `Clip.blurFill` | `CC-CANVAS-02` |
| Crop | Preset ratios (search summary only; **unconfirmed**) | **partial**: ratio presets and four sliders, no drag handles on the picture | `UI/ToolSheets.kt:130-148`; giro1 finding 2 | `CC-CANVAS-03` |
| Rotate | Rotate/resize in preview (Vertical; confirmed) | **partial**: 90° button only; free rotation exists in the model and renderer but the preview gesture ignores it | `OPS:236`, `UI/ToolSheets.kt:150`, `UI/Preview.kt:87` (4th argument dropped) | `CC-CANVAS-04` |
| Mirror | Search summary only (**unconfirmed**) | **done** horizontal and vertical (server) | `UI/ToolSheets.kt:151-154`, `SRV/tools/ToolService.kt:232` | `CC-CANVAS-05` |
| Position and zoom the clip in frame | Pinch, drag in preview (Vertical; confirmed) | **done** for the selected clip or overlay, at the playhead; across a cut or a jump each picture keeps its own shape until the next one is on screen | `UI/Preview.kt` (`PreviewStage`, `onScreen`), `composeApp/src/androidMain/.../PreviewPictures.kt` | `CC-CANVAS-06` (and `PreviewShapeTest`, phone) |

## 3. Overlays

| Feature | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Picture-in-picture | **Overlay > Add overlay**, pinch and drag (Overlay; n/s) | **done** video or photo; moves/resizes in time, a timeline row each where overlays overlap, pinch/drag in preview, where a video plays in step with the clips below, see-through where it is; **partial**: no overlay-specific timing handle on the left edge | `UI/EditorScreen.kt:316`, `OPS:307-330`, `UI/Timeline.kt:176-182`, `LayerPlayers.kt`, `LayerView.kt` | `CC-OVER-01` |
| Stickers | Stickers menu, drag/pinch/rotate (Stickers; n/s) | **done**: a **Stickers** tool with 41 own CC0 drawings in six families (faces, reactions, labels, arrows, shapes, frames), search over names and tags, recents, and a picture from the phone; each sticker is an item on its own row with drag, pinch and two-finger rotate on the preview, duration by its edges, keyframes, pop/fade/slide in and out, opacity; the export draws the same picture and motion. No animated stickers | `UI/StickerPanel.kt`, `UI/Preview.kt` (`StickerView`), `shared/.../model/StickerMotions.kt`, `SRV/Stickers.kt`, `SRV/backend/OccMapping.kt`, `server/src/main/resources/stickers/LICENSES.md` | `CC-OVER-02` |
| Text | **Text > Add text** (A; n/s) | **done**: several layers; 19 fonts the export draws, each shown in its own face; full colour (palette, recent, free picker) for letters, outline and box, kept readable; drag, pinch, two-finger rotate and snapping on the preview; a new text takes the last look. No per-text alignment control | `UI/TextPanel.kt`, `UI/TextFaces.kt`, `UI/Preview.kt` (`snapText`), `shared/.../model/TextLook.kt`, `SRV/backend/OccMapping.kt` (`textProps`) | `CC-OVER-03` |
| Text templates / animations | Pre-designed styles; Pro page lists "text templates" as Pro (Pro; partly confirmed) | **partial**: 10 ready-made styles (font, colours, outline, box) in the Text panel, each drawn in its own look; no animations yet (roadmap 0.4) | `shared/.../model/TextLook.kt` (`TextPreset`), `UI/TextPanel.kt` | `CC-OVER-04` |
| Auto captions | Text > **Auto captions**, language, Generate (Captions; n/s) | **done** (Whisper on the server, word timing, 4 styles, 6 languages); **partial**: no word-by-word highlight yet (roadmap 0.3) | `UI/ToolSheets.kt:176-205`, `SRV/tools/ToolService.kt:155` | `CC-OVER-05` |
| Effects (video, body, photo) | **Effects** menu (Overlay; n/s, partly Pro per Pro page) | **partial**: an **Effects** tool with 8 video effects (shake, pulse, glitch, RGB split, VHS, blur, light leak, flash) on their own row or over a clip, live tiles and a strength slider; the preview runs the export's own shader formulas (Android 13+), checked against exported frames. Only effects the export reproduces are offered (no vignette); no body or photo effects; on iOS and older Android the preview shows them without the shader | `UI/EffectsPanel.kt`, `UI/VideoFxPreview*.kt`, `shared/.../model/VideoFxLook.kt`, `SRV/backend/OccMapping.kt` (`shaderAsset`) | `CC-OVER-06` |
| Filters | **Filters** tab with groups (iOS features; n/s, some Pro) | **partial**: 7 looks with intensity, shown as words not thumbnails | `MODEL` `FilterLook`, `UI/ToolSheets.kt:92-96` | `CC-OVER-07` |
| Adjust | Brightness, contrast, saturation (iOS features; n/s) | **done** plus warmth and picture fades | `UI/ToolSheets.kt:97-110` | `CC-OVER-08` |
| Blend modes | Clip toolbar > Blending mode (Overlay; n/s) | **missing** | `MODEL` `OverlayItem` has none | `CC-OVER-09` — to write with the feature: model: blend mode on an overlay round-trips JSON; server: export maps it |
| Transitions between clips | Not found on a page read (unconfirmed) | **done** cut, crossfade, slide, zoom with duration; a crossfade is a true mix of both clips, each with its own crop, zoom, keyframes and background, in the preview (the clip that is not playing as a still) and in the export (**partial** for slide and zoom: the export draws both clips fitted to the canvas for as long as they last); on the timeline each one shades both clips over the stretch it really takes, with crossing lines, and its mark shows the icon of its kind | `UI/Sheets.kt:193-218`, `UI/Timeline.kt` (`drawTransitionZone`, `TransitionIcons`), `MODEL` `Crossfades`, `UI/Preview.kt` (`CutStills`), server `CrossfadePlan` | `CC-OVER-10` (`CrossfadesTest`, `OpenChatCutBackendTest`, `CrossfadePreviewTest`, `CrossfadePhoneTest`, `EndToEndTest`) |

## 4. Audio

| Feature | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Music library | **Audio** > built-in library or device (iOS features, B; n/s) | **done**: **Audio** on the main bar opens Music, Sound effects, Voice-over and Extract audio; Music lists 8 short CC0 pieces, one per mood (moods drawn as icons, the last one picked remembered), each heard with one tap (its ring fills as it plays) and added at the playhead with **Add**, as long as the rest of the video; **Music from your phone** beside the library; the library ships in the server with sources and licences (`LICENSES.md`), a piece becomes an asset on first use; offline, the panel says so and retries | `UI/AudioPanel.kt` (`LibraryPanel`), `SRV/Library.kt`, `server/src/main/resources/library/`, `OPS` (`addAudio`) | `CC-AUDIO-01` |
| Sound effects | Audio > sound effects (iOS features; n/s) | **done**: 20 short effects in families (Whoosh, Pop, Click, Bell, Crowd, Impact, Fun, Tech), heard and added like music; music, effects and voices share **rows** that never overlap (a new sound takes the first row with room), a selected sound drags in time and between rows (lifted under the finger, a dashed outline where it lands, its edges catch on clip edges, the playhead and other sounds with a tick; dropped on a full place it opens a row there; empty rows go); labels are a solid pill with the kind's icon, the name and the level that stays on screen while the sound scrolls past | `UI/Timeline.kt` (`drawSoundLabel`, `SoundDrag`, `snapSound`), `OPS` (`moveSoundToRow`, `settleSound`, `soundRows`) | `CC-AUDIO-02` |
| Voice-over | Audio > record, text to speech (Voice-over; n/s) | **done** (recording; no text to speech): **Voice-over** on the main row swaps the tools for a big record button; a 3-2-1 countdown, then the video plays from the playhead with its sound off or low (the choice remembered) while the take grows live on its own lane; stop (or the end of the video) drops the take at the point it started, as one undo step, and the next take follows; the microphone is asked for once, a refusal shows a calm way to the settings; takes upload like any picked file and export at their place (checked on the test phone: a beep heard by the microphone at 0.50 s into the take comes out at 4.00 s for a take placed at 3.50 s; the extracted tone is as loud as the kept one) | `UI/VoiceOver.kt`, `composeApp/src/androidMain/.../AndroidVoiceRecorder.kt` (`startTake`), `OPS` (`addVoice`), `composeApp/src/androidMain/.../ExoPreviewPlayer.kt` (sounds play in the preview) | `CC-AUDIO-03` |
| Voice effects | Clip > Audio > Voice effects, pitch/speed (Voice effects; "free" in intro) | **missing** | none | `CC-AUDIO-04` — to write with the feature: server: pitch shift keeps duration; UI: pick an effect in the Volume panel |
| Noise reduction | Part of the audio tools (Voice effects, Extract audio; n/s) | **done** (server: RNNoise + FFT denoise) | `UI/EditorScreen.kt:286`, `SRV/tools/VideoTools.kt:107-125` | `CC-AUDIO-05` |
| Beat marks / auto beat | Beats > **Auto-generate**, Add beat (Beats; n/s) | **missing** (roadmap 0.3, server) | `docs/ROADMAP.md` | `CC-AUDIO-06` — to write with the feature: server: beats detected on a click track; UI: beat marks drawn on the music lane |
| Audio fades | Not found (unconfirmed) | **done** in/out up to 5 s on clips, overlays and every sound; the preview plays a sound's fades as the export does | `UI/ToolSheets.kt` (`AudioFadeControls`), `shared/.../model/SoundMix.kt` (`fadeFactor`) | `CC-AUDIO-07` |
| Cut silences / fillers | Not found (unconfirmed) | **done** (server, Whisper for fillers) | `UI/ToolSheets.kt:211-228`, `SRV/tools/ToolService.kt:154` | `CC-AUDIO-08` |
| Waveform on timeline | Not found (unconfirmed) | **done**: every sound draws its waveform from the server (`GET /assets/{id}/waveform`, 50 levels a second), a take while recording from the microphone's live level, and clips on the main track show their own sound as a strip along their bottom (not on a muted clip) | `SRV/Media.kt` (`makeWaveform`), `UI/Timeline.kt` (`WavePaths`, `drawSound`, `drawClip`, `drawLiveTake`) | `CC-AUDIO-09` |
| Music steps down under voice | Not found (unconfirmed) | **done**: music (and any sound with **Lower under voice-overs** on, the default for music) drops to 30% of its level while a voice-over plays, over 0.3 s each way, voices close together holding it down; the same curve plays in the preview and goes to the export as volume keyframes (`SoundMix`) | `shared/.../model/SoundMix.kt`, `composeApp/src/androidMain/.../ExoPreviewPlayer.kt` (`applyLevels`), `SRV/backend/OpenChatCutBackend.kt` (`audioUpdate`) | `CC-AUDIO-10` |

## 5. AI and pro tools

| Feature | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Auto cut / templates | **AutoCut** on the main screen, core free (AutoCut) | **missing**; agent chat is the planned answer (see below) | `docs/ROADMAP.md` "Core" | `CC-AI-01` — to write with the feature: server: an automatic cut from clips and music gives a timeline within the asked length |
| Remove background | Edit > **Remove BG**, auto or brush (Remove BG; n/s) | **done** (auto, no brush): the person cut out by an open matting model on the server, or what stands still while the rest goes by (a thing on a dashboard, any shot from a fixed spot or stabilized on a subject; soft edges and mist stay half clear), behind them nothing (transparent, for an overlay over another clip), the picture blurred, or a colour from eight swatches (the last one remembered); clip or overlay; real progress on the clip and in the panel, Stop, hold to compare, Off at once; the fixed file is made once per look and kept while used. A real export keeps the transparency: the clip below shows around the person | `UI/FixPanels.kt` (`RemoveBackgroundPanel`), `shared/.../PictureFix.kt`, `SRV/tools/ToolService.kt` (`fix`), `SRV/tools/AiHelper.kt` (`matte`), `server/tools/clapchat_ai.py` (`matte`, `still`) | `CC-AI-02` |
| Chroma key | Same menu (Remove BG; n/s) | **missing** | none | `CC-AI-03` — to write with the feature: server: a green screen key removes the green |
| Retouch | Photos in store text; no mobile video steps (C; unconfirmed) | **missing** | none | `CC-AI-04` — to write with the feature: server: retouch changes only the face region |
| Auto reframe | Only web/desktop pages found (unconfirmed on mobile) | **done** for any clip longer than the frame on one side (3:4 or 16:9 in 9:16 sideways, 9:16 in 1:1 up and down): the server finds people (YOLOX-tiny), picks the one person the clip is about over its whole length, and the view follows slowly, at most half a frame a second, letting the person move 15 % off centre before it follows; with nobody in view it holds still on the best view. Clips that fit are skipped with a message. Agents: `reframe_clips` over MCP, a list in one undoable edit | `UI/EditorScreen.kt` (`tool_reframe`), `SRV/tools/ToolService.kt` (`reframe`), `SRV/tools/ToolMath.kt` (`reframe`), `server/tools/clapchat_ai.py` (`cmd_track`), `SRV/TimelineMcp.kt` | `CC-AI-05` |
| Motion tracking | Not on a page read (unconfirmed) | **missing** (reframe tracks a subject only to crop) | none | `CC-AI-06` — to write with the feature: server: an overlay follows a moving subject |
| Stabilisation | Clip > **Stabilize**, 3 levels (Stabilise; n/s) | **done**: Off, Light, Medium, Strong, each drawn as the motion it leaves; ffmpeg vid.stab in two passes on the server at low priority, on the clip's window plus half a second each side; the editor stays free while it works (progress on the clip, Stop), hold to compare, Off at once without the server; one file per source and level, kept while used and deleted a day after no clip uses it; also from an outside agent over MCP (`stabilize_clip`, `remove_background`). Measured: a known shake drops from 15.5 px to 0.03 px between frames; on phone footage the phone already steadied it gains nothing and can add a little roll. In a real export a stabilized clip moves 9.4 → 1.9 px a frame. **Subject** holds one picked thing still while the rest moves: a tap or drag puts a box on the preview, the server follows it to a fraction of a pixel (OpenCV), and moves, turns and zooms each frame by the least that hides the edges and keeps the picked box whole (at most 2×, past that it steadies and follows; the result may show up to 4 % past an edge the subject itself crosses, with the last line repeated); main clips only, as overlays preview as a still. Measured on a toy filmed on a dashboard: 11.9 → 0.2 px a frame at 1.36× zoom; on another that shakes out of the right edge, whole at 1.22× with its position held (holding its tilt too would take 2.29×) | `UI/FixPanels.kt` (`StabilizePanel`), `UI/SubjectFrame.kt`, `server/tools/clapchat_ai.py` (`cmd_lock`), `UI/Timeline.kt` (`drawWorking`), `shared/.../PictureFix.kt`, `SRV/tools/VideoTools.kt` (`stabilize`), `SRV/tools/ToolService.kt` (`fix`, `sweepFixes`), `SRV/TimelineMcp.kt` | `CC-AI-07` |
| Smooth slow-mo | Page only advises 120/240 fps filming; toggle unconfirmed | **done** (server: RIFE on GPU, else ffmpeg motion interpolation; 2x/4x) | `UI/ToolSheets.kt:231-241`, `SRV/tools/VideoTools.kt:139-221` | `CC-AI-08` |
| Keyframes | Diamond control: movement, opacity, scale (Keyframes; n/s) | **done**: one diamond keys position, zoom, rotation and opacity on a clip, overlay or text; diamonds on the selected item's tile (lit under the playhead), tap jumps there, long press opens the panel; the diamond and ◀ ▶ beside the playhead; a gesture on a keyed item changes or adds a diamond; panel with curve per diamond (Linear, Ease in, Ease out, Ease in-out, drawn as their paths, the last one remembered), copy and paste of a look, a one-tap slow zoom (photo pan-and-zoom), clear all; curves are the export renderer's own CSS timings and text keyframes reach the export | `UI/KeyframePanel.kt`, `UI/Timeline.kt` (`diamonds`, `drawDiamond`), `UI/Preview.kt` (two-finger turn), `shared/.../TimelineOps.kt` (`toggleKeyframe`, `slowZoom`), `shared/.../KeyframeCurves.kt`, `SRV/backend/OccMapping.kt` (`textKeyframes`) | `CC-AI-09` |
| Masks | Overlay page says it "doesn't cover masks"; mobile path only in a search summary (unconfirmed) | **missing** | none | `CC-AI-10` — to write with the feature: model: a mask shape round-trips; UI: drag the mask on the preview |
| Agent that edits for you | Not part of this comparison (a good mobile video editor has AI credits, Pro page) | **partial**: the Agent button opens a chat (text and hold-to-talk); the server runs Codex, Claude Code or the Anthropic API over its own MCP tools, streams the answer and tags each write with the turn; the answer counts its changes and has Replay (wired when the replay of the agent visuals lands); agents can insert, replace, trim, stretch, move and delete clips and texts one at a time, and a whole project written on an old revision is merged with what the app saved meanwhile. Missing: the animated replay itself (docs/AGENT-VISUALS.md slices 2-4) | `UI/ChatPanel.kt`, `app/ChatModel.kt`, `SRV/agent/AgentService.kt`, `SRV/agent/CliBrains.kt`, `SRV/TimelineMcp.kt`, `SRV/Store.kt` (`mergeProject`), `shared/.../ProjectMerge.kt` | `CC-AI-11` (`AgentChatTest`, `EditorSessionTest`, server `AgentTest`, `AgentBrainsTest`) |
| See what the agent did | Not part of this comparison | **partial**: an agent's edits replay on the timeline within a fixed time budget (≤ 1 s for one group, ≤ 3 s any turn): trims, cuts, deletes, inserts, moves, speed, transitions and lanes animate in duration space, the rest is counted on the chip; tap to skip; the chat's **Replay** closes the chat and plays that turn again; **Show agent actions** in Settings; preview animations and the ghost on the preview are still to come (docs/AGENT-VISUALS.md slices 3-4) | `UI/AgentReplayPlan.kt`, `UI/AgentReplay.kt`, `UI/Timeline.kt` (`drawReplay`) | `CC-AI-12` |

## 6. Export and share

| Feature | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Resolution | 720p, 1080p, 2K/4K where supported (Export; plan n/s) | **partial**: 720p, 1080p and 4K presets. The companion advertises the backend's maximum short side and applies that limit to export requests | `shared/.../api/Api.kt` (`ServerInfo`, `ExportPreset`), `SRV/Services.kt` (`ExportService`), `SRV/backend/OpenChatCutBackend.kt` (`export`) | `CC-EXPORT-01` |
| Frame rate | Mobile page gives none; store says 60 fps (C) | **done** 30 or 60 fps | `Api.kt:129` (preset "1080p 60 fps") | `CC-EXPORT-02` |
| 4K at 60 fps | Store: "up to 4K at 60 fps with no watermarks" (C); Pro help page lists it as Pro: **conflicting** | **partial**: 4K H.264 at 30 fps and 45 Mbit/s. The sheet shows **4K** only if the companion supports it and at least half the main track has enough visible source detail after crop, zoom and fit. The selected preset shows the output dimensions for the project's format | `shared/.../model/ExportQuality.kt`, `UI/Sheets.kt`, `UI/ToolSheets.kt`, `SRV/backend/OpenChatCutBackend.kt`, `ExportQualityTest`, `ExportFlowTest`, `export_sheet_4k.png`, `EndToEndTest` (single-pixel stripes on both axes) | `CC-EXPORT-03` |
| Watermark | Default end clip, removable; over-spec exports keep one (Export; Pro) | **done**: none ever | n/a | `CC-EXPORT-04` |
| Save to gallery | Saved to gallery (B; n/s) | **done** with progress | `composeApp/src/androidMain/.../AndroidPlatform.kt:184-205` | `CC-EXPORT-05` |
| Direct share to social apps | Share to TikTok, Instagram (B; n/s) | **partial**: "Open" the saved video, no share sheet | `UI/Sheets.kt:243-262` | `CC-EXPORT-06` |
| Size-limited export | Not found | **done** "Under 16 MB" preset | `Api.kt:131` | `CC-EXPORT-07` |
| Fast export of simple edits | n/a | **done**: chosen by itself for cuts, photos, placement, constant speed, still text and captions, clip sound and mixing; any number of clips, drawn a few at a time as the free memory allows; the rest goes to the configured renderer | `SRV/backend/FastExportPlan.kt`, `SRV/backend/FfmpegBackend.kt`, `SRV/backend/TextRaster.kt`, [comparison](TESTING.md#the-two-export-engines) | `CC-EXPORT-08` |

## 7. Gestures and interactions

| Gesture | Good mobile editor | Clapchat | Evidence | Test |
|---|---|---|---|---|
| Tap to select | "Tap the clip in the timeline" (A; confirmed) | **done**; tapping a selected clip deselects | `UI/Timeline.kt:262` | `CC-GEST-01` |
| Drag edges to trim | Confirmed (A) | **done**; hit area 14 dp (below the 48 dp guideline) | `UI/Timeline.kt:119,169-170` | `CC-GEST-02` |
| Drag sticker/overlay/text edges for duration | Confirmed (Stickers) | **done** for overlays, text, captions (right edge only), stickers and effects (both edges and the body) | `UI/Timeline.kt` (`Lane.Sticker`, `Lane.Effect`, `moveLayer`) | `CC-GEST-03` |
| Long-press to reorder | Confirmed (A) | **done** with a haptic on pick-up and on each slot | `UI/Timeline.kt:236-243,324` | `CC-GEST-04` |
| Pinch to zoom the timeline | "Zoom the timeline" (A); pinch wording only on iPad page: common pattern, unconfirmed | **done** 12-600 dp per second | `UI/Timeline.kt:249-258` | `CC-GEST-05` |
| Two-finger pinch/rotate on the preview | Pinch/drag/rotate for overlays and stickers; resize and rotate for clips (Overlay, Stickers, Vertical; confirmed) | **partial**: pinch + drag on the selected clip/overlay (rotation ignored there); texts and stickers take drag, pinch and two-finger rotate, texts with snapping | `UI/Preview.kt` (`PreviewStage`), `OPS` `transformAt` | `CC-GEST-06` |
| Scrub with a fixed centre playhead | Swipe thumbnails in the import view only (A); editor behaviour: common pattern, unconfirmed | **done**: drag the timeline, playhead fixed, with ruler; the picture follows the finger and the glide (Media3's scrubbing mode over clips kept on the phone); a calm release glides like any list, harder and repeated flicks go further each time; a drag across clips never leaves the preview on a decoder that lost its parameter sets (grey picture on Qualcomm Codec2) | `UI/Timeline.kt`, `UI/Glide.kt`, `composeApp/src/androidMain/.../ExoPreviewPlayer.kt` (`setScrubbing`), `ProxyCache.kt`, `PreviewRenderers.kt` | `CC-GEST-07` (`GlideTest`, `PreviewScrubTest`, phone; `PreviewTransitionsTest.CC_GEST_07_aJumpBeforeTheFirstPictureStartsANewDecoderAndLandsOnTheRightFrame`, phone) |
| Snapping with haptics | Not found: common pattern, unconfirmed | **done**: tick on clip edges while scrubbing, trim edge to playhead, reorder slots, speed 0.5/1/2x; a dragged text snaps to the centre lines, the safe margins and quarter turns | `UI/Timeline.kt:202,278-279,313,324`, `UI/Sheets.kt:126-131`, `UI/Preview.kt` (`snapText`) | `CC-GEST-08` |
| Swipe down to close panels | Not found: common pattern, unconfirmed | **partial**: bottom sheets dismiss by swipe; no panel without a sheet | `UI/Sheets.kt:70` | `CC-GEST-09` |
| Double-tap (e.g. zoom to fit, edit text) | Not found: common pattern, unconfirmed | **partial**: double tap on a text opens the Text panel; no double tap to fit a clip | `UI/Preview.kt` (`onEditText`) | `CC-GEST-10` |
| Swipe the bottom toolbar | "swipe through the bottom toolbar" (search summary only; unconfirmed) | **done** (scrolling row; 13 tools for a clip, no back chevron) | `UI/EditorScreen.kt:269`; giro1 "Seen" 3 | `CC-GEST-11` |
| Tool panels keep the picture visible | Panels sit under the preview (common pattern, unconfirmed) | **done** since `6a9f54d`: tool panels open in the timeline's place, the preview stays live and undimmed (crop draws on it); only Export and the agent stay modal | `UI/Sheets.kt:75`, `UI/EditorScreen.kt:266` | `CC-GEST-12` (`EditorGesturesTest.CC_GEST_12_aToolPanelTakesTheTimelinesPlaceAndThePictureStays`) |
| Keep the editor across rotation | Not documented | **done** since `e4d8263` | `UI/App.kt:40-58` | `CC-GEST-13` |

## 8. Ten gaps that matter most for a "as simple as a good mobile editor" daily editor

Ranked by how often a daily short-video editor hits them. Size: S = days, M = 1-2 weeks, L = more. Server = needs it.

| # | Gap | Why it matters | Size | Server |
|---|---|---|---|---|
| 1 | **Tool panels hide the picture** (no scrim, live preview, filter thumbnails, crop handles on the picture) | Every edit is judged on a dimmed frame; the biggest daily friction, and the giro1 top finding | M | no |
| 2 | **Options you have not picked are invisible** (chip fill equals sheet colour) and a visible way back from clip tools | Users cannot tell what a control offers or whether it is on | S | no |
| 3 | **Text like a good mobile video editor**: pinch-resize and rotate on the preview, font choice, colour picker, a few animated/template styles — **done** except animations | Text is on almost every short | M | no |
| 4 | **Rotation and two-finger rotate on the preview** (the model already holds it) — **done** for texts and pictures | Matches a good mobile editor's core gesture and fixes crooked shots | S | no |
| 5 | **Voice-over recording** and **detach audio** | Narration and "keep only the sound" are daily; both are roadmap-open | M (voice-over), S (detach) | no (detach can be local; the mix is already on the server) |
| 6 | **More than one audio track**, music from a built-in library and sound effects, waveform on the lane | Music is one track from the Files picker today; no effects, no layering | L | optional (library hosted by the server) |
| 7 | **Keyframe usability**: markers on the timeline, edit/remove, easing choice, rotation — **done** | Keyframes work but are invisible after they are set | M | no |
| 8 | **Stickers and effects** (shapes, emoji, a few video effects) | a good mobile editor's most visible creative layer; roadmap marks stickers as open | L | no for stickers, yes for rendered effects |
| 9 | **Stabilisation, background removal / chroma key** — **done** except chroma key | The two AI-ish tools people reach for most after captions; ffmpeg `vidstab` covers the first, a segmentation model the second | M (stabilise), L (remove BG) | yes |
| 10 | ~~Speed curves, 4K export~~ (done) **and a share sheet** | Sharing now needs the gallery first | S | no |

Not ranked, already in place and ahead of good mobile editors: silence and filler cutting, subject-follow reframe, GPU smooth
slow-motion, size-targeted export, MCP control by an outside agent.
