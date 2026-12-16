#!/usr/bin/env python3
"""Writes the README's "how it works" diagram, light and dark: how-it-works-light.svg and how-it-works-dark.svg."""
from pathlib import Path

W, H = 900, 470
BOX_W, BOX_H, TOP = 190, 168, 24
GAP = (W - 40 - 3 * BOX_W) / 2
AGENT_W, AGENT_H, AGENT_TOP = 300, 112, 300
FONT = "-apple-system, BlinkMacSystemFont, 'Segoe UI', Helvetica, Arial, sans-serif"

THEMES = {
    "light": dict(bg="#f6f8fa", border="#d0d7de", card="#ffffff", text="#1f2328", muted="#59636e",
                  accent="#0a8fc7", orange="#c25a22", line="#8c959f"),
    "dark": dict(bg="#0b0e14", border="#252d3b", card="#131924", text="#dce6ef", muted="#93a1b2",
                 accent="#4fc3f7", orange="#dc7036", line="#5b6778"),
}

STEPS = [
    ("phone", "Your phone", "Clapchat app", ["Cut, trim, captions", "Video lands in the gallery"]),
    ("server", "Your server", "Clapchat server", ["Keeps the media", "Runs the AI tools"]),
    ("engine", "Render engine", "OpenChatCut", ["Turns the timeline", "into an MP4"]),
]
# (forward label, return label) between neighbouring boxes: everything comes back to the phone.
ARROWS = [("edits, uploads", "previews, agent edits, MP4"), ("timeline (MCP)", "MP4")]


def icon(kind, cx, cy, c):
    s = f'fill="none" stroke="{c["accent"]}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"'
    if kind == "phone":
        return (f'<rect x="{cx-12}" y="{cy-20}" width="24" height="40" rx="5" {s}/>'
                f'<line x1="{cx-4}" y1="{cy+14}" x2="{cx+4}" y2="{cy+14}" {s}/>')
    if kind == "server":
        return "".join(f'<rect x="{cx-20}" y="{cy-19+i*14}" width="40" height="11" rx="3" {s}/>'
                       f'<circle cx="{cx+13}" cy="{cy-13.5+i*14}" r="1.6" fill="{c["accent"]}"/>' for i in range(3))
    if kind == "engine":
        # OpenChatCut's own mark, from assets/favicon.svg in its repository (AGPL-3.0, (c) its authors),
        # used only to name the project; see the README's licence note.
        return (f'<g transform="translate({cx-22},{cy-24}) scale(1.85)">'
                '<path d="M22 13.5a4 4 0 0 1-4 4H9.8l-4.2 3.4c-.7.57-1.6.06-1.6-.83V7a4 4 0 0 1 4-4h10a4 4 0 0 1 4 4Z" fill="#dc7036"/>'
                '<path d="M11 7.9v4.7c0 .7.76 1.13 1.36.78l4.05-2.35c.6-.35.6-1.21 0-1.56L12.36 7.1c-.6-.34-1.36.09-1.36.8Z" fill="#ffffff"/>'
                '</g>')
    # The app's own Chat icon (Icons.Chat), drawn at twice its 24 px grid.
    return (f'<g transform="translate({cx-24},{cy-24}) scale(2)" fill="none" stroke="{c["accent"]}" stroke-width="1.3" '
            f'stroke-linecap="round" stroke-linejoin="round">'
            '<path d="M21 12a8 8 0 0 1-11.6 7.1L4 20l1-4.6A8 8 0 1 1 21 12z"/>'
            '<path d="M8.5 12h.01M12 12h.01M15.5 12h.01" stroke-width="2.2"/></g>')


def arrow(x1, y1, x2, y2, colour):
    """A straight arrow with a drawn head: SVG markers are skipped by some renderers."""
    dx, dy = x2 - x1, y2 - y1
    n = (dx * dx + dy * dy) ** 0.5
    ux, uy = dx / n, dy / n
    bx, by = x2 - ux * 10, y2 - uy * 10
    return (f'<line x1="{x1}" y1="{y1}" x2="{bx}" y2="{by}" stroke="{colour}" stroke-width="2"/>'
            f'<path d="M{x2} {y2} L{bx - uy * 5} {by + ux * 5} L{bx + uy * 5} {by - ux * 5} Z" fill="{colour}"/>')


def text(x, y, s, size, fill, anchor="middle", weight="400"):
    return f'<text x="{x}" y="{y}" text-anchor="{anchor}" font-size="{size}" font-weight="{weight}" fill="{fill}">{s}</text>'


def card(x, y, w, h, kind, label, name, lines, c, highlight=False):
    out = [f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="12" fill="{c["card"]}" '
           f'stroke="{c["orange"] if highlight else c["border"]}" stroke-width="1.5"/>',
           icon(kind, x + w / 2, y + 36, c),
           text(x + w / 2, y + 86, label, 17, c["text"], weight="700"),
           text(x + w / 2, y + 106, name, 13, c["orange"] if highlight else c["accent"])]
    out += [text(x + w / 2, y + 132 + j * 18, line, 12.5, c["muted"]) for j, line in enumerate(lines)]
    return out


def svg(theme):
    c = THEMES[theme]
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" font-family="{FONT}">',
           f'<rect x="1" y="1" width="{W-2}" height="{H-2}" rx="14" fill="{c["bg"]}" stroke="{c["border"]}" stroke-width="2"/>']
    for i, (kind, label, name, lines) in enumerate(STEPS):
        x = 20 + i * (BOX_W + GAP)
        out += card(x, TOP, BOX_W, BOX_H, kind, label, name, lines, c, highlight=kind == "engine")
        if i < 2:
            x1, x2, y = x + BOX_W + 6, x + BOX_W + GAP - 6, TOP + BOX_H / 2
            fwd, back = ARROWS[i]
            out.append(arrow(x1, y - 9, x2, y - 9, c["line"]))
            out.append(text((x1 + x2) / 2, y - 19, fwd, 11.5, c["muted"]))
            out.append(arrow(x2, y + 9, x1, y + 9, c["accent"]))
            out.append(text((x1 + x2) / 2, y + 30, back, 11.5, c["accent"]))

    # The agents' loop: they edit the server's timeline, and the phone sees each edit live.
    sx = 20 + BOX_W + GAP + BOX_W / 2
    ax = sx - AGENT_W / 2
    out += card(ax, AGENT_TOP, AGENT_W, AGENT_H, "agent", "AI agents", "In-app chat · Claude Code · Codex", [], c)
    y_top, y_bot = TOP + BOX_H + 8, AGENT_TOP - 8
    out.append(arrow(sx + 14, y_bot, sx + 14, y_top, c["line"]))
    out.append(text(sx + 26, (y_top + y_bot) / 2 + 4, "edit the timeline (MCP)", 11.5, c["muted"], anchor="start"))
    out.append(arrow(sx - 14, y_top, sx - 14, y_bot, c["accent"]))
    out.append(text(sx - 26, (y_top + y_bot) / 2 + 4, "project, media, tools", 11.5, c["accent"], anchor="end"))
    out.append(text(ax - 24, AGENT_TOP + 50, "Ask by text or voice:", 13, c["text"], anchor="end", weight="600"))
    out.append(text(ax - 24, AGENT_TOP + 70, "“cut the shaky bit”", 13, c["muted"], anchor="end"))
    out.append(text(ax + AGENT_W + 24, AGENT_TOP + 50, "Every agent edit plays out", 13, c["text"], anchor="start", weight="600"))
    out.append(text(ax + AGENT_W + 24, AGENT_TOP + 70, "on the phone; undo takes it back", 13, c["muted"], anchor="start"))

    out.append(text(W / 2, H - 14, "Nothing is encoded on the phone.", 12.5, c["muted"]))
    out.append("</svg>")
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    here = Path(__file__).parent
    for theme in THEMES:
        (here / f"how-it-works-{theme}.svg").write_text(svg(theme))
