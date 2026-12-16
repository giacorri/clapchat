# UI round 1

Release `2026.12.16-c39230f` on the USB test phone (Sony Xperia XZ1 Compact, 720×1280, Android/LineageOS),
paired with the real server. One 7.4 s clip shot on the phone's camera, then: projects list, new project,
upload, editor, every clip and project tool, export to the gallery, settings, pairing, delete. Rules:
[STYLE.md](../STYLE.md), the maintainer's taste (skill `esperto-ui`), Apple HIG. Screens in [giro1/](giro1/).
Before/after mocks for findings 1-3 are outside the repo, in the maintainer's shared folder (`clapchat-ui/`).

## Top 5, in order of harm

### 1. Options you have not picked are invisible in every sheet
- **What you see.** In Transition, Crop, Adjust, Captions, Text, Silences and Export the unselected choices
  are bare words: "Crossfade Slide Zoom" reads as a line of text, and "Also cut "ehm" and "uh"" gives no hint
  that it is a toggle or whether it is on ([10](giro1/10-transition.webp), [14](giro1/14-silences.webp),
  [08](giro1/08-adjust.webp)).
- **Rule.** The unselected chip fill equals the sheet colour: contrast 1.0:1. Taste §3 (a toggle never told
  by colour alone); HIG: never convey state by colour only.
- **Fix.** `Components.kt:120`: unselected fill from `Palette.surfaceRaised` (the sheet colour, `Sheets.kt:71`)
  to a new control token, e.g. `#313B4E` (add it to `Palette` and `docs/STYLE.md`). Selected = filled + a
  check icon. A real switch for on/off options ("Also cut…", Bold, Outline, Box).

### 2. Tool sheets hide what you are editing
- **What you see.** Every sheet darkens the preview by 50% and covers the timeline. You pick a filter,
  brightness or crop on a dimmed picture ([08](giro1/08-adjust.webp), [09](giro1/09-crop.webp)). Crop is four
  sides behind one slider ("Left", then "Top"…), on two rows of identical chips that mean different things
  (ratio and side); "Blurred back…" is cut off; "Upside down" is the only button without an icon.
- **Rule.** Taste §1 (direct manipulation before dialogs, as simple as a good mobile editor); STYLE.md Interaction; HIG sheets
  (photo/video editing is a full-screen task).
- **Fix.** `Sheets.kt:71`: tool sheets without scrim, as a panel that replaces the timeline and tool bar
  under a live preview, with ✕ (cancel) and ✓ (done). Filters as real frame thumbnails
  (`ToolSheets.kt:92-96`). Crop with handles on the picture instead of the four sliders
  (`ToolSheets.kt:137-148`); ratios drawn as shapes like the Format sheet (`Sheets.kt:220`), which already works.

### 3. The preview gets 13% of the screen while a band of empty lanes stays reserved
- **What you see.** The preview is 258×457 px of a 720×1280 screen; below the clips about 130 dp stay
  empty and unlabelled, always ([03](giro1/03-editor.webp), [04](giro1/04-clip-tools.webp)).
- **Rule.** STYLE.md ("preview on top, timeline below"); HIG layout (content first, no dead space).
- **Fix.** `Timeline.kt:115-123` sizes the timeline for all four secondary lanes; size it for the lanes that
  have items, and show one labelled "Add music" row instead of empty bands. The freed height goes to the
  preview (`EditorScreen.kt:214`): in the mock, 43% taller and twice the area.

### 4. Rotating the phone or changing the text size throws you out of the editor
- **What you see.** In the editor, turn the phone (or change the system font size): the app restarts on the
  projects list, with a false "Offline" for a moment ([24](giro1/24-after-rotation.webp)). Verified twice
  (rotation and 130% text).
- **Rule.** Taste §1 (honest, fluid); HIG (support rotation and text size changes).
- **Fix.** `App.kt:43` keeps the current screen in `remember`; use `rememberSaveable` with a saver that stores
  the project id, so the editor reopens on the same project after the activity is recreated.

### 5. Dead ends and a one-tap destructive action
- **What you see.** Settings → "Pair again" opens the pairing screen with no way back: system back closes the
  app ([23](giro1/23-pair-again.webp)). "Forget this server" unpairs at once, no confirm and no undo, and the
  token is gone (screen 22, not published: it shows home addresses). The "Agent" tool in the main bar opens a page of prose and a
  disabled field saying "coming in 0.2" in version 0.2 ([16](giro1/16-agent.webp)).
- **Rule.** Taste §1 (every destructive action can be undone); HIG (every screen has a way back; alerts only
  for real, irreversible loss).
- **Fix.** `App.kt:55`: allow back from Pairing when already paired (and a Back button on that screen).
  `PairingScreen.kt:165`: confirm, or keep the old settings for an undo banner like project delete.
  Hide the Agent tool until the chat works, or make the sheet one line with the MCP address
  (`EditorScreen.kt:323`, `strings.xml:97-99`).

## Seen (in order of harm)

1. **One shape, two meanings.** Transition and Keyframe are both diamonds (`Icons.kt:44`, `Icons.kt:58`);
   Reverse is almost Undo (`Icons.kt:59` vs `:34`). On the timeline the transition dot is drawn before the
   next clip, which covers its right half: it reads as a "<" back arrow ([26](giro1/26-playing.webp);
   `Timeline.kt:352`, draw the dots after all clips).
2. **Small targets.** Trim handles are hit on 22 dp, transition dots on 25×28 dp, secondary lanes are 26 dp
   tall (`Timeline.kt:116`, `:119`, `:167-170`); the minimum is 48 dp. Grow the hit areas, not the drawing.
3. **No visible way back from clip tools.** With a clip selected, 13 tools in one scrolling row and nothing
   that returns to Add/Text/Music; only tapping empty timeline does ([04](giro1/04-clip-tools.webp),
   [05](giro1/05-clip-tools-end.webp)). A leading back chevron in the row (`EditorScreen.kt:269`).
4. **Export progress goes backwards.** The ring runs to ~100% for rendering, then restarts at 0% for saving
   (69% → 19% in [19](giro1/19-export-render.webp)/[20](giro1/20-export-download.webp)); one ring for both
   phases (`Sheets.kt:255-260`). No Cancel while exporting. "1080p MP4" in the text whatever preset is picked
   (`strings.xml:87`). The selected preset chip and the Export button are both accent-filled
   ([18](giro1/18-export.webp)).
5. **Upload shows "0%"/"49%" on a dark empty block**, without the thumbnail that is already on the phone
   ([02](giro1/02-upload.webp); `Timeline.kt:466-478`).
6. **Slow-mo offers two identical accent buttons** (one prominent action per view) plus a sentence of
   explanation ([11](giro1/11-slowmo.webp); `ToolSheets.kt:237`). Silences, Captions and Export also open
   with a sentence: move it behind an info icon.
7. **Save state is two words, "Home Saved"** (server name + state) under the title; a cloud icon with a
   check / arrows / slash says it by shape (`EditorScreen.kt:194-204`).
8. **Settings reads as a page of text in bordered cards**; footer `A · B · C` (taste §3). Borders are
   1.3-1.4:1 on the background (`PairingScreen.kt:175`, `Components.kt:84`).
9. **Projects**: cards are 4:5 crops of 9:16 projects (`ProjectsScreen.kt:183`); delete only by long-press,
   then a dialog that says "you can undo" followed by an undo banner — one of the two is enough
   ([25](giro1/25-delete-dialog.webp)); no rename.
10. **Text sheet**: "AA" for uppercase is cryptic ([12](giro1/12-text-sheet.webp); `ToolSheets.kt:253`).
11. **Music** opens the generic Files picker ("Recent, No items") instead of an audio list
    ([17](giro1/17-music-picker.webp)).
12. **Captions** did not appear in the tool bar on this server today (tools show only when the server can
    run them, `EditorScreen.kt:320`); a missing tool gives no hint why.

## What already works
- 60 fps holds on this 2017 phone: scrubbing 236 frames, 0 janky, p99 10 ms; playback 495 frames, 1 janky,
  p99 14 ms (`dumpsys gfxinfo`).
- Export shows real numbers (frame 148 of 222, seconds left) and ends with a drawn check and "Open".
- The Format sheet (shapes, not words) and the pairing screen are the model for the rest.
- Undo is one tap away in the editor (enabled right after a split), and deleting a project offers Undo.
