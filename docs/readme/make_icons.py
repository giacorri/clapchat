#!/usr/bin/env python3
"""Writes the README card icons, light and dark, from the app's own icon set (Icons.kt is the source)."""
import re
from pathlib import Path

HERE = Path(__file__).parent
ICONS_KT = HERE.parents[1] / "composeApp/src/commonMain/kotlin/app/clapchat/app/ui/Icons.kt"
CARDS = ["split", "captions", "server", "chat"]
# Same accents as make_flow.py: the app's accent on dark, a deeper shade that holds contrast on white.
COLORS = {"light": "#0a8fc7", "dark": "#4fc3f7"}


def paths(name):
    m = re.search(r'icon\("%s",(.*?)\)\n' % re.escape(name), ICONS_KT.read_text(), re.S)
    if not m:
        raise SystemExit(f"icon {name!r} not found in {ICONS_KT}")
    return re.findall(r'"([^"]*)"', m.group(1))


def svg(name, color):
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 24 24">']
    for d in paths(name):
        if d.startswith("F"):
            out.append(f'<path d="{d[1:]}" fill="{color}"/>')
        else:
            out.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="2" '
                       'stroke-linecap="round" stroke-linejoin="round"/>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    for name in CARDS:
        for theme, color in COLORS.items():
            (HERE / f"icon-{name}-{theme}.svg").write_text(svg(name, color))
