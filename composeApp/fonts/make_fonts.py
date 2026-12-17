"""Builds the text fonts shipped in the app from the Google Fonts repository.

Each family is one OpenChatCut can render (its Google Fonts catalog), so the phone preview and the
export use the same face. Variable fonts are cut to static Regular (400) and Bold (700); every file is
subset to Latin, Latin-1 and Latin Extended-A, which covers Italian and the other western languages.

    python make_fonts.py   # needs fonttools; writes composeResources/font and composeResources/files/font-licenses
"""
import io
import pathlib
import urllib.request

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

BASE = "https://raw.githubusercontent.com/google/fonts/main"
HERE = pathlib.Path(__file__).resolve().parent
RES = HERE.parent / "src/commonMain/composeResources"
OUT = RES / "font"
LICENSES = RES / "files/font-licenses"

# (resource name, repo dir, licence file, {weight: source file})
FAMILIES = [
    ("montserrat", "ofl/montserrat", "OFL.txt", {400: "Montserrat[wght].ttf", 700: "Montserrat[wght].ttf"}),
    ("dm_sans", "ofl/dmsans", "OFL.txt", {400: "DMSans[opsz,wght].ttf", 700: "DMSans[opsz,wght].ttf"}),
    ("anton", "ofl/anton", "OFL.txt", {400: "Anton-Regular.ttf"}),
    ("oswald", "ofl/oswald", "OFL.txt", {400: "Oswald[wght].ttf", 700: "Oswald[wght].ttf"}),
    ("barlow_condensed", "ofl/barlowcondensed", "OFL.txt", {400: "BarlowCondensed-Regular.ttf", 700: "BarlowCondensed-Bold.ttf"}),
    ("archivo_black", "ofl/archivoblack", "OFL.txt", {400: "ArchivoBlack-Regular.ttf"}),
    ("bowlby_one", "ofl/bowlbyone", "OFL.txt", {400: "BowlbyOne-Regular.ttf"}),
    ("unbounded", "ofl/unbounded", "OFL.txt", {400: "Unbounded[wght].ttf", 700: "Unbounded[wght].ttf"}),
    ("bangers", "ofl/bangers", "OFL.txt", {400: "Bangers-Regular.ttf"}),
    ("fredoka", "ofl/fredoka", "OFL.txt", {400: "Fredoka[wdth,wght].ttf", 700: "Fredoka[wdth,wght].ttf"}),
    ("nunito", "ofl/nunito", "OFL.txt", {400: "Nunito[wght].ttf", 700: "Nunito[wght].ttf"}),
    ("caveat", "ofl/caveat", "OFL.txt", {400: "Caveat[wght].ttf", 700: "Caveat[wght].ttf"}),
    ("dancing_script", "ofl/dancingscript", "OFL.txt", {400: "DancingScript[wght].ttf", 700: "DancingScript[wght].ttf"}),
    ("pinyon_script", "ofl/pinyonscript", "OFL.txt", {400: "PinyonScript-Regular.ttf"}),
    ("playfair_display", "ofl/playfairdisplay", "OFL.txt", {400: "PlayfairDisplay[wght].ttf", 700: "PlayfairDisplay[wght].ttf"}),
    ("libre_baskerville", "ofl/librebaskerville", "OFL.txt", {400: "LibreBaskerville[wght].ttf", 700: "LibreBaskerville[wght].ttf"}),
    ("space_mono", "ofl/spacemono", "OFL.txt", {400: "SpaceMono-Regular.ttf", 700: "SpaceMono-Bold.ttf"}),
    ("special_elite", "apache/specialelite", "LICENSE.txt", {400: "SpecialElite-Regular.ttf"}),
    ("vt323", "ofl/vt323", "OFL.txt", {400: "VT323-Regular.ttf"}),
]

# Google Fonts' "latin" range plus Latin Extended-A.
UNICODES = "U+0000-00FF,U+0100-017F,U+0131,U+0152-0153,U+02BB-02BC,U+02C6,U+02DA,U+02DC,U+2000-206F,U+2074,U+20AC,U+2122,U+2191,U+2193,U+2212,U+2215,U+FEFF,U+FFFD"


def fetch(url: str) -> bytes:
    with urllib.request.urlopen(url) as r:
        return r.read()


def build(src: bytes, weight: int, dest: pathlib.Path) -> None:
    font = TTFont(io.BytesIO(src))
    if "fvar" in font:
        axes = {a.axisTag: a for a in font["fvar"].axes}
        pin = {"wght": max(axes["wght"].minValue, min(axes["wght"].maxValue, weight))}
        for tag, a in axes.items():
            if tag != "wght":
                pin[tag] = a.defaultValue
        font = instancer.instantiateVariableFont(font, pin, updateFontNames=False)
    opts = subset.Options()
    opts.layout_features = ["kern", "liga", "calt", "clig", "ccmp", "locl", "mark", "mkmk"]
    opts.name_IDs = ["*"]
    opts.notdef_outline = True
    opts.hinting = False
    sub = subset.Subsetter(opts)
    sub.populate(unicodes=subset.parse_unicodes(UNICODES))
    sub.subset(font)
    font.save(dest)


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    LICENSES.mkdir(parents=True, exist_ok=True)
    cache: dict[str, bytes] = {}
    for name, repo, licence, weights in FAMILIES:
        (LICENSES / f"{name}.txt").write_bytes(fetch(f"{BASE}/{repo}/{licence}"))
        for weight, file in weights.items():
            url = f"{BASE}/{repo}/{urllib.request.quote(file)}"
            src = cache.get(url) or cache.setdefault(url, fetch(url))
            suffix = "regular" if weight == 400 else "bold"
            build(src, weight, OUT / f"{name}_{suffix}.ttf")
            print(f"{name}_{suffix}.ttf", (OUT / f"{name}_{suffix}.ttf").stat().st_size)


if __name__ == "__main__":
    main()
