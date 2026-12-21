# Agent visuals: how the phone shows what an agent did

Status: design, ready to build. Read with [STYLE.md](STYLE.md) (motion, colours, words) and
[ARCHITECTURE.md](ARCHITECTURE.md) (model, sync).

You ask an agent "shorten the clips" or "cut the silences". It opens the project on the server, edits it with
Clapchat's tools (`server/.../TimelineMcp.kt`) and saves. The phone receives the new project, **diffs** it against
the one on screen and **replays the differences**, so you see what the agent did, fast and good-looking. It works
for any agent, including outside ones over MCP, because it needs only two project snapshots. A setting
**Show agent actions** (on by default) turns the replay off: changes then apply at once. **Undo takes the whole
agent turn back.**

Four rules hold everywhere below:

1. **The model is never late.** The new project becomes the editor's state the moment it arrives (save, undo and
   export see it at once). The replay is only a drawing layer on top; skipping it changes nothing but pixels.
2. **The replay never blocks you.** Any touch on the timeline or the preview finishes it in 120 ms, then your
   gesture runs on the new state.
3. **The whole replay fits a fixed budget** (§2), whatever the number of changes.
4. **Every change is accounted for.** Each difference is either animated or counted in a chip; nothing changes
   on screen without a trace.

---

## 0. What exists today and what this adds

| Today | Where | This design |
|---|---|---|
| The app polls the project every 2.5 s and adopts a newer revision as one undo step per poll, with the banner "Updated by another editor. Undo to revert." | `EditorModel.pollServer`, `adoptServer` | Polls faster while an agent turn is open; an agent turn is **one** undo step however many polls it spans; the banner becomes the replay and its end chip. |
| Each MCP edit bumps the revision; nothing says who made it or which request it belongs to. | `TimelineMcp.edit`, `Store.updateProject` | A small **change log** on the server: actor, turn, tool, one line (§1.6). |
| Server tools (silences, captions, reframe…) are run by the app, which applies the `ToolResult` locally. Agents cannot run them. | `EditorModel.runTool`, `TimelineOps.applyTool` | When an agent runs a tool (a later MCP tool), the server applies the result with the same `TimelineOps.applyTool` and logs the tool; the diff recognises the result either way. |
| A save that conflicts adopts the server copy; the user's step goes into undo. | `EditorModel.save` | A three-way merge keeps both sides (§4.2). |
| Cancelling a tool panel restores the whole project as it was when the panel opened. | `EditorScreen.kt` `closePanel(keep = false)` | Restores only what the panel changed, so it cannot wipe an agent edit made meanwhile (§4.4). |
| `Geometry.colorMatrix(look)` tints the preview. | `shared/.../model/Geometry.kt` | Reused to draw the before/after wipe of filters and colour on tiles and preview. |

New code, all pure where it can be:

- `shared/.../model/ProjectDiff.kt` — `ProjectDiff.diff(old, new, hints): List<Change>` and `group(...)`. Pure,
  common, also used by the server to write the one-line summary of a turn.
- `composeApp/.../agent/ReplayPlan.kt` — `ReplayPlanner.plan(groups, old, new, viewport): ReplayPlan`. Pure:
  times in milliseconds, no Compose; this is what the budget tests check.
- `composeApp/.../agent/Replay.kt` — the running replay (`ReplayState`), the frame it draws, skip and replay.
- `Timeline.kt` and `Preview.kt` draw from a `ReplayFrame` while a replay runs, from the project otherwise.

---

## 1. The diff

`diff(old, new)` returns a list of semantic `Change`s; `group(changes, hints)` folds them into `ChangeGroup`s,
which are what the user sees (one beat, one chip each). Revision, `updatedAt` and item order inside a non-main
track are ignored.

### 1.1 Identity

Items are matched **by id** across all tracks. Clips on the main track have no stored start (it is the sum of the
durations before them), so a clip that "moved in time" because an earlier clip changed is **not** a change: that
ripple is a consequence, drawn by the main-track animation (§3.1).

Tracks are matched by id (`main`, `text`, `captions`, `music`, `overlay-N`). A track that appears or disappears is
not its own change; the lane animates in or out with its first or last item.

### 1.2 Main track: families, then moves, then fields

Done in this order, because a split and a silence cut also create new ids.

1. **Survivors, removed, added.** `S` = ids in both, `R` = only in old, `A` = only in new.
2. **Families.** For each added clip `N`, find a survivor `P` with the same `assetId`, the same speed, and an old
   source window that contains `N`'s window: `P.old.in ≤ N.in` and `N.out ≤ P.old.out`. `N` is a *piece* of `P`.
   Collect all pieces of `P` (the survivor's new window is a piece too), sort by source in-point:
   - pieces touch (`piece[i].out == piece[i+1].in`) → **Split** of `P` at each joint (one change per joint);
   - pieces leave gaps → **CutRanges** of `P`, the gaps being the removed source ranges (this is what
     `TimelineOps.removeSourceRanges` produces; note it gives the *first kept piece* the original id, which is why
     containment, not "the survivor keeps the start", is the test);
   - both at once (a gap here, a joint there) → CutRanges plus Splits.
   A removed clip whose window is entirely covered by a cut range of the hints (§1.6) is folded into its
   CutRanges as "whole clip cut" instead of a Delete.
3. **Freeze, duplicate, insert** for the added clips left:
   - its asset's `origin.tool == Freeze` → **FreezeInserted** (next to the clip whose asset is `origin.sourceAssetId`);
   - same asset, window, speed and look as the clip right before it → **Duplicated**;
   - otherwise → **Inserted** (with `newAsset = true` when the asset is not in old's asset list).
4. **Deletes**: every id in `R` not folded above → **Deleted**.
5. **Moves.** Take the order of survivors (a family counts once, at its original clip) in old and in new. Compute
   the longest increasing subsequence of old indices in new order; survivors outside it are **Moved**
   (`fromIndex`, `toIndex`). This gives the fewest moves: swapping two neighbours is one move, not two.
6. **Field changes** on each survivor, comparing old and new:

| Change | Detected when | Notes |
|---|---|---|
| `Trimmed(side)` | same asset, source window changed, not part of a family | `side` = start, end or both. `setSpeed` may also push `sourceOut` out to keep `MIN_CLIP_US`: if speed changed and only `sourceOut` grew, fold it into `SpeedChanged`. |
| `SpeedChanged(from, to)` | `speed` differs | |
| `VolumeChanged(from, to)` / `Muted(on)` | `volume` / `muted` differ | also on overlays and music |
| `TransitionSet(from, to)` | `transitionOut` differs (kind or length) | null and `Cut` are the same; `to == null` is "removed" |
| `MediaReplaced(tool)` | `assetId` differs | `tool` = new asset's `origin.tool` when `origin.sourceAssetId` is the old asset (Reverse, FlipH, FlipV, Denoise, SlowMotion); a second reverse or flip points back to the source asset: detect "old asset's origin points at the new one" and report the same tool (undoing it). Otherwise `tool = null` (plain replace). |
| `LookChanged(kind)` | per effect type in `effects`: `FilterEffect` (look or intensity), `ColorEffect`, `FadeEffect`, `AudioFadeEffect`, an `UnknownEffect` by `type` | added, changed, removed are one kind with `from`/`to` |
| `Cropped(from, to)` | `crop` differs | |
| `Rotated(from, to)` | `transform.rotation` differs | |
| `Placed` | `transform` x, y, scale, opacity differ (no keyframes changed) | |
| `BlurFill(from, to)` | `blurFill` differs | |
| `KeyframesChanged(property, added, removed, moved)` | per `AnimatedProperty`, keyframes compared by `atUs` (within `KEYFRAME_SNAP_US`) | |
| `Reframed` | `KeyframesChanged(X)` with ≥ 3 keyframes **and** `transform.scale` changed in the same diff, or hint tool = Reframe | folds those two changes into one |

### 1.3 Layers

| Item | Changes |
|---|---|
| Text (`text` track) | `TextAdded`, `TextRemoved`, `TextEdited(from, to)` (string), `TextTimed` (start or length), `TextPlaced` (transform), `TextStyled` (any `TextStyle` field), keyframes as above |
| Captions (`captions` track) | compared as a whole, not line by line: track empty → non-empty = `CaptionsAdded(lines, language?)`; all lines' styles changed together = `CaptionsRestyled`; same lines with shifted times (the ripple of a silence cut) = part of that `CutRanges`, not its own change; anything else = `CaptionsReplaced(lines)` |
| Music (`music` track) | `MusicAdded`, `MusicRemoved`, `MusicReplaced` (asset), volume and mute as above, `MusicTimed` |
| Overlays (`overlay-N`) | `OverlayAdded`, `OverlayRemoved`, `OverlayTimed` (start or window), placement, crop, look, keyframes as for clips |

### 1.4 Project

`FormatChanged(from, to)`, `FpsChanged`, `Renamed`, `TrackMuted` / `TrackHidden` per track.

### 1.5 Completeness

The diff is total: if `old` and `new` differ anywhere but revision and `updatedAt`, at least one change is
reported, and a field nobody recognises gives `Other(itemId?, path)`, shown as "Other changes". This is tested
with random edit sequences (§5.1), so a field added to the model later cannot change silently on screen.

### 1.6 Hints: the change log

The diff works with snapshots alone (any agent, any server version). When the server knows more it says so, and
the diff uses it only to **group and name**, never to decide what changed.

Server side (small, additive):

- Every write is logged per project, kept for the last 200 revisions:
  `ChangeEntry(revision, actor = App | Agent, agentName?, turnId?, tool?, summary?, at)`.
- The in-app chat sends `Clapchat-Turn: <id>` on its MCP calls. An outside MCP client sends nothing: the server
  makes one turn per MCP session that closes after **8 s** without a write. `TimelineMcp` hands out no session
  today: it starts returning an `Mcp-Session-Id` on `initialize`, as Streamable HTTP allows; a client that sends
  none is grouped by bearer token and the same 8 s gap.
- `tool` is the MCP tool name (`trim_clip`, later `run_tool:silences`); `summary` is a tool result's own line
  ("Removed 14 s of silence in 9 places").
- `GET /api/v1/projects/{id}/changes?since=<revision>` (new path in `ApiPaths`) returns the entries and
  `openTurn: {turnId, agentName}?`.

App side: when a newer revision appears, the app reads the changes since the revision on screen. Entries with
`actor = App` that are its own saves are skipped. While `openTurn` is set the project poll runs every
**700 ms** instead of 2.5 s. An older server without the path → every foreign revision is one anonymous turn,
labelled "Updated by another editor".

### 1.7 Grouping

Groups are built in this order; a change joins the first rule that takes it:

1. **One tool, one group.** Changes that the hints tie to one server tool (a `CutRanges` on nine clips from one
   silence job, captions, a reframe) form one group named after the tool.
2. **Same kind, same value.** All `SpeedChanged(to = 2.0)` → "Speed 2× on 12 clips". Same kind, different values
   → one group with a general label ("Speed changed on 12 clips").
3. **A family stays together.** A clip's splits plus its trim from the same tool are one group.
4. Everything else: one group per kind.

Inside a group, items are ordered by timeline position: waves always run left to right.

**Beat order** (the story the replay tells): the timeline's shape settles first, then looks on the settled
tiles, then layers.

1. Format · 2. Deletes and cut ranges · 3. Splits · 4. Trims and speed · 5. Moves · 6. Inserts, duplicates,
freezes · 7. Media replaced (reverse, flip, slow motion, clean sound) · 8. Transitions · 9. Filters, colour, fades ·
10. Crop, rotate, placement, reframe, keyframes · 11. Overlays · 12. Text · 13. Captions · 14. Music and volume ·
15. Other.

Ties break by the first affected time.

---

## 2. The time budget

### 2.1 Numbers

All times are slots in the plan, so they are deterministic and testable; springs are tuned to settle inside their
slot and snap to the end value at its end.

| Quantity | Value | Why |
|---|---|---|
| Element motion `m` | **300 ms** (`Motion.LONG`), never under 150 ms (`Motion.SHORT`) | STYLE: durations 150–300 ms |
| Wave window `W` for a group of `n` on-screen items | `min(360, 30 × (n − 1))` ms; stagger step `W / (n − 1)` | 2 items are 30 ms apart; 13 or more share a 360 ms wave |
| Items animated one by one per group | **at most 40** (the ones on screen, nearest the centre first); the rest take their end state at the beat's end | 1000 tiny tiles moving one by one read as noise, and cost frames |
| Beat length `L` | `m + W` ≤ **660 ms** | |
| Beat spacing | the next beat starts at **60 %** of the previous one (≤ 396 ms) | overlap keeps it one gesture, not a slideshow |
| Camera phase | **0 ms** if every affected range is on screen, else **280 ms**, once, at the start | |
| Ghost cursor | **+240 ms** before its beat, only where §3.3 allows it | |
| Beats | **at most 6**: groups 6 and later merge into one last beat, "and N more changes" | |
| **Cap: one group** | **≤ 1.0 s** | worst: camera 280 + ghost 240 + 300 = 820 ms; 1000 items: 280 + 660 = 940 ms |
| **Cap: up to 3 groups** | **≤ 1.8 s** | worst: 280 + 2 × 396 + 660 = 1732 ms |
| **Cap: any turn** | **≤ 3.0 s** | worst: 280 + 5 × 396 + 660 = 2920 ms |
| End chip | stays **4 s** after the replay, not part of the budget | the timeline is live underneath |

If a plan still comes out over its cap (ghosts plus long waves), the planner (1) drops the ghosts, (2) scales every
slot by `cap / total`, never below 150 ms of motion, (3) merges the lowest beats into the last one. The budget
tests (§5.2) prove it for N = 1 to 1000.

### 2.2 Big counts collapse

- A group always animates as **one wave**, never item after item.
- Its chip carries a **counter** that counts up with the wave in tabular digits ("47 clips shortened"), so the
  number is read, not counted on tiles.
- Items off screen are not animated: the edge indicator says where they are (§3.4).
- Totals that a person cares about ride along: a cut or a trim shows the project length counting down in the
  ruler's total ("1:42 → 1:28", "−14 s" in the chip).

### 2.3 Batches that arrive in pieces

An agent turn often lands in several polls. Each batch replays as it arrives (it feels live), with its own
budget. A batch arriving during a replay waits; when the replay ends, all waiting batches merge into **one** diff
from the project on screen to the latest one, so a backlog never plays as a queue. A batch never waits more than
3 s. The diff always starts from what is **displayed**, never from an older revision: nothing plays backwards.

### 2.4 Skip and replay

- **Skip**: a tap anywhere on the timeline, the preview or the chip finishes the replay: everything takes its end
  state with a 120 ms crossfade. A gesture that starts on the timeline first skips, then hit-tests the new state,
  so the finger always lands on what it sees.
- **Replay**: the agent's line in the chat ends with a change card (§3.6) with **Replay**. The app keeps the
  turn's two snapshots (before, after; the last 20 turns, in memory). Replay plays them through the same planner;
  if the project changed since, it plays the stored snapshots and ends with a 120 ms crossfade to the current
  state, which is honest about what is there now.
- **Off** (setting or the system's "Remove animations"): no replay. The project changes at once, the changed
  tiles keep an accent border for 1.2 s, and the end chip still appears. State is always shown.

---

## 3. Animations, per feature

### 3.1 The engine: everything is an interpolation between two layouts

The planner turns each group into tweens on drawn elements, from their place in `old` to their place in `new`:

- **The main track animates in duration space, not position space.** Each clip tile has a duration that tweens
  from old to new (0 for an inserted or deleted one) on its group's beat; the tiles' x positions are the running
  sum of those durations. The track is magnetic by construction: no tile overlaps or leaves a hole mid-animation,
  even when 47 trims ripple in a wave.
- Moves cannot be durations, so a move lifts the tile out (its slot closes to 0) while a lifted copy flies above
  the track to its new slot, which opens from 0. It is the same lift the user's own reorder uses
  (`Timeline.kt` reorder: scale 1.08, shadow, `Motion.bouncy()` glide), so agent and user look alike.
- Lane items (text, captions, overlays, music) have absolute times: start and end tween directly. Captions that
  ripple with a cut follow the progress of the clip under them, so they ride with the track.
- Easing: geometry uses an emphasised decelerate curve, cubic (0.2, 0, 0, 1); things that pop in (dots, overlays,
  markers) use `Motion.bouncy()`; fades are linear.
- Colour: everything the agent touched flashes the accent (`#4fc3f7`): border 2 dp at 100 % fading to 0 over the
  beat. Removal is the one meaning that gets the danger colour (`#ff4d4d` at 35 % over the leaving tile).
  Nothing is told by colour alone: every beat also moves or shows a mark.

### 3.2 The catalogue

"Share" is the part of the beat the motion uses; a beat is `m + W` long (§2.1). Chip words follow STYLE: verbs,
sentence case, values as a person says them.

| Group | What moves, from where to where | Easing, share | Chip | Haptic | Off screen |
|---|---|---|---|---|---|
| **Trimmed** (1 or many) | the trimmed edge slides in; for many, edges wave left to right and the track closes up behind them | geometry, 100 % | "Trimmed clip" · "Shortened 47 clips · −22 s" | none | counter only, edge indicator |
| **Split** | a 2 dp accent cut line draws top to bottom at the joint (90 ms), the two halves part by 4 dp and spring back together | line 30 %, part/close 70 % bouncy | "Split clip" · "Split 3 clips" | `SegmentTick` per cut, max 3 | joint not drawn; counter |
| **Cut ranges** (silences, fillers, any gap cut) | the removed source ranges show as danger-tinted slivers on the tile, then shrink to 0 in one wave; the pieces close up; captions ride along; the ruler total counts down | slivers appear 20 %, shrink 80 % geometry | "Cut 47 silences · −14 s" (from the tool summary when present) | one `SegmentTick` at the wave's end | camera zooms out to fit; the rest counted |
| **Deleted** | tile takes the danger tint, shrinks to 0 width while fading; neighbours close the gap | geometry 100 % | "Deleted clip" · "Deleted 5 clips" | none | counter |
| **Inserted** | the slot opens from 0 and the tile grows into it; its filmstrip fades in; a new upload shows the usual processing dim | geometry; filmstrip fade last 40 % | "Added clip" · "Added 6 clips" | none | edge indicator |
| **Duplicated** | the copy peels off the original to the right with a shadow as its slot opens | geometry | "Duplicated clip" | none | counter |
| **Freeze frame** | the still drops into its slot from 8 dp above with a small bounce (STYLE's "clip that bounces into place") | bouncy | "Freeze frame added" | `SegmentTick` | edge indicator |
| **Moved** | lift, fly above the track, drop (as the user's reorder) | bouncy glide | "Moved clip" · "Reordered 5 clips" | none (the user's reorder ticks; a replay must not buzz per slot) | camera frames source and target |
| **Speed** | the tile's duration tweens (it is a trim in time); the speed badge counts like an odometer (1× → 2×); a light chevron texture sweeps across the tile, rightward for faster, stretched for slower | geometry 100 %, badge last 50 % | "Speed 2×" · "Speed changed on 4 clips" | none | counter |
| **Volume / mute** | a 3 dp level bar rises or falls on the tile's bottom from old to new; mute draws a slash over the speaker mark (stroke draw-on) | standard 220 ms inside the beat | "Volume 60 %" · "Muted 3 clips" | none | counter |
| **Transition** | the transition dot at the cut pops in (0 → 1.15 → 1); for a crossfade the two tiles overlap by the transition's length and dissolve into each other once, then settle | bouncy dot 50 %, dissolve 50 % | "Crossfade added" · "Transitions on 8 cuts" | none | counter |
| **Filter, colour** | a vertical accent line sweeps left to right over the tile's frames; left of the line the frames carry the new look (`Geometry.colorMatrix`); the same wipe crosses the preview when that clip is under the playhead | linear sweep 100 % | "Filter: Warm" · "Colour adjusted on 6 clips" | none | tiles only; preview untouched |
| **Fades** | a soft ramp draws at the tile's start or end (alpha triangle), growing from 0 to its length | geometry | "Fade in added" | none | counter |
| **Crop** | on the preview (if under the playhead): the full frame dims outside the new crop rectangle, then the rectangle zooms to fill; on the tile, a small crop mark | geometry 60 %, zoom 40 % | "Cropped" | none | tile mark only |
| **Rotate / place** | the preview picture rotates or glides from old to new transform | `Motion.snappy()` | "Rotated 90°" · "Repositioned" | none | tile mark only |
| **Reframe** | the preview shows the wide source with the 9:16 window following the subject: the keyframe path plays at 4×, at most 800 ms, then the window fills the frame; on the tile, keyframe diamonds pop in a wave | path 70 %, fill 30 % | "Reframed to 9:16" | `Confirm` at the end | diamonds and counter |
| **Keyframes** | 6 dp accent diamonds pop onto the tile at their times, staggered; shown during the replay (the timeline has no keyframe markers yet) | bouncy, wave | "Keyframes on 2 clips" | none | counter |
| **Media replaced** | Reverse: the tile's filmstrip slides through itself right to left. Mirror: the tile flips like a card (rotation Y 0 → 180, new frames on the back). Slow motion: duration grows plus the stretched chevrons. Clean sound: the level bar smooths from jagged to flat | 100 % | "Reversed" · "Mirrored" · "Slow motion 2×" · "Sound cleaned" | none | counter |
| **Overlay** | the lane item grows from its start; on the preview (if visible at the playhead) the picture pops in at its place (0.6 → 1, bouncy) | geometry + bouncy | "Overlay added" | none | lane only |
| **Text added** | the lane item grows from its start; on the preview (if visible) the text types in, 30 ms per character, at most 400 ms, behind the ghost caret (§3.3) | geometry + type | "Text added" | none | lane only |
| **Text edited** | the lane label rolls up from old to new string; the preview text crossfades | 220 ms | "Text edited" | none | lane only |
| **Text timed / placed / styled** | lane item edges tween; preview text glides; style crossfades | geometry | "Text moved" · "Text restyled" | none | lane only |
| **Captions added** | the captions lane opens (height 0 → 48 dp); caption pills pop in left to right in one wave; the line under the playhead types in word by word on the preview | lane 220 ms, wave | "Captions added · 86 lines" | `Confirm` at the end | counter |
| **Captions restyled** | the preview caption crossfades to the new style; lane pills pulse once | 220 ms | "Captions restyled" | none | — |
| **Music added** | the **Add music** pill stretches into the music bar (shared element), filling with the music colour from left to right | geometry | "Music added" | none | lane only |
| **Music volume / replaced** | level bar on the bar; replaced = the label rolls | 220 ms | "Music 40 %" · "Music replaced" | none | lane only |
| **Format** | the preview frame morphs its aspect from old to new, the picture refitting live; the chip draws the two ratio shapes | `Motion.snappy()` 300 ms | "Format 1:1" | `Confirm` | always visible |
| **Renamed** | the title crossfades in the top bar | 220 ms | "Renamed" | none | — |
| **Other** | the item's tile or lane item pulses the accent border once | 300 ms | "Other changes" | none | counter |

**Haptics** (STYLE: on snaps, never on taps): at most **3 per replay**, only for cuts landing and a tool's end
(`SegmentTick`, `Confirm` from Compose 1.9), never during a wave, never while the user is touching the screen,
none at all when the replay was started from the chat's Replay.

### 3.3 The ghost agent

A small "agent touch" shows *where* the agent acted, when knowing where is the point: a 20 dp accent ring with a
30 % fill and a soft glow, entering at scale 0.6 → 1 (120 ms), travelling on a gentle arc (240 ms, ease in-out),
pressing (scale 0.85 → 1, 90 ms) as its beat starts, then fading.

Used only when its group has **one** item and the turn has **at most 2** groups:

- Split: it slides to the cut point and the blade line draws from it.
- Single move: it presses the tile, which lifts and travels with it.
- Single delete: it presses the tile, which shrinks.
- Text added: it becomes the caret that types the text on the preview.

Never for bulk changes: there a wave says more than a finger. The planner drops it first when over budget.

### 3.4 The camera and what is off screen

The timeline's playhead is fixed in the middle and scrolling moves the playhead (`Timeline.kt`). A replay must
not move the playhead or the preview's frame, so the replay has its **own view offset and zoom**:

1. Union of every affected time range (old and new positions). If it is on screen, no camera phase.
2. Otherwise one 280 ms move (geometry easing) to frame it with 10 % margins, zooming out if needed, down to the
   timeline's minimum zoom (12 dp per second). The playhead line moves with the content meanwhile.
3. If the range is still wider than the screen at minimum zoom, the camera frames the first affected change; at
   each screen edge with changes beyond it, a pill with a chevron and a count ("‹ 8", "21 ›") pulses once.
4. At the end the view eases back to the playhead (280 ms) unless the user touched; the chip's **Show** button
   (§3.6) jumps there instead.

**The playhead stays on the same picture.** After the replay the playhead keeps the same clip and offset if that
clip survives, else the start of the next surviving clip, clamped to the new length. The frame you were looking
at does not jump because an earlier clip was cut.

**Lanes**: a lane that appears opens from 0 to 48 dp (220 ms, the timeline's existing height animation) before
its items arrive; one that empties closes after them.

**Preview**: the player gets the new project at the end of the replay (or at skip), so it does not rebuild its
playlist mid-animation. Changes visible at the playhead (look, crop, rotate, reframe, text, overlay, format) play
on the preview during their beat; the others play on the tiles only. The preview never seeks for a replay.

### 3.5 The chip

One chip line between preview and timeline, centred, in the existing `Banner` style: icon of the kind (our own
icons), the label, the counter. Each beat's chip replaces the last with a 150 ms vertical roll. At the end it
becomes the summary: "Agent · Shortened 12 clips · Cut 14 s of silence", with **Undo** and **Show**, for 4 s. It
replaces the current "Updated by another editor" banner for agent turns.

### 3.6 The chat line

Each agent turn in the chat ends with a change card: one line per group (icon, label), and **Replay** and **Undo
turn**. A turn that stopped early says so: "Stopped after 3 of 5 changes: <the server's message>".

---

## 4. Ordering and conflicts

### 4.1 One turn, one undo step

All revisions of a turn (same `turnId`, or one anonymous turn per §1.6) form one entry in the editor's history:
`History.record(before, coalesceKey = "agent:<turnId>")`. The top bar's **Undo** after a turn takes it all back.

If the user edited between two batches of the same turn, a plain snapshot undo would also wipe the user's edit.
So **Undo turn** (chip and chat) is a selective revert: `ProjectMerge.merge(base = afterTurn, mine = current,
theirs = beforeTurn)`, which puts back what the turn changed and keeps everything else. It records one history
step of its own, so Redo brings the turn back.

### 4.2 The user edits while the agent works

Local edits keep working at full speed; nothing waits for the agent. Polling no longer stops while local edits
are pending.

A save refused with a conflict (the agent wrote meanwhile) no longer adopts the server copy. Instead:
`ProjectMerge.merge(base = last revision both sides share, mine = local, theirs = server)`, per item and per field:

- a field changed on one side only → that side's value;
- the same field of the same item changed on both sides → **the user's value** (the user acts on what they see;
  the agent reads the timeline before each edit, per the MCP instructions) and the chip says "Kept your change";
- deleted on one side, edited on the other → the edit wins (the item stays);
- main-track order → the server's order, with the user's moves and inserts replayed onto it by neighbour.

This is the app's side of the merge; a late whole-project write by an agent is merged on the server
(docs/ARCHITECTURE.md, Editing). The merged project is saved on the server's revision; the agent's part of it replays as usual (diff from what is
displayed). `ProjectMerge` is pure and lives in `shared`, next to `ProjectDiff`.

### 4.3 Changes arriving mid-gesture

While a finger is down on the timeline or the preview (scrub, trim, drag, reorder, pinch), incoming batches are
**held**: the item under the finger never changes under it. At pointer up + 300 ms the held batches are merged with
the gesture's result (§4.2) and replayed as one. A gesture that starts during a replay skips it first (§2.4).

Selection follows the item: a deleted selected item clears the selection with its leaving animation; a split
keeps the selection on the first piece.

### 4.4 Open tool panels

A panel open on an item the agent changes shows the new values (sliders glide to them). Cancelling the panel must
restore **only that panel's fields on that item**, not the whole project as `closePanel(keep = false)` does today
(`EditorScreen.kt`), or it would wipe the agent's work. The panel keeps its start item, not the start project.

### 4.5 Failures

- A failed MCP call changes nothing (each call is atomic); the changes saved before it stay and replay; the chat
  line says where it stopped.
- A server tool run by the agent that fails → a danger chip with the server's message ("Captions failed: …"),
  no replay.
- Connection lost: nothing replays; when it comes back the diff runs from what is displayed to the latest,
  once.
- Revisions only move forward: a reply with a revision at or below the displayed one is ignored.
- New assets the agent made (a reversed copy) that are still processing show the usual processing state on the
  tile once it lands.

---

## 5. Tests a builder must write

Use the repo's existing tools: `shared` commonTest, Robolectric Compose tests with `EditorRobot`, `FakeServer`
and `rule.mainClock`, Roborazzi screenshots (`EditorScreenshotTest`). None of them may be skipped or loosened.

### 5.1 Diff (`shared` commonTest, `ProjectDiffTest`)

Each fixture is built **with the real operation** (`TimelineOps` or `applyTool` with a fake `ToolResult`), so the
test proves the diff recognises what the code actually produces:

- trim start, end, both; split; two splits of one clip; delete in the middle (no change reported for the clips
  after it); insert new media; duplicate; move one, swap two (one move), rotate three (fewest moves);
- speed, including the `setSpeed` clamp that lengthens `sourceOut` (one `SpeedChanged`, no `Trimmed`); volume;
  mute; transition added, changed, removed;
- filter, colour, fade, audio fade, unknown effect; crop; rotate; placement; blur fill; keyframes added, removed,
  moved;
- text added, removed, edited, timed, placed, styled; captions added, restyled, rippled by a cut (no caption
  change reported), replaced; music added, replaced, removed, volume; overlay added, timed, placed;
- format, fps, rename, track muted and hidden;
- every server tool through `applyTool`: reverse (and reverse twice = back to source), flip H, flip V, denoise,
  slow motion, freeze (`FreezeInserted`, not `Inserted` + `Split`), cut silences over three clips including one
  removed entirely, captions, reframe (one `Reframed`, not keyframes + placement).

Property tests (seeded, 500 random sequences of 1–20 operations from all of the above):

- `diff(a, b)` is empty exactly when `a` and `b` are equal but for revision and `updatedAt`;
- every change refers to ids present in `a` (removals) or `b` (the rest);
- every item that differs between `a` and `b` is named by at least one change.

Grouping: 47 trims by one tool → 1 group; 12 × speed 2× → "Speed 2× on 12 clips"; mixed speeds → "Speed changed on
12 clips"; hints tie a silence cut over nine clips into one group; beat order matches §1.7.

### 5.2 Budget (`ReplayPlannerTest`, pure)

For N = **1, 10, 100, 1000** changes, both all in one group and spread over 12 kinds and 3, 6 and 12 groups:

- total ≤ 1.0 s for one group, ≤ 1.8 s for ≤ 3 groups, ≤ 3.0 s always;
- ≤ 6 beats; ≤ 40 individually animated items per group; ≤ 1 camera move; ≤ 3 haptics;
- every element's last keyframe ends at or before the total, and every change is either animated or counted in a
  chip (the plan accounts for the whole diff);
- no element motion under 150 ms; the plan is deterministic (same input, same plan);
- the main track's interpolated widths sum, at every sampled time, to the interpolated total (no overlap, no
  hole);
- a ghost appears only for a single-item group in a turn of ≤ 2 groups, and is the first thing dropped over budget.

### 5.3 Behaviour (Compose, Robolectric)

With `FakeServer` writing an agent revision while the editor is open:

- the replay starts; the chip reads the group label; at the plan's end the timeline's semantics equal the new
  project;
- a tap on the timeline mid-replay: 150 ms later the end state is drawn and the tap hit-tested the new state;
- **Replay** from the chat card plays it again; with the project changed since, it ends on the current state;
- setting off (and animator scale 0): no replay frames, state immediate, chip still shown;
- a turn in three batches is one undo step; **Undo turn** with a user edit in between keeps the user's edit;
- a batch arriving during a trim drag changes nothing until pointer up, then merges and replays once;
- a conflicting save merges (user's same-field value kept, the agent's other changes kept);
- cancelling a Speed panel after the agent changed another clip keeps the agent's change;
- the playhead stays on the same picture after an earlier clip is deleted.

### 5.4 Screenshots (Roborazzi, clock paused)

Golden frames: split at 50 %; silence slivers at 40 % of the wave; captions wave at 50 %; filter wipe at 50 % on
a tile and on the preview; music pill turning into the bar at 50 %; format morph at 50 %; the end chip; an edge
indicator; the ghost at its press.

### 5.5 On the phone

Frame time on the test phone (Xperia XZ1 Compact) during a 1000-change replay: p95 under 16.7 ms. STYLE says
measure, don't guess; a builder reports the number in the PR.

---

## 6. Build plan

Each slice ships on its own and leaves the app better than before.

1. **Know what the agent did.** `ProjectDiff` + grouping + labels in `shared` with §5.1; the server change log and
   turn ids (§1.6); one undo step per turn; the end chip with Undo, no animation yet. Users already see
   "Agent · Shortened 12 clips · Undo" instead of "Updated by another editor".
2. **See it happen on the timeline.** `ReplayPlanner` with §5.2, the replay layer, duration-space main track, lanes,
   camera, edge indicators, skip, the **Show agent actions** setting; animations for trim, split, cut ranges,
   delete, insert, duplicate, freeze, move, speed, transitions, text, captions, music. Compose tests §5.3 for skip,
   setting and playhead.
3. **Edit alongside the agent.** `ProjectMerge` (conflicting saves, Undo turn), holding batches mid-gesture, the
   panel cancel fix, faster polling during a turn, the chat change card with Replay and Undo turn, failure lines.
4. **The premium layer.** Preview animations (filter wipe, crop, rotate, reframe path, format morph, text typing,
   overlay pop), media-replaced tile effects, the ghost agent, haptics, the screenshot set §5.4, the frame-time
   measurement on the phone.
