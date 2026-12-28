#!/usr/bin/env python3
"""Writes BeamOver's glyph (a dot of light and the beam it throws over to the other side) into every icon of the project.

  python3 branding/icon.py        (from the project folder)

Change the shape here, never in the generated files.
"""
import math
import re

ARC = [(258, 676), (314, 262), (702, 262), (774, 612)]
START = 0.15  # the beam begins a little way off the dot
NARROW, WIDE = 56, 130
HEAD = [(668, 596), (880, 565), (799, 786)]
HEAD_ROUND = 20
DOT, DOT_RADIUS = (258, 716), 76
SHIFT = (-29, -55)  # centers the glyph in the 1024 canvas
WHITE, BLACK = "#FFFFFF", "#000000"


def point(t):
    u = 1 - t
    return tuple(u**3 * a + 3 * u * u * t * b + 3 * u * t * t * c + t**3 * d for a, b, c, d in zip(*ARC))


def direction(t):
    u = 1 - t
    x, y = (u * u * (b - a) + 2 * u * t * (c - b) + t * t * (d - c) for a, b, c, d in zip(*ARC))
    length = math.hypot(x, y)
    return x / length, y / length


class Path:
    """SVG path data in absolute M, L, C and Z, after an affine map (scale, dx, dy)."""

    def __init__(self, scale=1.0, dx=0.0, dy=0.0, digits=1):
        self.map, self.digits, self.out, self.box = (scale, dx, dy), digits, [], []

    def _add(self, command, *points):
        scale, dx, dy = self.map
        mapped = [(x * scale + dx, y * scale + dy) for x, y in points]
        self.box += mapped
        self.out.append(command + " ".join(f"{x:.{self.digits}f},{y:.{self.digits}f}" for x, y in mapped))

    def move(self, p): self._add("M", p); self.at = p
    def line(self, p): self._add("L", p); self.at = p
    def curve(self, a, b, p): self._add("C", a, b, p); self.at = p
    def close(self): self.out.append("Z")

    def turn(self, center, angle):
        """Circular arc around center, from the current point, in steps of at most 90 degrees."""
        steps = math.ceil(abs(angle) / (math.pi / 2) - 1e-9)
        step = angle / steps
        k = 4 / 3 * math.tan(step / 4)
        for _ in range(steps):
            x, y = self.at[0] - center[0], self.at[1] - center[1]
            c, s = math.cos(step), math.sin(step)
            ex, ey = x * c - y * s, x * s + y * c
            cx, cy = center
            self.curve((cx + x - k * y, cy + y + k * x), (cx + ex + k * ey, cy + ey - k * ex), (cx + ex, cy + ey))

    def __str__(self): return "".join(self.out)


def dot(path, weight=1.0, light=1.0):
    r = DOT_RADIUS * light
    path.move((DOT[0] + r, DOT[1]))
    path.turn(DOT, 2 * math.pi)
    path.close()


def beam(path, weight=1.0, pieces=8):
    """The widening beam as an outline: strokes can neither taper nor be part of an SF Symbol."""
    def edge(t, side):
        (x, y), (dx, dy) = point(t), direction(t)
        half = (NARROW + (WIDE - NARROW) * (t - START) / (1 - START)) * weight / 2
        return x - dy * half * side, y + dx * half * side

    def tangent(t, side):
        a, b = max(START, t - 1e-4), min(1, t + 1e-4)
        (x0, y0), (x1, y1) = edge(a, side), edge(b, side)
        return (x1 - x0) / (b - a), (y1 - y0) / (b - a)

    def along(ts, side):
        for a, b in zip(ts, ts[1:]):
            (x0, y0), (x1, y1), (u0, v0), (u1, v1) = edge(a, side), edge(b, side), tangent(a, side), tangent(b, side)
            third = (b - a) / 3
            path.curve((x0 + u0 * third, y0 + v0 * third), (x1 - u1 * third, y1 - v1 * third), (x1, y1))

    ts = [START + (1 - START) * i / pieces for i in range(pieces + 1)]
    path.move(edge(START, -1))
    along(ts, -1)
    path.turn(point(1), math.pi)
    along(ts[::-1], 1)
    path.turn(point(START), math.pi)
    path.close()


def head(path, weight=1.0):
    r = HEAD_ROUND * weight
    corners = HEAD
    n = len(corners)
    normals = []
    for i in range(n):
        (x0, y0), (x1, y1) = corners[i], corners[(i + 1) % n]
        length = math.hypot(x1 - x0, y1 - y0)
        normals.append(((y1 - y0) / length, -(x1 - x0) / length))
    path.move((corners[0][0] + normals[0][0] * r, corners[0][1] + normals[0][1] * r))
    for i in range(n):
        corner, normal, following = corners[(i + 1) % n], normals[i], normals[(i + 1) % n]
        path.line((corner[0] + normal[0] * r, corner[1] + normal[1] * r))
        angle = math.atan2(normal[0] * following[1] - normal[1] * following[0], normal[0] * following[0] + normal[1] * following[1])
        path.turn(corner, angle)
    path.close()


def svg(parts, color, size=1024):
    body = "".join(f'\n  <path d="{part}" fill="{color}"/>' for part in parts)
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 {size} {size}">{body}\n</svg>\n'


def draw(*shapes, **placement):
    path = Path(**placement)
    for shape, options in shapes:
        shape(path, **options)
    return path


def write(name, text):
    with open(name, "w", encoding="utf-8") as file:
        file.write(text)
    print(name)


def replace(name, pattern, text):
    with open(name, encoding="utf-8") as file:
        old = file.read()
    new, count = re.subn(pattern, lambda _: text, old, flags=re.S)
    assert count == 1, (name, count)
    write(name, new)


def vector(size, scale, dx, dy, note=""):
    path = draw((dot, {}), (beam, {}), (head, {}), scale=scale, dx=dx, dy=dy, digits=2)
    return (f'{note}<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="{size}dp" android:height="{size}dp" '
            f'android:viewportWidth="{size}" android:viewportHeight="{size}">\n'
            f'    <path android:fillColor="#FFFFFF" android:pathData="{path}" />\n</vector>\n')


def center():
    box = draw((dot, {}), (beam, {}), (head, {})).box
    xs, ys = [x for x, _ in box], [y for _, y in box]
    return (min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2


WEIGHTS = {"Ultralight": 0.26, "Thin": 0.34, "Light": 0.46, "Regular": 0.6, "Medium": 0.72, "Semibold": 0.84, "Bold": 0.96, "Heavy": 1.1, "Black": 1.24}
SCALES = {"S": (0.1457, 696.0), "M": (0.183, 1126.0), "L": (0.2345, 1556.0)}
CAP_HEIGHT = 70.459


def symbol():
    """SF Symbol template: every weight and scale as outlines."""
    guides, symbols = [], []
    for scale_name, (scale, baseline) in SCALES.items():
        for name, y in (("Baseline", baseline), ("Capline", baseline - CAP_HEIGHT)):
            guides.append(f'  <line id="{name}-{scale_name}" style="fill:none;stroke:#27AAE1;opacity:1;stroke-width:0.577;" x1="263" x2="3036" y1="{y:.3f}" y2="{y:.3f}"/>')
        for column, (weight_name, weight) in enumerate(WEIGHTS.items()):
            shapes = ((dot, {"light": 0.7 + 0.3 * weight}), (beam, {"weight": weight}), (head, {"weight": weight}))
            box = draw(*shapes, scale=scale).box
            left, right = min(x for x, _ in box), max(x for x, _ in box)
            top, bottom = min(y for _, y in box), max(y for _, y in box)
            x, y = 400 + 300 * column, baseline - CAP_HEIGHT / 2
            path = draw(*shapes, scale=scale, dx=x - left, dy=y - (top + bottom) / 2, digits=3)
            for side, at in (("left", x), ("right", x + right - left)):
                guides.append(f'  <line id="{side}-margin-{weight_name}-{scale_name}" style="fill:none;stroke:#00AEEF;stroke-width:0.5;opacity:1.0;" '
                              f'x1="{at:.3f}" x2="{at:.3f}" y1="{baseline - 100:.3f}" y2="{baseline + 20:.3f}"/>')
            symbols.append(f'  <g id="{weight_name}-{scale_name}">\n   <path d="{path}"/>\n  </g>')
    label = 'style="stroke:none;fill:black;font-family:sans-serif;font-size:13;text-anchor:end;"'
    return "\n".join((
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">',
        '<svg version="1.1" xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="3300" height="2200">',
        ' <g id="Notes">',
        '  <rect height="2200" id="artboard" style="fill:white;opacity:1" width="3300" x="0" y="0"/>',
        f'  <text id="template-version" {label} transform="matrix(1 0 0 1 3036 1933)">Template v.3.0</text>',
        f'  <text id="descriptive-name" {label} transform="matrix(1 0 0 1 3036 1951)">BeamOverSymbol</text>',
        ' </g>', ' <g id="Guides">', *guides, ' </g>', ' <g id="Symbols">', *symbols, ' </g>', '</svg>', ''))


def main():
    placed = {"dx": SHIFT[0], "dy": SHIFT[1]}
    source, light = draw((dot, {}), **placed), draw((beam, {}), (head, {}), **placed)
    icon = "iosApp/BeamOver/AppIcon.icon/Assets/"
    write(icon + "source.svg", svg([source], WHITE))
    write(icon + "beam.svg", svg([light], WHITE))
    replace("docs/logo.svg", r'<g filter="url\(#shadow\)">.*?</g>',
            f'<g filter="url(#shadow)" fill="{WHITE}">\n    <path d="{source}"/>\n    <path d="{light}"/>\n  </g>')

    cx, cy = center()
    res = "androidApp/src/main/res/drawable/"
    launcher = vector(108, 0.0703, 54 - cx * 0.0703, 54 - cy * 0.0703)
    write(res + "ic_launcher_foreground.xml", launcher)
    write(res + "ic_launcher_monochrome.xml", launcher)
    write(res + "ic_tile.xml", vector(24, 0.0305, 12 - cx * 0.0305, 12 - cy * 0.0305))

    for folder in ("iosApp/BeamOver/Assets.xcassets", "iosApp/BeamOverControls/ControlAssets.xcassets"):
        write(folder + "/BeamOverSymbol.symbolset/BeamOverSymbol.svg", symbol())

    # As large as the system's menu bar symbols: about 12.5 pt of artwork in 20 x 16 pt.
    scale = 20 / 721
    bar = draw((dot, {"light": 0.82}), (beam, {"weight": 0.72}), (head, {"weight": 0.7}), scale=scale, dx=10 - cx * scale, dy=8 - cy * scale, digits=3)
    write("iosApp/BeamOverMac/MacAssets.xcassets/MenuBarGlyph.imageset/menubar-glyph.svg",
          f'<svg xmlns="http://www.w3.org/2000/svg" width="20" height="16" viewBox="0 0 20 16">\n  <path d="{bar}" fill="{BLACK}"/>\n</svg>\n')


main()
