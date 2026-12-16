#!/usr/bin/env python3
"""Draws the Clapchat icon ("speech-bubble clapper") from one geometry and writes every asset that uses it.

    python3 docs/brand/make_icon.py            # regenerate all files (needs Pillow for the PNG)
    python3 docs/brand/make_icon.py --compare REF.png   # pixel agreement with a reference render

Geometry lives in a 1024-unit square (the master tile). Android layers reuse it scaled into the 108 dp
adaptive canvas so that the farthest point of the mark sits on the 66 dp safe circle.
"""
import argparse
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BRAND = ROOT / "docs" / "brand"
RES = ROOT / "composeApp" / "src" / "androidMain" / "res"
COMPOSE_RES = ROOT / "composeApp" / "src" / "commonMain" / "composeResources"

TILE = "#000000"
BUBBLE = "#FFFFFF"
BAR = "#DC7036"  # the OpenChatCut orange
TILE_RADIUS = 232

# Clapper bar: a parallelogram tilted about 13 degrees, sides leaning back like a slate's hinged stick.
BAR_BL, BAR_EDGE, BAR_SIDE, BAR_R = (174, 428), (589, -134), (54, -134), 4
# Speech bubble body and tail.
BODY = (178, 462, 846, 770)  # left, top, right, bottom
BODY_R_TOP, BODY_R_BOTTOM = 26, 132
TAIL_TIP, TAIL_TIP_R = (191, 920), 9
TAIL_LEFT_DIR = (39, -156)  # from the tip up to where it meets the body's bottom-left corner
TAIL_RIGHT_X = 443  # where the tail's right edge leaves the body's bottom edge
# Bow tie (a good mobile editor's crossing, in negative): two triangles meeting at a narrow waist.
TIE_C, TIE_HALF_W, TIE_HALF_H, TIE_WAIST, TIE_R = (512, 615), 179, 104, 11, 20

# Adaptive icon: 108 dp canvas, mark inside the 66 dp safe circle.
ADAPTIVE, SAFE_RADIUS = 108, 33


def sub(a, b): return a[0] - b[0], a[1] - b[1]
def add(a, b): return a[0] + b[0], a[1] + b[1]
def mul(a, k): return a[0] * k, a[1] * k
def norm(a):
    n = math.hypot(*a)
    return a[0] / n, a[1] / n
def cross(a, b): return a[0] * b[1] - a[1] * b[0]


class Shape:
    """A closed outline of lines and circular arcs, kept both as SVG path data and as a dense polyline."""

    def __init__(self, start):
        self.d = [f"M{fmt(start)}"]
        self.pts = [start]

    def line(self, p):
        self.d.append(f"L{fmt(p)}")
        self.pts.append(p)
        return self

    def arc(self, center, r, a0, a1):
        """Arc around center from angle a0 to a1 (radians, screen coordinates: y down)."""
        end = add(center, (r * math.cos(a1), r * math.sin(a1)))
        large = 1 if abs(a1 - a0) > math.pi else 0
        sweep = 1 if a1 > a0 else 0
        self.d.append(f"A{n(r)},{n(r)} 0 {large},{sweep} {fmt(end)}")
        steps = max(4, int(abs(a1 - a0) * r / 2))
        for i in range(1, steps + 1):
            a = a0 + (a1 - a0) * i / steps
            self.pts.append(add(center, (r * math.cos(a), r * math.sin(a))))
        return self

    def close(self):
        self.d.append("Z")
        return self

    def path(self): return "".join(self.d)


def n(v):
    s = f"{v:.2f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def fmt(p): return f"{n(p[0])},{n(p[1])}"


def fillet(prev, corner, nxt, r):
    """Tangent points and arc of a rounded corner: (t_in, center, a0, a1)."""
    u1, u2 = norm(sub(prev, corner)), norm(sub(nxt, corner))
    half = math.acos(max(-1, min(1, u1[0] * u2[0] + u1[1] * u2[1]))) / 2
    d = r / math.tan(half)
    t_in, t_out = add(corner, mul(u1, d)), add(corner, mul(u2, d))
    bis = norm(add(u1, u2))
    center = add(corner, mul(bis, r / math.sin(half)))
    a0 = math.atan2(t_in[1] - center[1], t_in[0] - center[0])
    a1 = math.atan2(t_out[1] - center[1], t_out[0] - center[0])
    # Take the short way round.
    while a1 - a0 > math.pi: a1 -= 2 * math.pi
    while a0 - a1 > math.pi: a1 += 2 * math.pi
    return t_in, center, a0, a1


def rounded_polygon(points, radii):
    k = len(points)
    corners = [fillet(points[i - 1], points[i], points[(i + 1) % k], radii[i]) if radii[i] else None
               for i in range(k)]
    first = corners[0][0] if corners[0] else points[0]
    s = Shape(first)
    for i in range(k):
        if corners[i]:
            t_in, c, a0, a1 = corners[i]
            if i: s.line(t_in)
            s.arc(c, radii[i], a0, a1)
        elif i:
            s.line(points[i])
    return s.close()


def bar():
    bl = BAR_BL
    br = add(bl, BAR_EDGE)
    tr = add(br, BAR_SIDE)
    tl = add(bl, BAR_SIDE)
    return rounded_polygon([bl, br, tr, tl], [BAR_R] * 4)


def bubble():
    """Body and tail as one outline, so the bow tie can be a true hole in it."""
    l, t, r, b = BODY
    rt, rb = BODY_R_TOP, BODY_R_BOTTOM
    tip = TAIL_TIP
    # Where the tail's left edge meets the bottom-left corner arc.
    c_bl = (l + rb, b - rb)
    u = norm(TAIL_LEFT_DIR)
    f = sub(tip, c_bl)
    bq = f[0] * u[0] + f[1] * u[1]
    s_hit = -bq - math.sqrt(bq * bq - (f[0] ** 2 + f[1] ** 2 - rb * rb))
    j1 = add(tip, mul(u, s_hit))
    j2 = (TAIL_RIGHT_X, b)
    t_in, c_tip, a0, a1 = fillet(j1, tip, j2, TAIL_TIP_R)
    a_j1 = math.atan2(j1[1] - c_bl[1], j1[0] - c_bl[0])
    s = Shape(j2)
    s.line((r - rb, b)).arc((r - rb, b - rb), rb, math.pi / 2, 0)
    s.line((r, t + rt)).arc((r - rt, t + rt), rt, 0, -math.pi / 2)
    s.line((l + rt, t)).arc((l + rt, t + rt), rt, -math.pi / 2, -math.pi)
    s.line((l, b - rb)).arc(c_bl, rb, math.pi, a_j1)
    s.line(t_in).arc(c_tip, TAIL_TIP_R, a0, a1)
    return s.close()


def bow_tie():
    cx, cy = TIE_C
    w, h, waist = TIE_HALF_W, TIE_HALF_H, TIE_WAIST
    pts = [(cx - w, cy - h), (cx, cy - waist), (cx + w, cy - h),
           (cx + w, cy + h), (cx, cy + waist), (cx - w, cy + h)]
    return rounded_polygon(pts, [TIE_R, 0, TIE_R, TIE_R, 0, TIE_R])


def adaptive_transform():
    """Scale and offset mapping master units into the 108 dp canvas, centred on the tile centre."""
    pts = bubble().pts + bar().pts
    far = max(math.hypot(x - 512, y - 512) for x, y in pts)
    k = SAFE_RADIUS / far
    return k, ADAPTIVE / 2 - 512 * k


# ---------- writers ----------

def svg_mark(colour=True):
    bub = bubble().path() + bow_tie().path()
    fill_bubble = BUBBLE if colour else "#FFFFFF"
    fill_bar = BAR if colour else "#FFFFFF"
    return (f'<path fill="{fill_bar}" d="{bar().path()}"/>'
            f'<path fill="{fill_bubble}" fill-rule="evenodd" d="{bub}"/>')


def write_svgs():
    k, off = adaptive_transform()
    g = f'<g transform="translate({n(off)} {n(off)}) scale({k:.6f})">'
    head = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {0} {0}" width="{0}" height="{0}">'
    (BRAND / "clapchat-icon.svg").write_text(
        head.format(1024) + f'<rect width="1024" height="1024" rx="{TILE_RADIUS}" fill="{TILE}"/>'
        + svg_mark() + "</svg>\n")
    (BRAND / "adaptive-foreground.svg").write_text(head.format(ADAPTIVE) + g + svg_mark() + "</g></svg>\n")
    (BRAND / "adaptive-background.svg").write_text(
        head.format(ADAPTIVE) + f'<rect width="{ADAPTIVE}" height="{ADAPTIVE}" fill="{TILE}"/></svg>\n')
    (BRAND / "monochrome.svg").write_text(head.format(ADAPTIVE) + g + svg_mark(False) + "</g></svg>\n")


def vector_xml(size_dp, viewport, body, comment):
    return (f'<?xml version="1.0" encoding="utf-8"?>\n<!-- {comment} Generated by docs/brand/make_icon.py: '
            f'edit that, not this. -->\n'
            f'<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:width="{size_dp}dp" android:height="{size_dp}dp"'
            f' android:viewportWidth="{viewport}" android:viewportHeight="{viewport}">\n{body}</vector>\n')


def vd_paths(colour=True):
    bar_fill = BAR if colour else "#FFFFFF"
    return (f'        <path android:fillColor="{bar_fill}" android:pathData="{bar().path()}" />\n'
            f'        <path android:fillColor="{BUBBLE}" android:fillType="evenOdd"\n'
            f'            android:pathData="{bubble().path()}{bow_tie().path()}" />\n')


def write_android():
    k, off = adaptive_transform()
    group = (f'    <group android:translateX="{n(off)}" android:translateY="{n(off)}"'
             f' android:scaleX="{k:.6f}" android:scaleY="{k:.6f}">\n')
    drawable = RES / "drawable"
    drawable.mkdir(parents=True, exist_ok=True)
    (drawable / "ic_launcher_foreground.xml").write_text(vector_xml(
        ADAPTIVE, ADAPTIVE, group + vd_paths() + "    </group>\n",
        "Launcher icon foreground: the mark inside the 66 dp safe circle."))
    (drawable / "ic_launcher_monochrome.xml").write_text(vector_xml(
        ADAPTIVE, ADAPTIVE, group + vd_paths(False) + "    </group>\n",
        "Themed-icon layer (Android 13+): one colour, the bow tie stays a hole."))
    (drawable / "ic_launcher_background.xml").write_text(vector_xml(
        ADAPTIVE, ADAPTIVE, f'    <path android:fillColor="{TILE}" android:pathData="M0,0h{ADAPTIVE}v{ADAPTIVE}h-{ADAPTIVE}z" />\n',
        "Launcher icon background."))
    logo = COMPOSE_RES / "drawable"
    logo.mkdir(parents=True, exist_ok=True)
    r = TILE_RADIUS
    tile_path = f"M{r},0h{1024 - 2 * r}a{r},{r} 0 0,1 {r},{r}v{1024 - 2 * r}a{r},{r} 0 0,1 -{r},{r}" \
                f"h-{1024 - 2 * r}a{r},{r} 0 0,1 -{r},-{r}v-{1024 - 2 * r}a{r},{r} 0 0,1 {r},-{r}z"
    (logo / "clapchat_logo.xml").write_text(vector_xml(
        48, 1024, f'    <path android:fillColor="{TILE}" android:pathData="{tile_path}" />\n'
        + vd_paths().replace("        ", "    "),
        "The app icon as shown inside the app."))


def raster(size, rounded=True):
    """The master tile rendered with Pillow, supersampled; transparent outside the rounded tile."""
    from PIL import Image, ImageDraw
    ss = 4
    big = size * ss
    k = big / 1024
    img = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    if rounded:
        d.rounded_rectangle((0, 0, big - 1, big - 1), radius=TILE_RADIUS * k, fill=TILE)
    else:
        d.rectangle((0, 0, big, big), fill=TILE)
    scale = lambda pts: [(x * k, y * k) for x, y in pts]
    d.polygon(scale(bar().pts), fill=BAR)
    d.polygon(scale(bubble().pts), fill=BUBBLE)
    d.polygon(scale(bow_tie().pts), fill=TILE)
    return img.resize((size, size), Image.LANCZOS)


def compare(ref_path):
    """Share of pixels whose colour class (tile, bubble, bar) matches the reference."""
    from PIL import Image
    ref = Image.open(ref_path).convert("RGB")
    ours = raster(ref.size[0]).convert("RGB")
    def cls(p):
        r, g, b = p
        if r > 128 and g > 128 and b > 128: return 1
        if r > 128 and b < 110: return 2
        if r < 64 and g < 64 and b < 64: return 0
        return -1
    total = same = 0
    per = {1: [0, 0], 2: [0, 0]}
    w, h = ref.size
    for y in range(h):
        for x in range(w):
            a, b = cls(ref.getpixel((x, y))), cls(ours.getpixel((x, y)))
            if a < 0 or b < 0: continue
            total += 1
            same += a == b
            for c in (1, 2):
                if a == c or b == c:
                    per[c][1] += 1
                    per[c][0] += a == b == c
    iou = {c: per[c][0] / per[c][1] for c in per}
    print(f"agreement {same / total:.4%}  IoU bubble {iou[1]:.4f}  bar {iou[2]:.4f}")
    return same / total, iou


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--compare", help="reference PNG of the approved icon")
    args = ap.parse_args()
    if args.compare:
        compare(args.compare)
        return
    write_svgs()
    write_android()
    raster(512).save(BRAND / "clapchat-icon-512.png", optimize=True)


if __name__ == "__main__":
    main()
