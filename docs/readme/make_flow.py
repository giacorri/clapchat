#!/usr/bin/env python3
"""Writes the README's "how it works" diagram, light and dark: how-it-works-light.svg and how-it-works-dark.svg."""
from pathlib import Path

W, H = 900, 470
BOX_W, BOX_H, TOP = 190, 168, 24
GAP = (W - 40 - 3 * BOX_W) / 2
AGENT_W, AGENT_H, AGENT_TOP = 300, 112, 300
OCC_ICON = "iVBORw0KGgoAAAANSUhEUgAAAGAAAABgCAYAAADimHc4AAAVMklEQVR42u2de5DU1ZXHP+f+uufBMAg6MAwwiLxGEFATQQWyTEAloHE3WLWipmIemAQ0glvmDzexKptsGU0qSkDXgFGrlFRck9RGUMNodmFFHqsiCIIOMCCPAZmBGR7DMNPdv3v2j193z/RM90y/hkblW2U5/F73nnPuPfe87m24gJxCsvkt4/P7BXqDLVYhHxXHu6U90O0Uv6ntXk21NRErlhYVTiOmyQ0GghhRbOZ0pS0AcfyoqnEMZSBXCzoJGA8MBfoh5KOYRDzo0HUR75Kod18jz3fVQY19P+ZW+F2J82y0feksxc5d875gBQKqNCIcRNkuyP8pusWqHhER1w2Fzo0AHL8fIB/VLwvyz6A3AcOB/LR68NlFK7APeFOQl1V5V0Rag6FASh9JWgDG8WGtOo4jXwbuFbgFuDjXXDhP0Ai8pvAkmPdAXTcUTOrF7gVgBMc4KFwiMF9gAVCWa4rPUxwBnlZ4WuCYtQZru54RTpd3jcHn+FC4QuBJgXuAPrmm8jxGMTBNYJzCNkOoTvIKUTfx+pBYAGLIK3RwXTtVkN8L/APELqoXEBcCjBaYgjg7fKoH1IAmsJjiCkB8Bp8YrNWvhJk/LtdUfQYxEJgKbBPV/fj9qOt2eiiuAIwxqHClIM8IXJFrSiLIptNyjnAJMBFjNgp8qtp5FnQSgHEcVLXUiPkPgcm5puBzgAHASOBNMaZJrY25GSMAMYJa63Mc5ycCd+e6558jDBcRa3HXGGNs+/UgRgA+x48YM13gl0Bhrnv9OcNYwbwH7M3z5eGG14OoAEQMVm2xEfm1iFyZ695+DlEI0g/lVasaUPVUUdisFIxjcIyZjsj0XPf08ws7A3Q6WHy+PCAsADGC67r5iNwp0CvX3fz8QgpF5E5F8lU9FWQAjBgc41SEna0L6Fn8gxGpkHD8NiwAAWEKnvNwAT2LgYpOBXDEhxHjEHRdR2BKrnsWF6qoKqoWa2P/0/C9zxoEmRwScdQRfGIEQfoCY3PdMQU0zFwBfD4feQUFFBYWUlBQQH5+HsY4WGsJBAK0tLRw9uxZWltbCYVCqCpGBDEGkfPXb1Z0jKj2BY77wtdKyJX6UcW1FlTpVVTE4MGDqRg9mrFjxzJq1CgGDxnCJZdcQnFxMfl5eYgxqLUEgkGaTp+mobGR2tpaampq+Pjjj9m1axcHDxzg5KlTWGtxHOe8E4YgAw1aAhz3eTk4LQEpPrd8V6zrUlBYyPiKCqbPmEFlZSXjxo2jdMAACgoL2xgXVjMd04reHxL9XiAQoKGhgd27d7Np0ybWrFnDlvffp/7YMVQVx3GS7l8Po1jES2aJ8RkUbjLIK4IUnCvG9+3Xj8rKSubOncvUqVMZWFoaiUOFQ7edmd4R7cd1JH8sIogICpw508TOnR/x+muv8crKlezcuZNgMHg+CKIF5VbgTTE+AzBbkP8SJK8nW3Vdl169ejFz5kx+8IMfMGXKFIqKijy9324xjcfYRIKQds91ui6CEcGqcri2lpWrVvH888/zwQcf4LouxuQsvdGK5Z8QVp8TAUSslQkTJvDggw9y6623UlxcHLVkEjExGXQUVuRaR3UlIiDC4cOHWfHiiyxbvpz9n3ySqwW7VS3/KEKVI0ZAGSVi5kp3Kco0YK0lPz+fb37zmyxdspTKadPw+/2otZ0Ylg4bknmnrTZF6VNczOQpU5g2bRrHjx9nz549uK4910IIAX8UpMYTAIwSkawLwFpLv379ePjhh3n44YcpHVhKJB6eDes97kjv5pkIBg0axE0zZ1JcXMyWrVtpbm4+l0IIofynCDUOPSQAa13KBpbxm8cfZ968eeTn5XmqKEvfT7Y2LiFLVSnIz+e6669n5IgRvPveezQ0NJyrdSE8A6jpkdastZQNLGPxb3/LHXfcgTGSEvOTGYcdKw2lm+fiXbeqGGOYc9ttLF++nIqKimic/hxAAG/8Z3PiqbX07duXRx99jDlz5nikagIrJUWmkcQ7KdOiilrLjBkzeHLpkwwbNgzbIW3YAxAJd9ikS3B8WhS/P48HH3yQ2+feHqEvPcYk22Z3lCbxvgLWdZk+YzqPPvoo/fr1I5Iw6SlE+p1VFaTW8o053+DeexfghJ2q9kSmwrh4kCTuZdKOqjJnzhwWLVqE4/hSeDN1VkU6bCKdz3SEWtdl5KhRPPTQQ/Tpc1GPRCm7UmOZtqYQDVcsmD+fmTfd1OV6kIUZrdBOBWVGgOLz+1mwYAHjxo3DJrmQdUdEMuoj21BrufiSS3jwxz9mwIABCQdShm1LZA6YbBDhupaJEycyd+7cNqWfDLEp3pdu/p0+N2JhrWXy5MncfvvtaA8vyKat8XRFoeT5/dz9rW9RWlqadXMztqW29+J5z+kKJOa7Igiwe/du6o4eRXrIL4j0NeOVxrqWsWPG8rVZs5LW+xHmpS/y7v/uru1Of4tgjKHu6FFW/OEPLF+2nD17dncSQCSEUlhQQCAY9JJHGXjQPhAk7UiMR8BNM2cyePDgmOmayFPN6qY0UhdiPAfOGEPz2bNUrV7Nb5csYePGjYRCoRivWFU9B7OsjDvvvJOvVlayY+dOnnjiCerq6roUQpx+RrZQ4YvcSocxqkrv3r254YYbMMYk7UUmEkyqqitTU1aMwVrLO+++y9IlS1i5ahWnT5/GMSaG+a7rUlRUxM2zZ3P//QuZNGkiPr+fr82aRWNjI4899liXAuhqIPo0+pAiKYpB1TJ06FCuuOKKTuqnqxBAOoxtfy8dQXVUN4hw8OBBnn32WZ5/7jkO1dZijGmXrFGs9UIV1193PfcvvJ+bb76Z3kVFXlGA62IchzFjxsT4PEnzDjQ8A9KHtcrll19O/5KShBsQOjKkO8GkGtPphsgYH0fwqr9PnzrFX//6V5YsXcrWLVuwHdKVEXVz2WWXMW/ePO6++24GlZVhw9fTV9id2JGZAESEyysuJ7+gICnbPxkmZqJW4r0bFYIxhEIh1m/YwOLFi6mqqqK5uRnHcby6KIgWCPS96CLmzJnDfT/6ERMmTEAgyvgsQbJiBTmOw6XDLu3EjHNdqRMvWd8+R4wINTU1LF++jBdfXMHRo0dxHBMz6q3r4s/Lo3LqVBYuWsQNM2ZQUFDgqRuyY+7Ggy8Thvl9Pvr375+QGYmQySKazHehzaxsbGjg5T/9iaeeeoqdO3aASCd1o6pcPmYMC+bP5/a5cykpKWkr/uqhvkbga+t46m6R4/NRWJC4kCKRcLNJTFyHzBgCgQBr165l8eLFrF27lkAgEJtsUcV1XUr69+euu+5i/vz5jBo1Knq9a8pj208HUTO0bfFLY2npUBrY0cmJdz0VpibzXMz/w+UoO3fu5KmnnuLll1+moaHB0/MdzMqCggJm33gjixYuZMrUqZ3y1Mm2nelgymANEEKuS3Pz2eiVjsxPd/qm4tFGy0+Moa6ujhUrVrBs2TL27Pa82Bh1Yy2IcNVVV3Hfffdx25w5XNS3L9Z1k0rCZFI8kAjt1oDUPxsKhag/Vp8SAzsKJ901qL1103zmDG+8+SZLlixhw4YNnhcbx6wsKyvj23ffzT33fJ9Lh12KhtVNvAW2K9WZFSGEP5CRFeS6LgcOHEiLcR2J6ti3ZDJdYgzH6uv5yU9/yksvvURTU1NcddOrVy9mz57NA4sWMXHSJM9xSrDAxgvwdd2XNJVQuKF2i3Aa31Clurqa1pYW/N4pKgmZ1b6ryYahu6x6w1MpT//udzz33HMAndSNGOGaa65h4cKFXjFY72KsdaPV1x1VSrwjbTr+nZi69OCLNJzOZ4wxfLRzJ3V1dQwpL48G4xIRljxRSdwX4djx46xatSpaBR19T5WyQYO45557+M63v015eTlWFde2WTdd9SPRjIj3bLrsj7yXUbBbRDhw8CDbt2+PCUa1H+ldhY4Tdb475qvXOC0tLTSdPt2pbavK2LFjueOOOygfOtSrO9X0x3B360E6yEpSXkQ4c+YMVVVVnRazjgTGyzsnsqeTClmocnG/fowcNSqqUiJwjGHNmjXcdtscnn76aRobGjCO0ynYmEj1dMe0bCA6AzL9qIjwxhtv8Mknn0QXv64WsURpxWSZ0L7Os6ioN/feey/l5eUEQ6GYfQSqyo4dO3nggQe48847ef311wkEPWesq8hqoqBg1tOh4Q+0qw1lriAplyaKCI2NjQwZMoTJk6/3nLPU+5EesaoMHzGCq6++mpMnTnKo9hCtra1tA0G8irw9NTX87W+vs3//foYNG8aA0lJM2Gnrql9dxX8iVti2bdtYuXJlqmxzgZfoXJybugDAixQeOXyYmTO/xsUXXwztSs6zge5mxPDhw7nllluouPxyamtrOXLkSEyq0BhDS0srmzdvpqqqitbWVkaOHEmfPn0yajcTAajykgjZEYCIUFdfT15eHl+trDzn9faqSl5eHuPHj2f2rFn069ePmpoaTjQ2QnjHTDQ419jI2rVr2bBhA336FHPZsOHk5+V1WqTbW3KJqDGZzADlJbIlgDAbqK6uZsKECYyuqIjZeJEsuh1xSQiiuLiYKVOnUjltGq2BAHv37uXs2bMxaglg/4EDrF5dxe7duykvL6esrMw7JynOTp1EqioTAUhkBpgsCSBiEVVXV1M5bRol/fvnZA9vZNSWlZVx08yZjB83niNHjlBbW+tZau3UUiAQYNu2bVRVVdHU1MTIkSPpe9FFsXQlopfEKiiJgRdPBWW+Q8YYw+HDhzl44ACVlZX0Li5OqVArq4JQxefzMWbMGGbPmkX//v3Zu7eGhuPHO6mlkydPsm7dOt5+ex1FvYsYftllFBTkd2lQZLgGhGgvAIFRRmQuWdigISLs2rWLuqNH+crUqfQqKsrJTIiMQqtK76Iirrv+eqZPn4HrutTU1NDc3NxJLR06dIiqqio+/vgjBg8ewqBBgzwPW9vClTE55kwEAC8JHdaAbAgAvHT/hx/u4NChQ0y69lr6XtQzxbpdMT6mP+HrA0pLufHGG7n6qquoq6vj0MGDMbszjTGEgkE+/HAHVatX09jYyMiRI+jbt1/0O+3biQhg1cqVqTppbswM0Az8gPhMEFBl+4fb+WjnR0ycNImSkpJOQugJW6krH0JV8TkOoysquOXrX8eq8s4778TmAsJq6dTp06xfv551b71FQWEhI4YPp6CwMMbEFmPYvt2bASmOL1fCVlBWinPjc0IQMbz597/z/vvvdzJNeyp531VgLTJqg8Eg72/ezKZNmxKmH014++rm999nwYIFfPd732Pjhg1YVa9cMUxOIBDApnGKemR1ySgh020j1jJg4EDGjhnTaTFOFPpNBcnmDcBjvKqya9culi9fzooVK6ivr+9217zjOLS0tPCXv/yFjRs38r3vfpd58+YxpLycxsYG3njjTVzXTXX3vXc6vGpbTjj7yTawaqkYPdrbd9XFHO2x6oiwOnFdlz27d/Pyyy+z4sUX2bNnT6fqiC6/F3720yNHeOSXv+S111/numuvZU/NHt566y0cJ62YpopI5tXR3eGaa66huE+fpOrsTbiGR8Ph4+6OKWh/P5Ibjp4VocrJEyfZunULr7zyCq+99jr79u2N7oxMFjE5jPB7W7ZsYfPmzVHBpDFwJVKb1YMqSCkoKOTa665DRIjH/o6lJHV1dZw6eZLSgQPpXVQUZ4QmjpmqtbS0tFBfX8/H1dVs2LCBtWvXsm3bNk6cOBG1+U0WwiSmQ/FuJmg3A7KrgqxVBg4cyIQJExI6YwrRwzT+d80afvHvv2Df3n0MHz6c0RUVjBgxgvLyckpKSujTpw/5+fnRcEEg0Mrp0000HD/O4cOH2btvH7t37WLPnhoOH6mlqemMd4BTh8qIVNHTxnOPqSBrLePGjWPw4MFxrYRIXf6Jkyd55plneOKJJ/j0008xIuzfv5//WbMGYwx+v5/8vDzy8vPx+/1eGFmVYChEoLWV1kCAYDAYtWYi1ksOT0JJClnbIZMIxhiuu/ZaevXqhe2YLQvr6W3bt/OLn/+cVa++GnOOj9OhqqG5+SxnmpvjExL+ls+XHVJ6qmyyI9pt0OgB7R92/ydOmtSZQGNobWnhT3/+M4888gjV1dWdNkTE40qqexcyYcy5hFcVIQQFsrYdUFUZOvRSxowZ0+b9ChjjcGD/AX7161/xwgsvcOZM0zk9vepcje4kYEU0FK4LMgg0AUEgK0eWWWu58qorvX224cyUay3//fc3+dm//YxNmzaF9XTOjw7LETSgoqcBfGFz9Biqp/B+AyVjGGP40pe+RF6edwDX8ePHWbZsGUuXLOVo3dGcndl2Hoz8CE4Bx0G8XZLAMUGPAIOz8XUBtm7dSnV1NUc//ZTfPP44q1evJhQKZZX5qVZRp1L53MPCOqzIcQBx/H6s4zeOG/w9qt/JVguO41BaWsqZM2dobGzMqVmYi107XUHRZ92Q+33HcaxxbRAnFLSqvJ3Nfrquy6HaQ5w4cSLnNvn5xHw8Y2e9z+ez6roYXPCMPNkA1GazJSPn9xHCOcIhYL2iWMKlia66hGyoBlib6959AbDGVXdvxDz3dIMKjjFB4A94JukF9AyaVPWPDiYUiax65wVZ7+Rx1+pbgryR615+jlGFsg4V3KD384bR1dF6R783W3SJovVpN3EBiVBv1S5V0WakzSxov5EKBKzrHvI5/mLQr9AzefMvIlTgCVfsC4KodduiPrFekSqO41NV/RDR8YKMynXPPydYbdX9V4Em68YaxXHcUsXnOM0i8gHoFJALvyuTEXQbsACRfdi2aogI4sYFXCz5Tn6dxW7H+z3JklyT8dmEVqP8EHjPqiWpH/P03gPXDVFQVHjQdd2twJe58AtLKUK3qfLDPMf/dsANJnTHu4yMBUNB/CbvoMVdB1wqyEguLMzdwSpaBTrfOOa9VjfYZaal69CkgqshHOPUo7whQgvIGKB3rqk8T3FM0cWKPiQi+2zQ7bZkManYsLcP1zQLss6qXQ/0FpGhQH6uKT5P0AT6qqL/ovCiwGk3lNzBHympE38vHzZgAQpRmQzchTBDkCF84X5vXi1wRJU1wAqUdara7Mv3EWgJJP2VtPW5cQTAD3KZQaaoMBUYJzAE7yex8gETPQswk5hwok3E8c7HyehIxna1UW0ldwpY0ABwWr2I8Q5gParrUfYgBFw3vZR6VhbUcIm7I2ixMaYUpUSFvqJSECWhu15owpMAujv1oKtn44kutQNbvFOeW0FPAPWqWq/KSRFcXM1eJcMFXMAXEv8PadU3uOfkdEYAAAAASUVORK5CYII="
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
        # OpenChatCut's app icon (public/openchatcut-icon.png in its repository, AGPL-3.0, (c) its authors),
        # the one its own README shows; used only to name the project, see the README's licence note.
        return f'<image x="{cx-24}" y="{cy-26}" width="48" height="48" href="data:image/png;base64,{OCC_ICON}"/>'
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
