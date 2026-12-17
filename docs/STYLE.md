# Style guide (draft v0 — the maintainer will refine it)

The app should feel like the maintainer's other apps: simple enough to use without a manual, pleasant to
look at, honest about what it shows, light on the device.

## Look
- **Dark by default.** Near-black background (`#0b0e14`), raised surfaces a step lighter, thin borders
  (`#252d3b`), text `#dce6ef`, secondary text `#93a1b2`, one accent (`#4fc3f7`, text on accent `#04121b`).
  Semantic colours only for meaning: success `#4caf50`, warning amber, danger `#ff4d4d`.
- **Choices look like controls.** An option you can pick but have not is filled with the control colour
  (`#313b4e`), never the sheet's own colour: it must read as a button, not as text. A picked option is
  accent-filled **and** carries a check; an on/off option is a real switch. State is never told by colour alone.
- **Show, don't name.** Filters are the clip's own frame with the look applied; crop ratios are drawn shapes;
  crop is handles on the picture, not sliders.
- **Our own icons**: vector, one stroke weight, rounded caps. Never emoji, never a third-party icon set mixed in.
  Every control has icon **and** label; on a picked chip the check takes the icon's place.
- **One typeface** for the app itself, two weights; numbers tabular in timecodes. Texts in the video have
  their own fonts (below).
- **"Half cute"**: simple shapes, full colours, soft rounded corners, small touches of life (a clip that
  bounces into place, a check that draws itself) — never decoration without a meaning.

## Fonts for texts in the video
- **A curated set, not a catalogue**: the families in `TextFonts` (`shared/.../model/TextLook.kt`), one or two
  of each kind a short video needs: clean sans, condensed and heavy display, comic, rounded, handwritten,
  script, serif, mono and retro. Each covers Italian and the other western accents.
- **Only fonts the export can draw.** Every family is in OpenChatCut's Google Fonts catalog, so the phone and
  the video use the same face; an unknown family falls back to the default (Montserrat) on both sides.
- **Shipped in the app**, subset to Latin and Latin Extended-A, regular and bold only:
  `composeApp/src/commonMain/composeResources/font`, made by `composeApp/fonts/make_fonts.py`. Licences
  (OFL, Apache for Special Elite) travel with them in `composeResources/files/font-licenses`. About 0.9 MB of APK.
- **Shown, not named**: the picker writes each name in its own face; a style is its name drawn in that style.
- **One look, two renderers**: outline, shadow, box padding and corners, wrap width and line height are
  fractions of the font size in `TextMetrics`; the preview (`StyledText`) and the export mapping
  (`OccMapping.textProps`) both read them. Change a look there, never in one renderer.
- **Readable by default**: a colour picked for the letters, the outline or the box keeps a WCAG contrast of
  at least 3 with the other two (`TextColors.pick`); the text without a box keeps a soft shadow.

## Motion
- Everything moves smoothly at 60 fps; nothing jumps. Springs for drag, reorder and trim; shared-element
  transitions between screens; durations short (150–300 ms) and consistent.
- Motion explains: it shows where a thing came from and where it went. No motion that delays the user.
- Haptics on snaps (playhead, clip edges, split), never on plain taps.
- **Measured, not assumed**: every new screen or gesture is checked on the real test phone (frame stats from
  `dumpsys gfxinfo`), with no more slow frames than the editor shows without it.

## Interaction
- **As simple as a good mobile editor**: the editor is one screen — preview on top, timeline below, a tool bar for the selected
  clip. The common action is one tap away; rare ones live in a sheet.
- Direct manipulation first (drag, pinch to zoom the timeline, handles to trim); dialogs only to confirm
  something destructive, and every destructive action can be undone.
- Always show state: upload, proxy, export progress with real numbers and time left; offline and server
  errors in plain words with what to do next.

## Words
- English first, translations as resources. Short labels, verbs for actions ("Split", "Export"), sentence
  case, no jargon unless it is the name of the thing. Messages say what happened and what to do.

## Engineering taste
- Light on the phone: the server does the heavy work; measure frame time and memory, don't guess.
- Configurable, nothing personal hardcoded; sensible defaults.
- Small, clean commits; one concern per change; tests that prove behaviour, never fake green.
