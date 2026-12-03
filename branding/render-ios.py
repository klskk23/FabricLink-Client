#!/usr/bin/env python3
"""Renders the iOS icons from the glyph in glyph.svg (axis-aligned strokes, so
pixel coverage is computed exactly; no rasteriser needed):
  ios/App/Assets.xcassets/AppIcon.appiconset/icon-1024.png  full-bleed tile (iOS masks it)
  ios/App/Assets.xcassets/Brand.imageset/brand.png         rounded tile for the app (256 px)
"""
import struct, zlib, os

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
PATH = "M18 38H53M71 38H82M18 62H29M47 62H82M38 18V29M38 47V82M62 18V53M62 71V82"
STROKE = 12
BG = (0x1F, 0x4E, 0x79)
FG = (0xFF, 0xFF, 0xFF)

def segments():
    import re
    out = []
    for m in re.finditer(r"M(\d+) (\d+)([HV])(\d+)", PATH):
        x, y, d, e = int(m[1]), int(m[2]), m[3], int(m[4])
        h = STROKE / 2
        out.append((x, y - h, e, y + h) if d == "H" else (x - h, y, x + h, e))
    return out

def overlap(a0, a1, b0, b1):
    return max(0.0, min(a1, b1) - max(a0, b0))

def render(size, rounded):
    tile = size * (200 / 240) / 100  # px per glyph unit (glyph box at 200/240 of the tile)
    off = (size - 100 * tile) / 2
    rects = [(off + x0 * tile, off + y0 * tile, off + x1 * tile, off + y1 * tile) for x0, y0, x1, y1 in segments()]
    radius = size * 0.225
    rows = []
    for py in range(size):
        row = bytearray([0])
        for px in range(size):
            cov = sum(overlap(px, px + 1, r[0], r[2]) * overlap(py, py + 1, r[1], r[3]) for r in rects)
            cov = min(1.0, cov)
            alpha = 1.0
            if rounded:  # corner coverage by 4x4 supersampling
                cx = min(max(px + 0.5, radius), size - radius)
                cy = min(max(py + 0.5, radius), size - radius)
                if (px + 0.5 - cx) ** 2 + (py + 0.5 - cy) ** 2 > (radius - 2) ** 2:
                    n = 0
                    for sy in range(4):
                        for sx in range(4):
                            x, y = px + (sx + 0.5) / 4, py + (sy + 0.5) / 4
                            ccx = min(max(x, radius), size - radius)
                            ccy = min(max(y, radius), size - radius)
                            n += (x - ccx) ** 2 + (y - ccy) ** 2 <= radius ** 2
                    alpha = n / 16
            c = [round(BG[i] + (FG[i] - BG[i]) * cov) for i in range(3)]
            row += bytes(c + ([round(alpha * 255)] if rounded else []))
        rows.append(bytes(row))
    return png(size, rows, 6 if rounded else 2)

def png(size, rows, color_type):
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", size, size, 8, color_type, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(b"".join(rows), 9)) + chunk(b"IEND", b"")

def write(rel, data):
    p = os.path.join(ROOT, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    open(p, "wb").write(data)

assets = "ios/App/Assets.xcassets"
write(f"{assets}/Contents.json", b'{\n  "info" : { "author" : "xcode", "version" : 1 }\n}\n')
write(f"{assets}/AppIcon.appiconset/icon-1024.png", render(1024, False))
write(f"{assets}/AppIcon.appiconset/Contents.json", b'''{
  "images" : [
    { "filename" : "icon-1024.png", "idiom" : "universal", "platform" : "ios", "size" : "1024x1024" }
  ],
  "info" : { "author" : "xcode", "version" : 1 }
}
''')
write(f"{assets}/Brand.imageset/brand.png", render(256, True))
write(f"{assets}/Brand.imageset/Contents.json", b'''{
  "images" : [ { "filename" : "brand.png", "idiom" : "universal" } ],
  "info" : { "author" : "xcode", "version" : 1 }
}
''')
write(f"{assets}/AccentColor.colorset/Contents.json", b'''{
  "colors" : [
    { "color" : { "color-space" : "srgb", "components" : { "red" : "0x33", "green" : "0x61", "blue" : "0x8E", "alpha" : "1.000" } }, "idiom" : "universal" },
    { "appearances" : [ { "appearance" : "luminosity", "value" : "dark" } ],
      "color" : { "color-space" : "srgb", "components" : { "red" : "0x9F", "green" : "0xCA", "blue" : "0xFC", "alpha" : "1.000" } }, "idiom" : "universal" }
  ],
  "info" : { "author" : "xcode", "version" : 1 }
}
''')
print("ok")
