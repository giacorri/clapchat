#!/usr/bin/env python3
"""Writes the README's "how it works" diagram, light and dark: how-it-works-light.svg and how-it-works-dark.svg."""
from pathlib import Path

W, H = 900, 262
BOX_W, BOX_H, TOP = 170, 130, 28
GAP = (W - 40 - 3 * BOX_W) / 2

THEMES = {
    "light": dict(bg="#f6f8fa", border="#d0d7de", card="#ffffff", text="#1f2328", muted="#59636e",
                  accent="#0a8fc7", orange="#c25a22", line="#8c959f"),
    "dark": dict(bg="#0b0e14", border="#252d3b", card="#131924", text="#dce6ef", muted="#93a1b2",
                 accent="#4fc3f7", orange="#dc7036", line="#5b6778"),
}

STEPS = [
    ("phone", "Your phone", "Clapchat app", ["Cut, trim, captions", "Finished video in the gallery"]),
    ("server", "Your server", "Clapchat server", ["Keeps the media", "Runs the AI tools"]),
    ("engine", "Render engine", "OpenChatCut", ["Turns the timeline", "into an MP4"]),
]
# (forward label, return label) between neighbouring boxes: everything comes back to the phone.
ARROWS = [("edits, uploads", "previews, finished MP4"), ("timeline (MCP)", "MP4")]


def icon(kind, cx, cy, c):
    s = f'fill="none" stroke="{c["accent"]}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"'
    if kind == "phone":
        return (f'<rect x="{cx-12}" y="{cy-20}" width="24" height="40" rx="5" {s}/>'
                f'<line x1="{cx-4}" y1="{cy+14}" x2="{cx+4}" y2="{cy+14}" {s}/>')
    if kind == "server":
        return "".join(f'<rect x="{cx-20}" y="{cy-19+i*14}" width="40" height="11" rx="3" {s}/>'
                       f'<circle cx="{cx+13}" cy="{cy-13.5+i*14}" r="1.6" fill="{c["accent"]}"/>' for i in range(3))
    if kind == "engine":
        return (f'<rect x="{cx-21}" y="{cy-15}" width="42" height="30" rx="4" {s}/>'
                f'<path d="M{cx-21} {cy-7} H{cx+21} M{cx-21} {cy+7} H{cx+21}" {s}/>'
                f'<path d="M{cx-4} {cy-4} L{cx+5} {cy} L{cx-4} {cy+4} Z" fill="{c["orange"]}"/>')
    return (f'<circle cx="{cx}" cy="{cy}" r="19" {s}/>'
            f'<path d="M{cx-6} {cy-9} L{cx+10} {cy} L{cx-6} {cy+9} Z" fill="{c["accent"]}"/>')


def arrow(x_from, x_to, y, colour):
    """A horizontal arrow with a drawn head: SVG markers are skipped by some renderers."""
    d = 1 if x_to > x_from else -1
    tip, base = x_to, x_to - d * 10
    return (f'<line x1="{x_from}" y1="{y}" x2="{base}" y2="{y}" stroke="{colour}" stroke-width="2"/>'
            f'<path d="M{tip} {y} L{base} {y - 5} L{base} {y + 5} Z" fill="{colour}"/>')


def svg(theme):
    c = THEMES[theme]
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" '
           f'font-family="-apple-system, BlinkMacSystemFont, \'Segoe UI\', Helvetica, Arial, sans-serif">',
           f'<rect x="1" y="1" width="{W-2}" height="{H-2}" rx="14" fill="{c["bg"]}" stroke="{c["border"]}" stroke-width="2"/>']
    for i, (kind, label, name, lines) in enumerate(STEPS):
        x = 20 + i * (BOX_W + GAP)
        out.append(f'<rect x="{x}" y="{TOP}" width="{BOX_W}" height="{BOX_H}" rx="12" fill="{c["card"]}" '
                   f'stroke="{c["orange"] if kind == "engine" else c["border"]}" stroke-width="1.5"/>')
        out.append(icon(kind, x + BOX_W / 2, TOP + 36, c))
        out.append(f'<text x="{x + BOX_W/2}" y="{TOP + 84}" text-anchor="middle" font-size="17" font-weight="700" '
                   f'fill="{c["text"]}">{label}</text>')
        out.append(f'<text x="{x + BOX_W/2}" y="{TOP + 104}" text-anchor="middle" font-size="13" '
                   f'fill="{c["orange"] if kind == "engine" else c["accent"]}">{name}</text>')
        for j, line in enumerate(lines):
            out.append(f'<text x="{x + BOX_W/2}" y="{TOP + BOX_H + 26 + j*19}" text-anchor="middle" font-size="13.5" '
                       f'fill="{c["muted"]}">{line}</text>')
        if i < 2:
            x1, x2, y = x + BOX_W + 6, x + BOX_W + GAP - 6, TOP + BOX_H / 2
            fwd, back = ARROWS[i]
            out.append(arrow(x1, x2, y - 9, c["line"]))
            out.append(f'<text x="{(x1+x2)/2}" y="{y - 19}" text-anchor="middle" font-size="11.5" fill="{c["muted"]}">{fwd}</text>')
            out.append(arrow(x2, x1, y + 9, c["accent"]))
            out.append(f'<text x="{(x1+x2)/2}" y="{y + 30}" text-anchor="middle" font-size="11.5" fill="{c["accent"]}">{back}</text>')
    out.append(f'<text x="{W/2}" y="{H - 14}" text-anchor="middle" font-size="12.5" fill="{c["muted"]}">'
               f'Nothing is encoded on the phone. AI agents can edit the same timeline over MCP, and the phone shows their edits live.</text>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    here = Path(__file__).parent
    for theme in THEMES:
        (here / f"how-it-works-{theme}.svg").write_text(svg(theme))
