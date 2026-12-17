#!/usr/bin/env python3
"""Draws Clapchat's built-in sticker set and writes it to server/src/main/resources/stickers/.

Every sticker is original art written here as SVG, dedicated to the public domain under CC0 1.0 by the
Clapchat contributors. Label letters are glyph outlines of the OFL fonts shipped in composeApp, so the
SVG needs no system font. The output is byte-identical on every run.

Run it from anywhere (libcairo must be installed):

    python3 -m venv /tmp/stickers-venv          # or: uv venv /tmp/stickers-venv
    /tmp/stickers-venv/bin/pip install cairosvg fonttools
    /tmp/stickers-venv/bin/python server/stickers/make_stickers.py [--sheet contact-sheet.png]

cairosvg brings Pillow, which trims, outlines, scales and writes the PNGs.
"""
import argparse
import io
import json
import math
import random
import shutil
from pathlib import Path

import cairosvg
from fontTools.pens.boundsPen import BoundsPen
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from PIL import Image, ImageChops, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
FONT_DIR = ROOT / "composeApp/src/commonMain/composeResources/font"
OUT = ROOT / "server/src/main/resources/stickers"

MAX_SIDE = 512
THUMB_SIDE = 160
PAD = 12
RENDER = 2            # art is drawn on a 512 grid and rendered at 1024 before scaling down
DIE_CUT = 40          # white sticker edge, in render pixels (about 4% of the final size)

INK = "#24182b"       # every art line
INKW = 13             # visible width of an art line, in grid units
WHITE = "#ffffff"
FACE = "#ffc53d"
FACE_SHADE = "#f59a23"
FACE_LINE = "#9c4a12"
FEATURE = "#4a2210"
TEAR = "#5cc8ff"
TONGUE = "#ff6b81"
RED = "#ff3b5c"
RED_SHADE = "#d81f45"
ORANGE = "#ff7a1a"
YELLOW = "#ffd43b"
GREEN = "#2fd27a"
BLUE = "#3d8bff"
CYAN = "#4fc3f7"
PURPLE = "#8c5cff"
PINK = "#ff4fa3"

_clip = [0]


def clip_id():
    _clip[0] += 1
    return f"c{_clip[0]}"


def svg(body, w=512, h=512):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">'
            f'{body}</svg>')


def fill(tag, geom, color, line=INK, w=INKW):
    """A filled shape with a centred line on top (layered drawing: later shapes cover earlier lines)."""
    return (f'<{tag} {geom} fill="{color}" stroke="{line}" stroke-width="{w}" '
            f'stroke-linejoin="round" stroke-linecap="round"/>')


def merged(parts, line=INK, w=INKW):
    """Parts drawn as one silhouette: all outlines first, then all colours, so inner seams vanish.

    Each part is (tag, geom, colour) for a fill or (tag, geom, colour, width) for a stroke.
    """
    under, over = [], []
    for p in parts:
        tag, geom, color = p[:3]
        if len(p) == 3:
            under.append(f'<{tag} {geom} fill="{line}" stroke="{line}" stroke-width="{2 * w}" stroke-linejoin="round"/>')
            over.append(f'<{tag} {geom} fill="{color}"/>')
        else:
            sw = p[3]
            cap = 'stroke-linecap="round" stroke-linejoin="round"'
            under.append(f'<{tag} {geom} fill="none" stroke="{line}" stroke-width="{sw + 2 * w}" {cap}/>')
            over.append(f'<{tag} {geom} fill="none" stroke="{color}" stroke-width="{sw}" {cap}/>')
    return "".join(under + over)


def shaded(tag, geom, color, shade, dx=0, dy=-26, line=INK, w=INKW):
    """A fill with one soft lower shade: the shape in the shade colour, the shape nudged up in the main colour."""
    cid = clip_id()
    return (f'<clipPath id="{cid}"><{tag} {geom}/></clipPath>'
            f'<g clip-path="url(#{cid})"><{tag} {geom} fill="{shade}"/>'
            f'<g transform="translate({dx},{dy})"><{tag} {geom} fill="{color}"/></g></g>'
            f'<{tag} {geom} fill="none" stroke="{line}" stroke-width="{w}" stroke-linejoin="round"/>')


def glint(x, y, rx=34, ry=18, rot=-35):
    return f'<ellipse cx="{x}" cy="{y}" rx="{rx}" ry="{ry}" transform="rotate({rot} {x} {y})" fill="#ffffff" opacity="0.55"/>'


def line(d, color=FEATURE, w=20):
    return f'<path d="{d}" fill="none" stroke="{color}" stroke-width="{w}" stroke-linecap="round" stroke-linejoin="round"/>'


def heart_d(cx, cy, s):
    pts = [(0, 0.9), (-0.2, 0.75), (-1, 0.25), (-1, -0.28), (-1, -0.72), (-0.62, -0.98), (-0.3, -0.98),
           (-0.12, -0.98), (0, -0.85), (0, -0.66), (0, -0.85), (0.12, -0.98), (0.3, -0.98), (0.62, -0.98),
           (1, -0.72), (1, -0.28), (1, 0.25), (0.2, 0.75), (0, 0.9)]
    p = [(cx + x * s, cy + y * s) for x, y in pts]
    d = f"M{p[0][0]:.1f} {p[0][1]:.1f}"
    for i in range(1, len(p), 3):
        d += " C" + " ".join(f"{x:.1f} {y:.1f}" for x, y in p[i:i + 3])
    return d + "Z"


def star_d(cx, cy, r_out, r_in, n=5, rot=-90):
    pts = []
    for i in range(2 * n):
        r = r_out if i % 2 == 0 else r_in
        a = math.radians(rot + i * 180 / n)
        pts.append(f"{cx + r * math.cos(a):.1f} {cy + r * math.sin(a):.1f}")
    return "M" + " L".join(pts) + "Z"


def sparkle_d(cx, cy, r, k=0.16):
    q = r * k
    return (f"M{cx} {cy - r} Q{cx + q} {cy - q} {cx + r} {cy} Q{cx + q} {cy + q} {cx} {cy + r} "
            f"Q{cx - q} {cy + q} {cx - r} {cy} Q{cx - q} {cy - q} {cx} {cy - r}Z")


# ---------------------------------------------------------------- letters

_fonts = {}
USED_FONTS = {}


def text_d(font_file, text, size, spacing=0.0):
    """Outline of `text` as an SVG path, origin at the left end of the baseline; returns (d, bbox)."""
    if font_file not in _fonts:
        _fonts[font_file] = TTFont(FONT_DIR / font_file)
    font = _fonts[font_file]
    USED_FONTS[font_file] = font["name"].getDebugName(16) or font["name"].getDebugName(1)
    glyphs = font.getGlyphSet()
    cmap = font.getBestCmap()
    scale = size / font["head"].unitsPerEm
    pen, bounds = SVGPathPen(glyphs), BoundsPen(glyphs)
    x = 0.0
    for ch in text:
        name = cmap[ord(ch)]
        t = (scale, 0, 0, -scale, x, 0)
        glyphs[name].draw(TransformPen(pen, t))
        glyphs[name].draw(TransformPen(bounds, t))
        x += glyphs[name].width * scale + spacing * size
    return pen.getCommands(), bounds.bounds


def placed_text(font_file, text, cx, cy, width=None, height=None, spacing=0.0):
    """Text path scaled to the given width or height and centred on (cx, cy)."""
    d, (x0, y0, x1, y1) = text_d(font_file, text, 100, spacing)
    k = min(width / (x1 - x0) if width else 1e9, height / (y1 - y0) if height else 1e9)
    tx, ty = cx - (x0 + x1) / 2 * k, cy - (y0 + y1) / 2 * k
    return f'd="{d}" transform="translate({tx:.2f} {ty:.2f}) scale({k:.4f})"', k


def letters(geom, color, k, offset=14):
    """Sticker letters: a dark extruded copy below, a dark line around, the colour on top."""
    w = 2 * INKW / k
    return (f'<g transform="translate(0 {offset})"><path {geom} fill="{INK}" stroke="{INK}" stroke-width="{w:.2f}" stroke-linejoin="round"/></g>'
            f'<path {geom} fill="{INK}" stroke="{INK}" stroke-width="{w:.2f}" stroke-linejoin="round"/>'
            f'<path {geom} fill="{color}"/>')


# ---------------------------------------------------------------- faces

def face(features, color=FACE, shade=FACE_SHADE, blush=True, shine=(170, 140)):
    base = shaded("circle", 'cx="256" cy="256" r="214"', color, shade, dy=-34, line=FACE_LINE, w=16)
    cheeks = "".join(f'<ellipse cx="{x}" cy="300" rx="38" ry="22" fill="#ff7a7a" opacity="0.55"/>' for x in (122, 390))
    return svg(base + (cheeks if blush else "") + glint(*shine, 42, 22) + features)


def eye(x, y, rx=22, ry=34):
    return f'<ellipse cx="{x}" cy="{y}" rx="{rx}" ry="{ry}" fill="{FEATURE}"/>' + \
        f'<circle cx="{x + rx * 0.3:.1f}" cy="{y - ry * 0.4:.1f}" r="{rx * 0.32:.1f}" fill="#ffffff"/>'


def tear_d(x, y, s, rot):
    return (f'd="M0 -46 C16 -20 30 -2 30 16 A30 30 0 0 1 -30 16 C-30 -2 -16 -20 0 -46Z" '
            f'transform="translate({x} {y}) rotate({rot}) scale({s})"')


def face_laugh():
    cid = clip_id()
    mouth = "M138 282 Q256 304 374 282 Q368 432 256 432 Q144 432 138 282Z"
    feats = (line("M148 186 L212 216 L148 246", w=22) + line("M364 186 L300 216 L364 246", w=22)
             + f'<clipPath id="{cid}"><path d="{mouth}"/></clipPath>'
             + f'<path d="{mouth}" fill="{FEATURE}"/>'
             + f'<g clip-path="url(#{cid})"><rect x="120" y="270" width="280" height="44" fill="#ffffff"/>'
             + f'<ellipse cx="256" cy="440" rx="92" ry="56" fill="{TONGUE}"/></g>'
             + f'<path d="{mouth}" fill="none" stroke="{FEATURE}" stroke-width="14" stroke-linejoin="round"/>'
             + fill("path", tear_d(78, 262, 1.25, -120), TEAR, FACE_LINE, 12)
             + fill("path", tear_d(434, 262, 1.25, 120), TEAR, FACE_LINE, 12))
    return face(feats)


def face_love():
    cid = clip_id()
    mouth = "M168 306 Q256 318 344 306 Q336 404 256 404 Q176 404 168 306Z"
    feats = (fill("path", f'd="{heart_d(170, 206, 70)}" transform="rotate(-10 170 206)"', RED, "#9e1030", 12)
             + fill("path", f'd="{heart_d(342, 206, 70)}" transform="rotate(10 342 206)"', RED, "#9e1030", 12)
             + glint(140, 178, 16, 9, -40) + glint(312, 178, 16, 9, -40)
             + f'<clipPath id="{cid}"><path d="{mouth}"/></clipPath><path d="{mouth}" fill="{FEATURE}"/>'
             + f'<g clip-path="url(#{cid})"><ellipse cx="256" cy="410" rx="66" ry="40" fill="{TONGUE}"/></g>'
             + f'<path d="{mouth}" fill="none" stroke="{FEATURE}" stroke-width="14" stroke-linejoin="round"/>')
    return face(feats)


def face_wow():
    feats = (line("M140 140 Q180 108 222 128", w=18) + line("M290 128 Q332 108 372 140", w=18)
             + eye(184, 214, 26, 40) + eye(328, 214, 26, 40)
             + f'<ellipse cx="256" cy="352" rx="50" ry="64" fill="{FEATURE}"/>'
             + f'<ellipse cx="256" cy="380" rx="30" ry="22" fill="{TONGUE}"/>')
    return face(feats)


def face_cool():
    glasses = ("M104 178 L408 178 Q412 178 410 186 L400 238 Q392 286 340 286 Q290 286 282 240 L276 214 "
               "Q256 202 236 214 L230 240 Q222 286 172 286 Q120 286 112 238 L102 186 Q100 178 104 178Z")
    feats = (f'<path d="{glasses}" fill="{INK}" stroke="{INK}" stroke-width="10" stroke-linejoin="round"/>'
             + f'<path d="M138 206 L190 206 L160 262Z" fill="#5a4a66"/>'
             + f'<path d="M302 206 L354 206 L324 262Z" fill="#5a4a66"/>'
             + line("M184 352 Q262 400 338 334", w=22))
    return face(feats, blush=False)


def face_cry():
    feats = (line("M146 168 Q176 160 214 140", w=18) + line("M298 140 Q336 160 366 168", w=18)
             + line("M148 222 Q182 198 218 222", w=20) + line("M294 222 Q330 198 364 222", w=20)
             + f'<path d="M182 236 L176 420" fill="none" stroke="{FACE_LINE}" stroke-width="54" stroke-linecap="round"/>'
             + f'<path d="M182 236 L176 420" fill="none" stroke="{TEAR}" stroke-width="30" stroke-linecap="round"/>'
             + f'<path d="M330 236 L336 420" fill="none" stroke="{FACE_LINE}" stroke-width="54" stroke-linecap="round"/>'
             + f'<path d="M330 236 L336 420" fill="none" stroke="{TEAR}" stroke-width="30" stroke-linecap="round"/>'
             + f'<path d="M206 392 Q256 316 306 392 Q256 374 206 392Z" fill="{FEATURE}" stroke="{FEATURE}" stroke-width="14" stroke-linejoin="round"/>')
    return face(feats, blush=False)


def face_angry():
    feats = (line("M138 168 L226 206", w=26) + line("M374 168 L286 206", w=26)
             + eye(190, 240, 20, 26) + eye(322, 240, 20, 26)
             + f'<rect x="176" y="318" width="160" height="64" rx="30" fill="#ffffff" stroke="{FEATURE}" stroke-width="14"/>'
             + line("M184 350 L328 350", w=8) + line("M216 322 L216 378", w=8)
             + line("M256 322 L256 378", w=8) + line("M296 322 L296 378", w=8))
    return face(feats, color="#ff8a3d", shade="#e8532a", blush=False)


def face_wink():
    feats = (line("M148 214 Q184 186 220 214", w=22) + eye(330, 206, 24, 36)
             + fill("path", 'd="M262 340 L318 340 L318 388 Q318 418 290 418 Q262 418 262 388Z"', TONGUE, FEATURE, 12)
             + line("M300 354 L300 392", color="#d94060", w=8)
             + line("M162 318 Q256 392 352 316", w=22))
    return face(feats)


def face_think():
    hand = (fill("rect", 'x="196" y="300" width="48" height="128" rx="24" transform="rotate(28 220 364)"', FACE, FACE_LINE, 16)
            + fill("rect", 'x="112" y="372" width="140" height="108" rx="46" transform="rotate(-14 182 426)"', FACE, FACE_LINE, 16)
            + line("M150 412 L214 398 M156 446 L220 432", color=FACE_LINE, w=12))
    feats = (line("M164 162 L226 156", w=18) + line("M294 150 Q330 116 372 138", w=18)
             + eye(196, 206, 20, 30) + eye(328, 214, 20, 30)
             + line("M216 344 Q262 330 316 300", w=20) + hand)
    return face(feats, shine=(330, 92))


# ---------------------------------------------------------------- reactions

def react_heart():
    return svg(shaded("path", f'd="{heart_d(256, 272, 228)}"', RED, RED_SHADE, dx=-10, dy=-30)
               + glint(150, 150, 44, 24, -40))


def react_sparkles():
    return svg(fill("path", f'd="{sparkle_d(206, 286, 180)}"', YELLOW)
               + fill("path", f'd="{sparkle_d(392, 124, 92)}"', YELLOW)
               + fill("path", f'd="{sparkle_d(394, 404, 64)}"', YELLOW)
               + glint(186, 230, 14, 30, 0))


def react_fire():
    outer = ("M256 488 C150 488 82 420 86 330 C90 262 136 222 150 160 C186 196 196 230 200 262 "
             "C226 196 222 120 282 30 C296 112 366 156 404 236 C432 296 432 372 400 424 C370 470 318 488 256 488Z")
    inner = ("M258 470 C204 470 170 432 174 384 C178 340 206 318 214 282 C238 304 244 324 248 344 "
             "C266 304 278 270 296 236 C326 290 348 334 342 386 C338 432 306 470 258 470Z")
    return svg(shaded("path", f'd="{outer}"', ORANGE, "#e8501a", dx=12, dy=-24)
               + f'<path d="{inner}" fill="{YELLOW}" stroke="{INK}" stroke-width="10" stroke-linejoin="round"/>')


def react_100():
    burst = star_d(256, 256, 236, 206, n=16, rot=-90)
    geom, k = placed_text("bowlby_one_regular.ttf", "100", 256, 236, width=300)
    return svg(f'<path d="{burst}" fill="{RED}" stroke="{INK}" stroke-width="{2 * INKW}" stroke-linejoin="round"/>'
               + f'<path d="{burst}" fill="{RED}" stroke="{RED}" stroke-width="2" stroke-linejoin="round"/>'
               + f'<g transform="rotate(-8 256 256)">{letters(geom, "#ffffff", k, offset=10)}'
               + merged([("path", 'd="M126 334 L386 334"', "#ffffff", 22), ("path", 'd="M150 374 L362 374"', "#ffffff", 22)])
               + '</g>')


def react_thumbs_up():
    fingers = "".join(fill("rect", f'x="278" y="{228 + i * 58}" width="140" height="62" rx="31"', FACE, FACE_LINE, 16)
                      for i in range(4))
    return svg(fill("rect", 'x="62" y="244" width="96" height="220" rx="20"', BLUE, INK, 16)
               + fill("rect", 'x="176" y="40" width="100" height="236" rx="50" transform="rotate(10 226 158)"', FACE, FACE_LINE, 16)
               + fill("rect", 'x="146" y="222" width="210" height="246" rx="44"', FACE, FACE_LINE, 16)
               + fingers + glint(212, 92, 12, 26, 10))


def react_star():
    rays = merged([("path", f'd="M{256 + 196 * math.cos(math.radians(a)):.0f} {268 + 196 * math.sin(math.radians(a)):.0f} '
                    f'L{256 + 236 * math.cos(math.radians(a)):.0f} {268 + 236 * math.sin(math.radians(a)):.0f}"', ORANGE, 22)
                   for a in (-54, -126, 18, 162)])
    star = star_d(256, 268, 176, 84)
    return svg(rays + shaded("path", f'd="{star}"', YELLOW, "#ffb020", dy=-22)
               + glint(206, 220, 18, 10, -30))


# ---------------------------------------------------------------- arrows

def head(tipx, tipy, angle, size=90):
    a = math.radians(angle)
    pts = [(tipx, tipy)]
    for s in (1, -1):
        b = a + math.pi + s * math.radians(34)
        pts.append((tipx + size * math.cos(b), tipy + size * math.sin(b)))
    return "M" + " L".join(f"{x:.1f} {y:.1f}" for x, y in [pts[1], pts[0], pts[2]])


def arrow_curved():
    return svg(merged([("path", 'd="M70 400 C90 230 220 130 400 130"', CYAN, 40),
                       ("path", f'd="{head(430, 130, 0, 110)}"', CYAN, 40)]))


def arrow_bold():
    d = "M40 200 L286 200 L286 110 L470 256 L286 402 L286 312 L40 312Z"
    return svg(f'<g transform="rotate(-18 256 256)">{shaded("path", f"""d="{d}" """, YELLOW, "#ffb020", dy=-30)}</g>')


def arrow_double():
    d = "M36 256 L170 138 L170 208 L342 208 L342 138 L476 256 L342 374 L342 304 L170 304 L170 374Z"
    return svg(f'<g transform="rotate(-10 256 256)">{shaded("path", f"""d="{d}" """, PINK, "#e0287f", dy=-26)}</g>')


def arrow_circle():
    d = "M110 330 C70 200 210 96 360 120 C470 140 486 300 380 380 C276 456 96 420 74 300 C62 228 120 160 214 138"
    return svg(merged([("path", f'd="{d}"', RED, 30)]))


def arrow_point():
    curled = "".join(fill("rect", f'x="250" y="{244 + i * 52}" width="112" height="56" rx="28"', FACE, FACE_LINE, 16)
                     for i in range(3))
    return svg(fill("rect", 'x="30" y="190" width="90" height="196" rx="18"', PURPLE, INK, 16)
               + fill("rect", 'x="104" y="170" width="200" height="236" rx="48"', FACE, FACE_LINE, 16)
               + curled
               + fill("rect", 'x="226" y="170" width="256" height="76" rx="38"', FACE, FACE_LINE, 16)
               + fill("rect", 'x="150" y="232" width="150" height="58" rx="29"', FACE, FACE_LINE, 16)
               + glint(420, 192, 20, 9, 0))


def arrow_swoosh():
    d = "M36 200 C120 80 330 60 330 190 C330 290 190 290 200 200 C212 100 400 120 422 384"
    return svg(merged([("path", f'd="{d}"', GREEN, 34),
                       ("path", f'd="{head(424, 400, 86, 100)}"', GREEN, 34)]))


# ---------------------------------------------------------------- shapes

def shape_ring():
    return svg(merged([("circle", 'cx="256" cy="256" r="210"', CYAN, 52)]))


def shape_square():
    return svg(merged([("rect", 'x="56" y="56" width="400" height="400" rx="72"', PINK, 52)]))


def shape_star():
    return svg(shaded("path", f'd="{star_d(256, 274, 240, 112)}"', PURPLE, "#6a3be0", dy=-28)
               + glint(196, 210, 20, 11, -30))


def shape_speech():
    d = ("M120 70 L392 70 Q470 70 470 148 L470 300 Q470 378 392 378 L230 378 L120 470 L140 378 L120 378 "
         "Q42 378 42 300 L42 148 Q42 70 120 70Z")
    return svg(shaded("path", f'd="{d}"', "#ffffff", "#e3e8f0", dy=-22))


def shape_thought():
    bumps = [(150, 170, 92), (256, 130, 104), (364, 168, 92), (402, 266, 82), (318, 324, 92), (196, 326, 92), (106, 262, 82)]
    parts = [("circle", f'cx="{x}" cy="{y}" r="{r}"', "#ffffff") for x, y, r in bumps]
    parts.append(("ellipse", 'cx="256" cy="240" rx="170" ry="110"', "#ffffff"))
    return svg(merged(parts)
               + fill("circle", 'cx="132" cy="420" r="34"', "#ffffff")
               + fill("circle", 'cx="74" cy="474" r="20"', "#ffffff"))


def shape_burst():
    rnd = random.Random(11)
    n = 12

    def jag(r_out, r_in):
        pts = []
        for i in range(2 * n):
            r = (r_out if i % 2 == 0 else r_in) * (1 + rnd.uniform(-0.08, 0.08))
            a = math.radians(-90 + i * 180 / n + rnd.uniform(-4, 4))
            pts.append(f"{256 + r * math.cos(a):.1f} {256 + r * math.sin(a):.1f}")
        return "M" + " L".join(pts) + "Z"

    return svg(fill("path", f'd="{jag(244, 160)}"', ORANGE)
               + fill("path", f'd="{jag(160, 104)}"', YELLOW, INK, 10))


# ---------------------------------------------------------------- frames (9:16, full bleed)

FW, FH = 576, 1024


def frame_polaroid():
    hole = "M40 40 L536 40 L536 840 L40 840Z"
    tape = '<rect x="218" y="-14" width="140" height="58" fill="#ffe27a" opacity="0.85" transform="rotate(-4 288 16)"/>'
    return svg(f'<path d="M0 0 L{FW} 0 L{FW} {FH} L0 {FH}Z {hole}" fill="#fbfaf6" fill-rule="evenodd"/>'
               + f'<path d="{hole}" fill="none" stroke="#c9c2b4" stroke-width="6"/>'
               + f'<rect x="3" y="3" width="{FW - 6}" height="{FH - 6}" fill="none" stroke="#c9c2b4" stroke-width="6"/>'
               + tape, FW, FH)


def frame_neon():
    r = 'x="40" y="40" width="496" height="944" rx="64"'
    return svg(f'<rect {r} fill="none" stroke="{INK}" stroke-width="44"/>'
               + f'<rect {r} fill="none" stroke="{PINK}" stroke-width="26"/>'
               + f'<rect {r} fill="none" stroke="#ffd0ea" stroke-width="8"/>', FW, FH)


def frame_film():
    band = 72
    holes = []
    for x in (22, FW - band + 22):
        for i in range(13):
            y = 14 + i * 78
            holes.append(f"M{x} {y + 8} Q{x} {y} {x + 8} {y} L{x + 20} {y} Q{x + 28} {y} {x + 28} {y + 8} "
                         f"L{x + 28} {y + 40} Q{x + 28} {y + 48} {x + 20} {y + 48} L{x + 8} {y + 48} Q{x} {y + 48} {x} {y + 40}Z")
    bands = f"M0 0 L{band} 0 L{band} {FH} L0 {FH}Z M{FW - band} 0 L{FW} 0 L{FW} {FH} L{FW - band} {FH}Z"
    return svg(f'<path d="{bands} {" ".join(holes)}" fill="#17141f" fill-rule="evenodd"/>'
               + f'<path d="M{band} 0 L{band} {FH} M{FW - band} 0 L{FW - band} {FH}" stroke="#3a3346" stroke-width="4"/>',
               FW, FH)


def frame_viewfinder():
    a, m = 110, 46
    corners = [f"M{m} {m + a} L{m} {m} L{m + a} {m}", f"M{FW - m - a} {m} L{FW - m} {m} L{FW - m} {m + a}",
               f"M{FW - m} {FH - m - a} L{FW - m} {FH - m} L{FW - m - a} {FH - m}", f"M{m + a} {FH - m} L{m} {FH - m} L{m} {FH - m - a}"]
    parts = [("path", f'd="{c}"', "#ffffff", 18) for c in corners]
    parts.append(("circle", 'cx="106" cy="108" r="16"', RED))
    cross = [("path", 'd="M268 512 L308 512 M288 492 L288 532"', "#ffffff", 8)]
    return svg(merged(parts, w=6) + merged(cross, w=4), FW, FH)


def frame_torn():
    def hole(inset, seed, amp):
        rnd = random.Random(seed)
        pts = []
        x0, y0, x1, y1 = inset, inset, FW - inset, FH - inset - 30
        step = 18
        for side in range(4):
            if side == 0:
                seg = [(x, y0) for x in range(x0, x1, step)]
            elif side == 1:
                seg = [(x1, y) for y in range(y0, y1, step)]
            elif side == 2:
                seg = [(x, y1) for x in range(x1, x0, -step)]
            else:
                seg = [(x0, y) for y in range(y1, y0, -step)]
            for x, y in seg:
                j = rnd.uniform(-amp, amp)
                pts.append((x + (j if side in (1, 3) else 0), y + (j if side in (0, 2) else 0)))
        return "M" + " L".join(f"{x:.1f} {y:.1f}" for x, y in pts) + "Z"

    full = f"M0 0 L{FW} 0 L{FW} {FH} L0 {FH}Z"
    return svg(f'<path d="{full} {hole(48, 3, 9)}" fill="#ffffff" fill-rule="evenodd"/>'
               + f'<path d="{full} {hole(40, 5, 8)}" fill="#efe6d4" fill-rule="evenodd"/>'
               + f'<path d="{hole(48, 3, 9)}" fill="none" stroke="#d8ccb4" stroke-width="3"/>', FW, FH)


# ---------------------------------------------------------------- labels

def bare_label(word, font, color, tilt, width=440, height=None, spacing=0.02):
    geom, k = placed_text(font, word, 256, 250, width=width, height=height, spacing=spacing)
    return svg(f'<g transform="rotate({tilt} 256 256)">{letters(geom, color, k)}</g>')


def badge_label(word, font, color, text_color, tilt, w=440, h=170, text_h=96, spacing=0.03, shape="pill", icon=""):
    x, y = 256 - w / 2, 256 - h / 2
    if shape == "pill":
        bg = shaded("rect", f'x="{x}" y="{y}" width="{w}" height="{h}" rx="{h / 2}"', color, _darker(color), dy=-16)
    elif shape == "tag":
        d = (f"M{x + 70} {y} L{x + w - 24} {y} Q{x + w} {y} {x + w} {y + 24} L{x + w} {y + h - 24} "
             f"Q{x + w} {y + h} {x + w - 24} {y + h} L{x + 70} {y + h} L{x} {256}Z")
        bg = shaded("path", f'd="{d}"', color, _darker(color), dy=-16)
        bg += f'<circle cx="{x + 62}" cy="256" r="16" fill="#ffffff" stroke="{INK}" stroke-width="{INKW}"/>'
    else:  # ribbon
        d = (f"M{x} {y} L{x + w} {y} L{x + w - 40} {256} L{x + w} {y + h} L{x} {y + h} L{x + 40} {256}Z")
        bg = shaded("path", f'd="{d}"', color, _darker(color), dy=-16)
    cx = 256 + (34 if shape == "tag" else 0) + (40 if icon else 0)
    tw = w - (150 if shape == "tag" else 110) - (90 if icon else 0)
    geom, k = placed_text(font, word, cx, 256, width=tw, height=text_h, spacing=spacing)
    txt = (f'<g transform="translate(0 7)"><path {geom} fill="{INK}"/></g>' if text_color == "#ffffff" else "") + \
        f'<path {geom} fill="{text_color}"/>'
    return svg(f'<g transform="rotate({tilt} 256 256)">{bg}{icon}{txt}</g>')


def _darker(hex_color, f=0.82):
    r, g, b = (int(hex_color[i:i + 2], 16) for i in (1, 3, 5))
    return "#%02x%02x%02x" % (int(r * f), int(g * f), int(b * f))


def label_follow():
    plus = (f'<circle cx="104" cy="256" r="44" fill="#ffffff" stroke="{INK}" stroke-width="{INKW}"/>'
            + line("M104 234 L104 278 M82 256 L126 256", color=RED, w=14))
    return badge_label("FOLLOW", "archivo_black_regular.ttf", RED, "#ffffff", -4, w=480, h=150, text_h=70, icon=plus)


# ---------------------------------------------------------------- catalogue

STICKERS = [
    # id, title, category, tags, draw
    ("face-laugh", "Laughing", "faces", ["happy", "lol", "funny", "laugh", "tears", "joy"], face_laugh),
    ("face-love", "In love", "faces", ["love", "heart", "eyes", "crush", "cute"], face_love),
    ("face-wow", "Wow", "faces", ["wow", "shocked", "surprised", "omg", "amazed"], face_wow),
    ("face-cool", "Cool", "faces", ["cool", "sunglasses", "chill", "smug", "summer"], face_cool),
    ("face-cry", "Crying", "faces", ["sad", "cry", "tears", "upset"], face_cry),
    ("face-angry", "Angry", "faces", ["angry", "mad", "rage", "annoyed"], face_angry),
    ("face-wink", "Wink", "faces", ["wink", "playful", "tongue", "joke", "silly"], face_wink),
    ("face-think", "Thinking", "faces", ["thinking", "hmm", "wonder", "question", "doubt"], face_think),
    ("react-heart", "Heart", "reactions", ["heart", "love", "like", "red"], react_heart),
    ("react-sparkles", "Sparkles", "reactions", ["sparkles", "shine", "magic", "new", "clean"], react_sparkles),
    ("react-fire", "Fire", "reactions", ["fire", "hot", "lit", "flame", "trending"], react_fire),
    ("react-100", "Hundred", "reactions", ["100", "perfect", "score", "best", "agree"], react_100),
    ("react-thumbs-up", "Thumbs up", "reactions", ["thumbs", "like", "ok", "yes", "good", "approve"], react_thumbs_up),
    ("react-star", "Shining star", "reactions", ["star", "favourite", "favorite", "best", "shine"], react_star),
    ("arrow-curved", "Curved arrow", "arrows", ["arrow", "curved", "point", "here"], arrow_curved),
    ("arrow-bold", "Bold arrow", "arrows", ["arrow", "right", "next", "point", "direction"], arrow_bold),
    ("arrow-double", "Double arrow", "arrows", ["arrow", "double", "both", "swap", "compare"], arrow_double),
    ("arrow-circle", "Circle it", "arrows", ["circle", "scribble", "highlight", "mark", "look"], arrow_circle),
    ("arrow-point", "Pointing hand", "arrows", ["hand", "point", "finger", "look", "this"], arrow_point),
    ("arrow-swoosh", "Look here", "arrows", ["arrow", "swoosh", "loop", "look", "here"], arrow_swoosh),
    ("shape-ring", "Ring", "shapes", ["circle", "ring", "highlight", "round"], shape_ring),
    ("shape-square", "Square frame", "shapes", ["square", "frame", "box", "highlight"], shape_square),
    ("shape-star", "Star", "shapes", ["star", "shape", "purple"], shape_star),
    ("shape-speech", "Speech bubble", "shapes", ["speech", "bubble", "talk", "say", "chat"], shape_speech),
    ("shape-thought", "Thought bubble", "shapes", ["thought", "bubble", "think", "cloud", "dream"], shape_thought),
    ("shape-burst", "Burst", "shapes", ["burst", "boom", "explosion", "pow", "bang"], shape_burst),
    ("frame-polaroid", "Instant photo", "frames", ["polaroid", "photo", "frame", "border", "retro"], frame_polaroid),
    ("frame-neon", "Neon border", "frames", ["neon", "glow", "frame", "border", "pink"], frame_neon),
    ("frame-film", "Film strip", "frames", ["film", "cinema", "movie", "frame", "retro"], frame_film),
    ("frame-viewfinder", "Viewfinder", "frames", ["camera", "viewfinder", "record", "frame", "corners"], frame_viewfinder),
    ("frame-torn", "Torn paper", "frames", ["paper", "torn", "frame", "border", "scrapbook"], frame_torn),
    ("label-new", "New", "labels", ["new", "label", "fresh"],
     lambda: badge_label("NEW", "bowlby_one_regular.ttf", GREEN, "#ffffff", -6, w=360, h=170)),
    ("label-wow", "Wow", "labels", ["wow", "label", "amazing"],
     lambda: bare_label("WOW", "bangers_regular.ttf", YELLOW, -8, width=430, spacing=0.04)),
    ("label-omg", "OMG", "labels", ["omg", "label", "shocked", "surprised"],
     lambda: bare_label("OMG", "bowlby_one_regular.ttf", PURPLE, 5, width=440)),
    ("label-lol", "LOL", "labels", ["lol", "label", "funny", "laugh"],
     lambda: bare_label("LOL", "fredoka_bold.ttf", CYAN, -5, width=400, spacing=0.03)),
    ("label-sale", "Sale", "labels", ["sale", "label", "discount", "deal", "shop"],
     lambda: badge_label("SALE", "archivo_black_regular.ttf", RED, "#ffffff", 6, w=460, h=180, shape="tag")),
    ("label-hot", "Hot", "labels", ["hot", "label", "fire", "trending"],
     lambda: bare_label("HOT", "bangers_regular.ttf", ORANGE, -6, width=420, spacing=0.05)),
    ("label-top", "Top", "labels", ["top", "label", "best", "winner"],
     lambda: badge_label("TOP", "unbounded_bold.ttf", BLUE, "#ffffff", -5, w=420, h=160, text_h=84, shape="ribbon")),
    ("label-yes", "Yes", "labels", ["yes", "label", "agree", "ok"],
     lambda: badge_label("YES", "fredoka_bold.ttf", YELLOW, INK, 5, w=360, h=170, text_h=104)),
    ("label-no", "No", "labels", ["no", "label", "nope", "disagree"],
     lambda: bare_label("NO", "bowlby_one_regular.ttf", RED, -6, width=340)),
    ("label-follow", "Follow", "labels", ["follow", "subscribe", "label", "social"], label_follow),
]


# ---------------------------------------------------------------- raster

def dilate(alpha, r):
    """Round dilation of an alpha mask by r pixels: the union of the mask shifted around rings."""
    w, h = alpha.size
    base = Image.new("L", (w + 2 * r, h + 2 * r), 0)
    base.paste(alpha, (r, r))
    acc = base.copy()
    for ring in (r, r * 0.75, r * 0.5, r * 0.25):
        n = max(8, int(2 * math.pi * ring / 3))
        for i in range(n):
            a = 2 * math.pi * i / n
            acc = ImageChops.lighter(acc, ImageChops.offset(base, round(ring * math.cos(a)), round(ring * math.sin(a))))
    return acc


def render(svg_text, w, h):
    png = cairosvg.svg2png(bytestring=svg_text.encode(), output_width=w, output_height=h)
    return Image.open(io.BytesIO(png)).convert("RGBA")


def sticker_image(svg_text, is_frame):
    if is_frame:
        art = render(svg_text, FW, FH)
        return art.resize((FW * MAX_SIDE // FH, MAX_SIDE), Image.LANCZOS)
    art = render(svg_text, 512 * RENDER, 512 * RENDER)
    edge = dilate(art.getchannel("A"), DIE_CUT)
    out = Image.new("RGBA", edge.size, (255, 255, 255, 0))
    out.putalpha(edge)
    out.alpha_composite(art, (DIE_CUT, DIE_CUT))
    out = out.crop(edge.point(lambda v: 255 if v > 8 else 0).getbbox())
    inner = MAX_SIDE - 2 * PAD
    k = inner / max(out.size)
    out = out.resize((max(1, round(out.width * k)), max(1, round(out.height * k))), Image.LANCZOS)
    canvas = Image.new("RGBA", (out.width + 2 * PAD, out.height + 2 * PAD), (0, 0, 0, 0))
    canvas.alpha_composite(out, (PAD, PAD))
    return canvas


def save_png(img, path):
    # Fully transparent pixels carry no colour, so zero them: it shrinks the file and keeps it stable.
    clean = Image.new("RGBA", img.size, (0, 0, 0, 0))
    clean.paste(img, mask=img.getchannel("A").point(lambda v: 255 if v else 0))
    # 256 colours are plenty for flat art; back to RGBA so every reader gets a plain alpha channel.
    clean = clean.quantize(256, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.NONE).convert("RGBA")
    clean.save(path, format="PNG", optimize=True)


def contact_sheet(items, path):
    cell, cols, label_h = 200, 8, 22
    rows = math.ceil(len(items) / cols)
    half = rows * (cell + label_h)
    sheet = Image.new("RGB", (cols * cell, 2 * half + 20), (11, 14, 20))
    draw = ImageDraw.Draw(sheet)
    for part in range(2):
        for i, (sid, img) in enumerate(items):
            x, y = (i % cols) * cell, part * (half + 20) + (i // cols) * (cell + label_h)
            if part == 0:
                bg = Image.new("RGB", (cell, cell), (255, 255, 255))
                d = ImageDraw.Draw(bg)
                for cy in range(0, cell, 16):
                    for cx in range(0, cell, 16):
                        if (cx // 16 + cy // 16) % 2:
                            d.rectangle([cx, cy, cx + 15, cy + 15], fill=(204, 204, 204))
            else:
                shade = 70 + (i * 37) % 120
                bg = Image.new("RGB", (cell, cell), (shade, shade + 8, shade + 4))
                d = ImageDraw.Draw(bg)
                d.ellipse([20, 110, 220, 260], fill=(min(255, shade + 70),) * 3)
            th = img.copy()
            th.thumbnail((cell - 16, cell - 16), Image.LANCZOS)
            bg.paste(th, ((cell - th.width) // 2, (cell - th.height) // 2), th)
            sheet.paste(bg, (x, y))
            draw.text((x + 6, y + cell + 4), sid, fill=(220, 230, 239))
    sheet.save(path)


def write_licenses(items):
    fonts = ", ".join(f"{name} (`{f}`)" for f, name in sorted(USED_FONTS.items(), key=lambda kv: kv[1]))
    rows = "\n".join(f"| `{it['file']}` | {it['title']} | {it['category']} | CC0 1.0 |" for it in items)
    text = f"""# Sticker licences

Every sticker here was drawn for this project by the Clapchat contributors with `server/stickers/make_stickers.py` (the SVG of each one is written out in that script) and is dedicated to the public domain under CC0 1.0: it may be used, changed and redistributed without conditions. The letters on the labels and badges are glyph outlines of fonts released under the SIL Open Font License 1.1: {fonts}. The OFL permits embedding glyph outlines in artwork, and the artwork itself is not covered by the font licence. The fonts and their licences ship with the app in `composeApp/src/commonMain/composeResources`.

| File | Title | Category | Licence |
|---|---|---|---|
{rows}
"""
    (OUT / "LICENSES.md").write_text(text)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--sheet", type=Path, help="also write a contact sheet of the set to this PNG")
    args = ap.parse_args()
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "thumb").mkdir(parents=True)
    items, images = [], []
    for sid, title, category, tags, draw in STICKERS:
        img = sticker_image(draw(), category == "frames")
        save_png(img, OUT / f"{sid}.png")
        thumb = img.copy()
        thumb.thumbnail((THUMB_SIDE, THUMB_SIDE), Image.LANCZOS)
        save_png(thumb, OUT / "thumb" / f"{sid}.png")
        items.append({"id": sid, "title": title, "category": category, "tags": tags, "file": f"{sid}.png",
                      "width": img.width, "height": img.height})
        images.append((sid, img))
    (OUT / "stickers.json").write_text(json.dumps({"items": items}, indent=2) + "\n")
    write_licenses(items)
    if args.sheet:
        contact_sheet(images, args.sheet)
    print(f"{len(items)} stickers in {OUT}")


if __name__ == "__main__":
    main()
