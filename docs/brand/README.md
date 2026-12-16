# Brand

The Clapchat icon: a speech bubble under a tilted clapper bar, with a bow tie cut out of the bubble.
Chat plus video editing in one mark; the orange bar is the nod to OpenChatCut.

| File | What it is |
|---|---|
| `clapchat-icon.svg` | Master: the full icon on its rounded black tile, 1024 units |
| `clapchat-icon-512.png` | The master as a 512 px PNG (transparent outside the tile) |
| `adaptive-foreground.svg` | Android adaptive layer, 108 dp canvas, mark inside the 66 dp safe circle |
| `adaptive-background.svg` | Android adaptive layer: plain black |
| `monochrome.svg` | Android 13+ themed-icon layer: one colour, the bow tie is a hole |
| `make_icon.py` | The single source of the geometry; writes every file above and the app's copies |

Colours: tile `#000000`, bubble `#FFFFFF`, bar `#DC7036`.

## Changing the icon

Edit the constants at the top of `make_icon.py`, never the generated files, then run:

```sh
python3 docs/brand/make_icon.py   # needs Pillow for the PNG
```

It rewrites, besides the files here, the launcher layers in `composeApp/src/androidMain/res/drawable/`
(`ic_launcher_foreground`, `ic_launcher_background`, `ic_launcher_monochrome`) and the in-app logo
`composeApp/src/commonMain/composeResources/drawable/clapchat_logo.xml`. The splash screen uses the launcher
icon. `--compare <png>` prints how many pixels agree with a reference render of the approved design.

There are no density-specific launcher PNGs: the app's minimum Android version (8.0, API 26) always uses
the adaptive icon.
