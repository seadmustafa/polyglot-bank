"""A tiny, dependency-free SVG kit for Polyglot Bank's README diagrams.

Every diagram is drawn twice, in a light and a dark theme, from the same code. Output is
deterministic (no timestamps, no randomness), so CI can re-render and fail on any drift.
Icons are read from the vendored Simple Icons files in ../icons; nothing is fetched at runtime.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from html import escape
from pathlib import Path

ICONS = Path(__file__).resolve().parent.parent / "icons"
FONT = "Inter, 'Segoe UI', -apple-system, BlinkMacSystemFont, Helvetica, Arial, sans-serif"
MONO = "'JetBrains Mono', 'SFMono-Regular', Menlo, Consolas, monospace"


@dataclass(frozen=True)
class Theme:
    name: str
    bg: str
    panel: str
    card: str
    border: str
    text: str
    muted: str
    faint: str
    shadow: str
    tint: float  # opacity of accent tints


LIGHT = Theme("light", "#FFFFFF", "#F5F7FB", "#FFFFFF", "#D9E0EA", "#0F172A", "#475569", "#94A3B8", "#0F172A", 0.08)
DARK = Theme("dark", "#0D1117", "#111827", "#161F2E", "#2B3648", "#E6EDF3", "#A3B1C2", "#64748B", "#000000", 0.14)

# One colour per concern ...
ACCENT = {
    "client": "#6366F1",
    "edge": "#0EA5E9",
    "core": "#10B981",
    "messaging": "#F59E0B",
    "data": "#3B82F6",
    "security": "#E11D48",
    "observability": "#F97316",
    "cicd": "#8B5CF6",
    "planned": "#F59E0B",
    "done": "#10B981",
}
# ... and one per language (their usual brand colours).
LANG = {
    "Go": "#00ADD8",
    "Rust": "#CE422B",
    "Java": "#E76F00",
    "Kotlin": "#7F52FF",
    "Python": "#3776AB",
    "TypeScript": "#3178C6",
}


def _mix(color: str, other: str, amount: float) -> str:
    a = [int(color[i:i + 2], 16) for i in (1, 3, 5)]
    b = [int(other[i:i + 2], 16) for i in (1, 3, 5)]
    return "#" + "".join(f"{round(x + (y - x) * amount):02X}" for x, y in zip(a, b))


def _luminance(color: str) -> float:
    def ch(v: int) -> float:
        c = v / 255
        return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4
    r, g, b = (int(color[i:i + 2], 16) for i in (1, 3, 5))
    return 0.2126 * ch(r) + 0.7152 * ch(g) + 0.0722 * ch(b)


def contrast(a: str, b: str) -> float:
    la, lb = sorted((_luminance(a), _luminance(b)), reverse=True)
    return (la + 0.05) / (lb + 0.05)


def readable(color: str, bg: str, ratio: float = 4.5) -> str:
    """Darken (on light) or lighten (on dark) an accent until it meets WCAG AA on bg."""
    target = "#000000" if _luminance(bg) > 0.4 else "#FFFFFF"
    step = 0.0
    out = color
    while contrast(out, bg) < ratio and step < 1:
        step += 0.05
        out = _mix(color, target, step)
    return out


def text_width(text: str, size: float, bold: bool = False) -> float:
    """Approximate rendered width of sans-serif text; good enough for layout."""
    narrow = sum(1 for c in text if c in "ilI.,:;|!'() ")
    wide = sum(1 for c in text if c in "mwMW@")
    base = len(text) - narrow - wide
    return size * (0.56 * base + 0.3 * narrow + 0.82 * wide) * (1.06 if bold else 1.0)


def icon_path(name: str) -> str:
    svg = (ICONS / f"{name}.svg").read_text()
    match = re.search(r'<path d="([^"]+)"', svg)
    if not match:
        raise ValueError(f"icon {name} has no path")
    return match.group(1)


class Canvas:
    def __init__(self, width: int, height: int, theme: Theme, title: str, desc: str) -> None:
        self.w, self.h, self.t = width, height, theme
        self.title, self.desc = title, desc
        self.defs: list[str] = []
        self.body: list[str] = []
        self.markers: set[str] = set()
        self.defs.append(
            '<filter id="shadow" x="-10%" y="-10%" width="120%" height="140%">'
            f'<feDropShadow dx="0" dy="2" stdDeviation="3" flood-color="{theme.shadow}" '
            f'flood-opacity="{0.10 if theme.name == "light" else 0.45}"/></filter>'
        )

    # -- primitives -------------------------------------------------------------------------
    def add(self, element: str) -> None:
        self.body.append(element)

    def text(self, x: float, y: float, s: str, size: float = 12, color: str | None = None,
             weight: int = 400, anchor: str = "start", mono: bool = False, opacity: float = 1) -> None:
        fill = color or self.t.text
        if fill.upper() not in {self.t.text.upper(), self.t.muted.upper(), "#FFFFFF"}:
            fill = readable(fill, self.t.panel)
        family = MONO if mono else FONT
        op = f' opacity="{opacity}"' if opacity != 1 else ""
        self.add(
            f'<text x="{x:.1f}" y="{y:.1f}" font-family="{family}" font-size="{size}" '
            f'font-weight="{weight}" fill="{fill}" text-anchor="{anchor}"{op}>{escape(s)}</text>'
        )

    def rect(self, x: float, y: float, w: float, h: float, r: float = 10, fill: str = "none",
             stroke: str = "none", sw: float = 1, dash: str | None = None, opacity: float = 1,
             shadow: bool = False) -> None:
        d = f' stroke-dasharray="{dash}"' if dash else ""
        f = ' filter="url(#shadow)"' if shadow else ""
        op = f' fill-opacity="{opacity}"' if opacity != 1 else ""
        self.add(
            f'<rect x="{x:.1f}" y="{y:.1f}" width="{w:.1f}" height="{h:.1f}" rx="{r}" '
            f'fill="{fill}"{op} stroke="{stroke}" stroke-width="{sw}"{d}{f}/>'
        )

    def icon(self, name: str, x: float, y: float, size: float, color: str) -> None:
        scale = size / 24
        self.add(
            f'<path transform="translate({x:.1f} {y:.1f}) scale({scale:.4f})" '
            f'd="{icon_path(name)}" fill="{color}"/>'
        )

    def glyph(self, kind: str, x: float, y: float, size: float, color: str) -> None:
        """Simple built-in glyphs for things without a brand icon."""
        s = size
        if kind == "db":
            rx, ry = s * 0.42, s * 0.14
            cx = x + s / 2
            self.add(
                f'<g fill="none" stroke="{color}" stroke-width="1.6">'
                f'<ellipse cx="{cx:.1f}" cy="{y + ry + 1:.1f}" rx="{rx:.1f}" ry="{ry:.1f}"/>'
                f'<path d="M{cx - rx:.1f} {y + ry + 1:.1f} v{s * 0.62:.1f} a{rx:.1f} {ry:.1f} 0 0 0 {2 * rx:.1f} 0 v{-s * 0.62:.1f}"/>'
                f'<path d="M{cx - rx:.1f} {y + ry + 1 + s * 0.31:.1f} a{rx:.1f} {ry:.1f} 0 0 0 {2 * rx:.1f} 0"/></g>'
            )
        elif kind == "shield":
            self.add(
                f'<path transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})" fill="none" stroke="{color}" '
                f'stroke-width="2" d="M12 2 4 5v6c0 5 3.4 9.4 8 11 4.6-1.6 8-6 8-11V5z M9 12l2 2 4-4"/>'
            )
        elif kind == "browser":
            self.add(
                f'<g transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})" fill="none" stroke="{color}" stroke-width="2">'
                f'<rect x="2" y="4" width="20" height="16" rx="3"/><path d="M2 9h20"/>'
                f'<circle cx="5.5" cy="6.5" r=".6" fill="{color}"/><circle cx="8" cy="6.5" r=".6" fill="{color}"/></g>'
            )
        elif kind == "bolt":
            self.add(
                f'<path transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})" fill="{color}" '
                f'd="M13 2 4 14h6l-1 8 9-12h-6z"/>'
            )
        elif kind == "stack":
            self.add(
                f'<g transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})" fill="none" stroke="{color}" stroke-width="2">'
                f'<path d="M12 3 2 8l10 5 10-5z"/><path d="M2 13l10 5 10-5"/><path d="M2 18l10 5 10-5"/></g>'
            )
        elif kind == "play":
            self.add(
                f'<g transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})">'
                f'<circle cx="12" cy="12" r="10" fill="none" stroke="{color}" stroke-width="2"/>'
                f'<path d="M10 8l6 4-6 4z" fill="{color}"/></g>'
            )
        elif kind == "lock":
            self.add(
                f'<g transform="translate({x:.1f} {y:.1f}) scale({s / 24:.4f})" fill="none" stroke="{color}" stroke-width="2">'
                f'<rect x="4" y="11" width="16" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></g>'
            )
        else:
            raise ValueError(kind)

    def pill(self, x: float, y: float, s: str, color: str, size: float = 12, solid: bool = False,
             anchor: str = "start") -> float:
        w = text_width(s, size, bold=True) + 14
        h = size + 8
        left = x - w / 2 if anchor == "middle" else (x - w if anchor == "end" else x)
        if solid:
            color = readable(color, "#FFFFFF")
            self.rect(left, y - h + 4, w, h, r=h / 2, fill=color)
            self.text(left + w / 2, y, s, size, "#FFFFFF", 700, "middle")
        else:
            self.rect(left, y - h + 4, w, h, r=h / 2, fill=color, opacity=self.t.tint + 0.06,
                      stroke=color, sw=0.8)
            self.text(left + w / 2, y, s, size, color, 700, "middle")
        return w

    def marker(self, color: str) -> str:
        mid = "m" + color.strip("#")
        if mid not in self.markers:
            self.markers.add(mid)
            self.defs.append(
                f'<marker id="{mid}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" '
                f'markerHeight="7" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{color}"/></marker>'
            )
        return mid

    def arrow(self, points: list[tuple[float, float]], color: str, dashed: bool = False,
              label: str | None = None, at: tuple[float, float] | None = None, width: float = 1.6,
              both: bool = False) -> None:
        mid = self.marker(color)
        d = "M" + " L".join(f"{x:.1f} {y:.1f}" for x, y in points)
        dash = ' stroke-dasharray="6 5"' if dashed else ""
        start = f' marker-start="url(#{mid})"' if both else ""
        self.add(
            f'<path d="{d}" fill="none" stroke="{color}" stroke-width="{width}" stroke-linejoin="round"'
            f'{dash} marker-end="url(#{mid})"{start}/>'
        )
        if label and at:
            self.edge_label(at[0], at[1], label, color)

    def edge_label(self, x: float, y: float, s: str, color: str) -> None:
        w = text_width(s, 12) + 12
        self.rect(x - w / 2, y - 10, w, 20, r=6, fill=self.t.panel, stroke=color, sw=0.8)
        self.text(x, y + 4, s, 12, color, 600, "middle")

    # -- composites ----------------------------------------------------------------------------
    def zone(self, x: float, y: float, w: float, h: float, label: str, color: str) -> None:
        self.rect(x, y, w, h, r=14, fill=color, opacity=self.t.tint * 0.7, stroke=color, sw=1, dash="2 4")
        self.text(x + 14, y + 20, label if ".yml" in label else label.upper(), 12, color, 800)

    def card(self, x: float, y: float, w: float, h: float, title: str, subtitle: str = "",
             lines: tuple[str, ...] = (), icon: str | None = None, glyph: str | None = None,
             accent: str = "#64748B", planned: str | None = None, store: str | None = None) -> None:
        t = self.t
        self.rect(x, y, w, h, r=12, fill=t.card, stroke=accent if not planned else t.border,
                  sw=1.4 if not planned else 1.2, dash="5 4" if planned else None, shadow=True)
        self.rect(x, y + 10, 4, h - 20, r=2, fill=accent)
        # icon tile
        self.rect(x + 14, y + 12, 32, 32, r=8, fill=accent, opacity=t.tint + 0.08)
        if icon:
            self.icon(icon, x + 20, y + 18, 20, accent)
        elif glyph:
            self.glyph(glyph, x + 20, y + 18, 20, accent)
        self.text(x + 56, y + 27, title, 14, t.text, 700)
        if subtitle:
            self.text(x + 56, y + 42, subtitle, 12, accent, 600)
        cy = y + 64
        for line in lines:
            self.text(x + 14, cy, line, 12, t.muted)
            cy += 17
        if store:
            self.glyph("db", x + 14, y + h - 24, 14, t.faint)
            self.text(x + 34, y + h - 13, store, 12, t.muted, 500)
        if planned:
            pill_w = text_width(planned, 11, bold=True) + 14
            if 56 + text_width(title, 14, bold=True) + pill_w + 20 < w:
                self.pill(x + w - 10, y + 22, planned, ACCENT["planned"], 11, anchor="end")
            elif store or lines:
                self.pill(x + w - 10, y + h - 10, planned, ACCENT["planned"], 11, anchor="end")

    def heading(self, x: float, y: float, title: str, subtitle: str = "") -> None:
        self.text(x, y, title, 20, self.t.text, 800)
        if subtitle:
            self.text(x, y + 22, subtitle, 13, self.t.muted)

    def render(self) -> str:
        t = self.t
        head = (
            f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.w}" height="{self.h}" '
            f'viewBox="0 0 {self.w} {self.h}" role="img" aria-labelledby="t d">'
            f'<title id="t">{escape(self.title)}</title><desc id="d">{escape(self.desc)}</desc>'
            f'<defs>{"".join(self.defs)}</defs>'
            f'<rect width="{self.w}" height="{self.h}" rx="18" fill="{t.panel}" stroke="{t.border}"/>'
        )
        return head + "".join(self.body) + "</svg>\n"


def legend(c: Canvas, x: float, y: float, items: list[tuple[str, str, str]]) -> None:
    """items: (kind, colour, label); kind is 'swatch', 'solid', 'dashed' or 'planned'."""
    cx = x
    for kind, color, label in items:
        if kind == "swatch":
            c.rect(cx, y - 10, 12, 12, r=3, fill=color)
            cx += 18
        elif kind in ("solid", "dashed"):
            c.arrow([(cx, y - 4), (cx + 26, y - 4)], color, dashed=kind == "dashed", width=1.6)
            cx += 34
        elif kind == "planned":
            c.rect(cx, y - 12, 22, 14, r=4, fill="none", stroke=color, sw=1.2, dash="4 3")
            cx += 28
        c.text(cx, y, label, 12, c.t.muted, 500)
        cx += text_width(label, 12) + 18
