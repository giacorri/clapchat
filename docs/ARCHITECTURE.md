# Architecture

Clapchat has three modules. The phone edits; the server stores, previews and renders.

| Module | What it is | Runs on |
|---|---|---|
| `shared` | Project model, timeline operations, undo history, API types and client | phone, server, (iOS) |
| `server` | Companion server: projects, resumable uploads, proxies, exports, MCP endpoint | Docker / any JVM |
| `composeApp` | The app: Compose Multiplatform UI, Media3 preview, background uploads | Android (iOS scaffolded) |

## The project model
`shared/.../model/Model.kt` is the single source of truth, a versioned JSON document (`Project.SCHEMA`).

- A project has **tracks**; the main video track holds **clips** in order, `overlay-N` tracks hold one
  picture-in-picture layer each, the `text` track holds text items, `captions` the automatic captions,
  the `music` track one audio item (documents from before the library), and each `sound-N` track is a row of
  sounds that never overlap: music and sound effects from the library or the phone, voice-over takes and the
  sound taken out of a clip (`AudioItem.role`; the clip is muted and the sound points at the clip's own file).
  A new sound takes the first row with room; a sound dragged to a full place opens a row there; an empty row goes
  (`TimelineOps.addAudio`, `moveSoundToRow`, `settleSound`). Schema 4 documents had one sound per track and are
  packed into rows on reading.
- The `stickers` track holds **stickers**: a picture (a catalogue drawing or a phone PNG with transparency) placed
  like an overlay, with its own in and out motion (pop, fade, slide) and opacity. `StickerMotions` is the one place
  the motion is worked out: the preview samples `at`, the export bakes `keyframes`. The catalogue ships inside the
  server (`server/src/main/resources/stickers`, own CC0 drawings, licences in its `LICENSES.md`, made by
  `server/stickers/make_stickers.py`); `GET /stickers` lists it, `POST /stickers/{id}/asset` makes a drawing an
  ordinary asset (`stk-<id>`) the first time a project uses it.
- The `fx` track holds **video effects** over a stretch of time (`VideoFxItem`: kind and strength); a clip's effects
  are effect items spanning it. `VideoFxLook` turns a kind and strength into the export renderer's shader passes
  and numbers, and says where the export cuts the main track so each effect's clock starts where the effect does.
- How loud a sound is at each moment (volume, fades, music stepping down under voice-overs) is one shared
  function, `SoundMix`: the preview samples `gainAt`, the export sends `duckCurve` as volume keyframes.
- The built-in **library** of music and sound effects ships inside the server (`server/src/main/resources/library`,
  CC0 or public domain, sources and licences in its `LICENSES.md`); `GET /library` lists it, `GET /library/{id}/audio`
  plays a piece, `POST /library/{id}/asset` makes it an ordinary asset (`lib-<id>`) the first time a project uses it.
- Server tools (captions, silences, slow motion, reverse, freeze, denoise, reframe) return a `ToolResult`;
  `TimelineOps.applyTool` turns it into one ordinary, undoable edit. Files they make are new assets whose
  `origin` says what they came from.
- Every item already carries a `transform`, `keyframes` and a typed list of `effects`. Effects the app does not
  know are kept as raw JSON (`UnknownEffect`), so newer documents round-trip through older apps.
- All edits go through `TimelineOps` (pure functions, tested in `TimelineOpsTest`); `Limits` holds every limit.
- Old documents stay readable: bump `Project.SCHEMA` and migrate in `ProjectJson`; a newer schema is refused
  instead of being silently damaged.

## Data flow
1. **Pairing**: the server prints a `clapchat://pair?url=…&url=…&token=…` QR code with every address; the
   app stores them and picks the one that answers (`shared/.../api/Addresses.kt`), again on every network change.
2. **Upload**: each picked file becomes an asset id; WorkManager uploads it in 4 MB chunks (`PATCH` with
   `Upload-Offset`), resuming from the offset the server reports. A file already on the server's machine can be linked
   instead (`POST /assets/link`): `Store.original` is then a symbolic link, and `LinkedWindows` hands the backend only the
   parts the timeline plays.
3. **Processing**: the server probes the file and makes a proxy (H.264, short side 540, 30 fps, a key frame at every
   multiple of 0.5 s and none between: `Limits.PROXY_KEYFRAME_US`; no B-frames, which Media3 would drop at the end of
   a clip),
   a thumbnail, a filmstrip and, for a file with sound, its waveform (`GET /assets/{id}/waveform`: one byte
   a 1/50 s, `Waveform` in `shared/.../api/Api.kt`). Optional NVENC encoding (`CLAPCHAT_PROXY_ENCODER=nvenc`).
   A video with transparency also gets `layer.mp4` (`GET /assets/{id}/layer`, `Asset.alpha`): a picture twice as tall,
   the colour times its opacity above the opacity as grey, since phones decode no video with alpha.
   When the proxy's encoding changes, `Media.PROXY_VERSION` goes up and the server makes older proxies again at start.
4. **Editing**: the project on the server is the only source; the app and agents both edit it, and neither
   overwrites the other. Every write names the revision it started from, and one that comes late is merged by
   `ProjectMerge` (per item and field: different things both stay; the same field of the same item has one winner).
   - The app edits locally with undo/redo and saves the whole project with `Base-Revision` and `On-Conflict: reject`.
     Refused, it merges the server's version with its own unsaved edits (the user's value wins), shows what came in as
     one undo step, and saves again. It polls the project, so edits made by agents appear live.
   - An agent changes one thing at a time over MCP, always on the latest revision (`Store.updateProject`), or `PUT`s a
     whole project with its `Base-Revision`. If the project moved on, the server merges (`Store.mergeProject`; the
     arriving write wins) and the reply carries, beside the saved project, a `merge` report (`MergeReport`): what others
     had changed, which of their values were replaced, which deletes did not happen because the item was edited.
   - To merge, the server keeps the last `Limits.KEPT_REVISIONS` replaced revisions of each project in
     `<data>/revisions/<project>/<revision>.json.gz`. A base older than those, or a write the merge would lose
     something of, gets a 409 that says so and changes nothing: read the project again and redo the edit.
5. **Preview**: Media3 plays the proxies as a playlist with clipping per clip, speed and volume applied. A video laid
   over the main track has a player of its own (`LayerPlayers`), readied 1.5 s ahead and kept on the playhead's frame,
   drawn by `LayerView`, which puts the two halves of a `layer.mp4` together; until its first picture, or on a server
   without that file, a still of its first frame stands in. The proxies a
   project uses are brought to the phone when it opens (`ProxyCache`, up to a quarter of the phone's free space, not on a metered connection), under an
   address that names their version (`Asset.proxyVersion`): scrubbing asks for pictures of other clips many times a
   second, far more than a network answers. Until a proxy is there, the timeline's own small pictures stand in while
   scrubbing (`PreviewPlayer.stills`). A clip
   plays straight on from the one before wherever it starts in its proxy: the decoder reads on from the key frame before
   the cut, ahead of time, and the renderers leave out what comes before it. In a file without regular key frames (a
   phone's own, still uploading) Media3 restarts the decoders at the cut (a muted clip carries no sound track, so only
   the picture waits). A decoder that has not shown its
   first picture is replaced rather than flushed (`PreviewRenderers.kt`: Qualcomm's Codec2 decoder loses the
   parameter sets otherwise and shows grey). The surface is stretched to the box of the clip whose picture is on it
   (`PreviewPlayer.picture`), not of the clip under the playhead: pictures arrive a little before or well after the
   playhead crosses a cut, and would show squashed in the other clip's shape (`PreviewPictures.kt`). Music
   plays on a second player kept in sync, each sound on a player of its own readied just before it starts, its
   level set at every tick from `SoundMix` so fades and steps under voices sound as they will in the export.
   Voice-over takes are recorded on the phone and upload like any picked file. Nothing is encoded on the phone.
6. **Export**: the server queues one export at a time and hands the timeline to the editing backend, then the
   app downloads the MP4 into the gallery (`Movies/Clapchat`).

## Editing backends
`server/.../backend/EditingBackend.kt` is the only door to a renderer. `OpenChatCutBackend` implements it over
OpenChatCut's external MCP (`McpClient` is a generic Streamable HTTP client):

- one OpenChatCut project per Clapchat project, remembered in the data folder;
- an offline edit session: clear the timeline, import media by path, add clips, transitions, text and music,
  check the resulting layout, export, then review (commit) the session;
- when OpenChatCut hides its export tools or reports a lease because the project is open in a browser tab,
  the export fails with `backend_project_open` and a message asking to close that tab.

How the model maps onto OpenChatCut (`OccMapping`, unit-tested, and checked pixel by pixel in `EndToEndTest`):

- the canvas uses fit "contain"; `Geometry` (shared with the app's preview) says where each picture lands,
  and the mapping turns that into OpenChatCut's scale and offsets, so crop, rotation, zoom and position
  render where the preview shows them;
- overlays get one video track each, above the main track; text sits on the top track and a text box is a
  solid shape on the track under it (OpenChatCut accepts but does not draw text outlines or backgrounds;
  an outline renders as its soft shadow);
- colour: brightness/contrast/saturation become filters, warmth, sepia, vignette and grain become library
  looks; fades and audio fades map to fades and volume keyframes;
- stickers become image items on tracks above the texts, their motion baked into keyframes; video effects cut the
  main clips into pieces at their edges (`VideoFxLook.pieces`) and add OpenChatCut's built-in shader effects to the
  pieces under them, a flash is a white solid with opacity keyframes and the pulse is sampled scale keyframes. The
  app's preview runs the same shader formulas (AGSL, `VideoFxPreview.android.kt`), so it shows what the export
  draws; an effect the export cannot reproduce exactly is not offered;
- a crossfade is not one of OpenChatCut's transitions, which draw both clips fitted to the canvas without crop, zoom or
  keyframes. `Crossfades` (shared) finds its window: centred on the cut, moved or shortened where a clip has no footage
  left beyond it, never past half of a clip. `CrossfadePlan` lays the two clips over each other on neighbouring tracks
  for that window, each one item played straight through; opacity keyframes on the one that covers the other make the
  mix, volume keyframes change the sound over at the cut. The timeline keeps its length. With no footage left on
  either side it is a cut, and the export says so. In the preview the player decodes one clip at a time, so `CutStills`
  mixes in the other as a still, the picture it shows at the cut;
- exports are 480p, 720p, 1080p or 4K, with a bitrate from the preset or a size target. The companion's info
  response advertises the backend's maximum short side (`maxExportShortSide`). Older responses default
  to 1080p. OpenChatCut's `export_video` scales to 1080p at most, so for 4K the finished timeline
  is made that size for the render, with its own copy nested in it (`enlarge`), which enlarges everything together. The app offers 4K at 30 fps when the backend supports it and `ExportQuality` finds enough visible
  source detail in at least half the main track's duration.

The OpenChatCut adapter is tested against v0.2.18 and its main branch at bc6aaaf4 (`OpenChatCutBackend.TESTED_VERSION`).

### Fast export

`FfmpegBackend` wraps the configured backend and draws simple edits itself, several times faster: cuts, photos, moved,
cropped or shrunken clips, constant speed, still text and captions, clip sound, music, sounds, fades and ducking.
`whyNotFast` names what it leaves to the other one (transitions, speed curves, effects, keyframes, stickers, overlays,
4K…); a fast render that fails goes there too. The log says which engine made a file and why.

FFmpeg holds every clip of a graph open, about 100 MB each for a large camera file. When the free memory does not hold them
all, `FfmpegBackend` draws the picture in parts, a few clips at a time, into one encoder that never stops: the file is the
same to the bit as one drawn whole, with no intermediate files and nothing joined.

`FastGraph` works on the timeline's frame grid and shares placement with `OccMapping` and ducking with `SoundMix`;
`TextRaster` draws text with the app's fonts, measured as the browser does. What `whyNotFast` lets through must pass the
[comparison of the two engines](TESTING.md#the-two-export-engines).

## Server tools
`ToolService` (`server/.../tools/`) runs reverse, flips, freeze frame, clean sound, slow motion, cut silences,
captions and reframe as queued jobs. A job reads the project (clip windows, speeds, format) and returns a
`ToolResult`: a derived asset (its `AssetRef.origin` says how it was made, so reversing or flipping twice goes back
to the original), cuts in source time, captions with word timings in timeline time, or reframe keyframes in
item-local time. The app applies it with `TimelineOps` as one undoable edit; the server never edits the project.
`VideoTools` holds the ffmpeg recipes, `AiHelper` talks to the Python helper (`server/tools/clapchat_ai.py`:
faster-whisper and OpenCV, which also holds a picked subject still), `ToolMath` the pure parts (silence cuts, caption grouping, reframe path).

## Speed curves
A `SpeedCurve` is a list of points on the clip's **source** time, so trims and splits leave it alone. `Retimed`
(`Clip`, `AudioItem`) turns source time into time in the clip and back (`localAt`, `sourceAt`); everything that places
something on the timeline goes through it, never through `speed` alone. The preview sets the player's speed along the
curve and reads its position back through it. OpenChatCut knows one speed per clip, so before an export
`SpeedCurves` renders each such clip along its curve (`VideoTools.retime`; the sound with `TimeStretch`, as ffmpeg's
`atempo` drifts by hundreds of ms on a changing speed) into `<asset>.curve-<hash>.*` beside the original, and hands the
backend that file at 1x. The same curve gives the same file, kept until the asset is deleted.

## The timeline as MCP
`POST /mcp` (same bearer token) is an MCP server over JSON-RPC: `read_timeline`, `list_projects`, `list_media` and point
edits (`split_at`, `insert_clip`, `replace_clip`, `move_clip`, `trim_clip`, `set_clip_length`, `set_clip_speed`, `set_speed_curve`, `set_volume`, `set_transition`, `add_text`,
`update_text`, `list_stickers`, `add_sticker`, `update_sticker`, `add_effect`, `update_effect`, `delete_item`,
`set_format`, `extract_audio`, `stabilize_clip`, `remove_background`, `reframe_clips`; the last three wait for the
server's job and then apply its result). Edits bump the revision exactly like the app's saves; one that names an item
that is gone is an error, not a silent no-op. This is the
API the in-app agent chat (0.2) will use.

## API
REST under `/api/v1` (`ApiPaths` in `shared`). Every route but `/health` needs `Authorization: Bearer <token>`.
Errors are `{code, message}` with the codes in `ErrorCodes`; messages are written for people and shown as is.
