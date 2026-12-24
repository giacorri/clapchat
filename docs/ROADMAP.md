# Roadmap (draft v0 — the maintainer decides order and scope)

## 0.1 — first usable remote (done)
Pair with a server (QR or URL + token) · projects list · import from gallery with background upload ·
vertical preview from server proxies · timeline: reorder, trim, split, delete, duplicate · speed, speed curves, volume,
mute · one text layer · one music track · transitions between clips (cut, crossfade, slide, zoom) ·
9:16 / 3:4 / 1:1 / 16:9 · undo/redo · server export 1080p, download to gallery.

## Core: talk to the agent that edits for you
A first-class part of the app, not an add-on: a chat (typed or spoken) with an AI agent that edits the
timeline through the same API the touch UI uses ("remove the shaky bits", "make it 30 s on the beat",
"captions in Italian"); every change appears live on the timeline, explained in one line, undoable. The
companion server exposes the timeline as an MCP server too, so any agent (Claude Code, Codex) can drive it.
First version in 0.2; the 0.1 API and model are already shaped for it.

## 0.2 — the free basics, plus the first server tools (now)
Done: multiple text layers with outline, box and capitals · keyframes for position, zoom and opacity ·
picture-in-picture overlays · crop, rotate, mirror, blurred background fill · freeze frame, reverse ·
filters and basic colour (brightness, contrast, saturation, warmth) · picture and audio fades · export
presets (social, smooth 60 fps, YouTube, small, size target, 4K at 30 fps for qualifying footage) · several server addresses with automatic
switching · automatic captions with word timing (local Whisper) and styled presets · cut silences and
filler words · audio noise reduction · smooth slow motion with generated frames (GPU) · subject-follow
reframe from horizontal to vertical · several audio rows with music and sound effects from a built-in CC0
library, voice-over, extract audio, waveforms on every lane and music that steps down under voice-overs ·
stickers (own drawings, shapes, frames, labels, or a picture from the phone) with in and out motion · video
effects whose preview matches the export.

## 0.3 — what the server makes possible (beyond a phone editor)
Mute background voices, keep ambient sound · beat detection and "cut to the beat" · HDR (HLG) to SDR
tone mapping done right · loudness normalisation per platform · word-by-word caption highlight.

## 0.4
Templates: save a project's style and reuse it.

## Later
Stabilize → Subject, "keep it level": today the tilt is given up when correcting it would crop the subject (`LOCK_TURN_COST`), so a dashboard under a held toy still
rocks by ~3°; a box reaching the picture edge levels it to 0.6° but cuts the toy. Idea: hold the tilt and fill the thin strip left at the edge ·
iOS app · project sync and hand-off with OpenChatCut on desktop · shared projects (two phones, one edit) ·
offline queue (edit on the plane, sync when back) · plugin backends beyond OpenChatCut.
