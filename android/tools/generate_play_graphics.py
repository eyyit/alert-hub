#!/usr/bin/env python3
"""Generate Play-compliant PNG graphics for Home Alerts using Python stdlib only.

Outputs:
  - fastlane/metadata/android/en-US/images/icon.png (512x512, 32-bit RGBA)
  - fastlane/metadata/android/en-US/images/featureGraphic.png (1024x500, 24-bit RGB, no alpha)
"""

from __future__ import annotations

import math
import struct
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
IMG_DIR = ROOT / "fastlane" / "metadata" / "android" / "en-US" / "images"


def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(chunk_type + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def write_png(path: Path, width: int, height: int, raw_rows: bytes, *, rgba: bool) -> None:
    color_type = 6 if rgba else 2
    ihdr = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
    idat = zlib.compress(raw_rows, level=9)
    data = b"\x89PNG\r\n\x1a\n" + _png_chunk(b"IHDR", ihdr) + _png_chunk(b"IDAT", idat) + _png_chunk(b"IEND", b"")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def _clamp01(v: float) -> float:
    return 0.0 if v < 0.0 else (1.0 if v > 1.0 else v)


def _mix(dst: tuple[float, float, float, float], src: tuple[float, float, float], alpha: float) -> tuple[float, float, float, float]:
    a = _clamp01(alpha)
    if a <= 0.0:
        return dst
    dr, dg, db, da = dst
    out_a = a + da * (1.0 - a)
    if out_a <= 1e-6:
        return (0.0, 0.0, 0.0, 0.0)
    r = (src[0] * a + dr * da * (1.0 - a)) / out_a
    g = (src[1] * a + dg * da * (1.0 - a)) / out_a
    b = (src[2] * a + db * da * (1.0 - a)) / out_a
    return (r, g, b, out_a)


def _sdf_rounded_box(px: float, py: float, cx: float, cy: float, hx: float, hy: float, r: float) -> float:
    qx = abs(px - cx) - (hx - r)
    qy = abs(py - cy) - (hy - r)
    return math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r


def _bell_alpha(px: float, py: float, cx: float, cy: float, scale: float) -> float:
    # Normalized bell coordinates centered at (cx, cy)
    x = (px - cx) / scale
    y = (py - cy) / scale
    # Top finial knob
    d_knob = math.hypot(x, y + 0.56) - 0.09
    # Bell dome (upper semicircle + slightly flared body)
    d_dome = math.hypot(x, y + 0.16) - 0.31
    if y >= -0.16 and y <= 0.24:
        half_w = 0.31 + (y + 0.16) * 0.24
        d_body = max(abs(x) - half_w, -y - 0.16, y - 0.24)
    else:
        d_body = 1.0
    # Flared rim
    d_rim = _sdf_rounded_box(x, y, 0.0, 0.27, 0.48, 0.075, 0.075)
    # Clapper below rim
    d_clap = math.hypot(x, y - 0.43) - 0.115
    d = min(d_knob, d_dome, d_body, d_rim, d_clap)
    # Antialiased edge (~1.5 px feather)
    return _clamp01(0.5 - d * scale / 1.5)


def generate_icon(out_path: Path) -> None:
    w = h = 512
    slate_bg = (15.0, 23.0, 42.0)      # #0f172a
    card_bg = (30.0, 41.0, 59.0)       # #1e293b
    card_border = (51.0, 65.0, 85.0)   # #334155
    bell_col = (248.0, 250.0, 252.0)   # #f8fafc
    emerald = (16.0, 185.0, 129.0)     # #10b981
    emerald_dark = (15.0, 23.0, 42.0)
    rows = bytearray()
    for y in range(h):
        rows.append(0)
        py = y + 0.5
        for x in range(w):
            px = x + 0.5
            # Slight top-to-bottom slate gradient on rounded square
            grad = y / float(h - 1)
            bg_col = (slate_bg[0] + grad * 8.0, slate_bg[1] + grad * 10.0, slate_bg[2] + grad * 14.0)
            d_outer = _sdf_rounded_box(px, py, 256.0, 256.0, 256.0, 256.0, 96.0)
            col = _mix((0.0, 0.0, 0.0, 0.0), bg_col, 0.5 - d_outer / 1.5)

            # Inner elevated card
            d_card = _sdf_rounded_box(px, py, 256.0, 256.0, 200.0, 200.0, 64.0)
            col = _mix(col, card_border, (0.5 - d_card / 1.5) * 0.9)
            col = _mix(col, card_bg, 0.5 - (d_card + 3.0) / 1.5)

            # Subtle emerald radial glow behind bell
            dist_glow = math.hypot(px - 256.0, py - 246.0)
            if dist_glow < 170.0:
                glow = ((1.0 - dist_glow / 170.0) ** 2) * 0.18
                col = _mix(col, emerald, glow)

            # Crisp bell icon
            ba = _bell_alpha(px, py, 256.0, 258.0, 210.0)
            col = _mix(col, bell_col, ba)

            # Recovery status emerald badge (cutout ring + dot)
            d_badge = math.hypot(px - 344.0, py - 156.0)
            col = _mix(col, emerald_dark, 0.5 - (d_badge - 56.0) / 1.5)
            col = _mix(col, emerald, 0.5 - (d_badge - 42.0) / 1.5)

            # White check highlight inside emerald badge
            # Simple two-segment check mark SDF
            cx, cy = px - 344.0, py - 156.0
            def seg_dist(ax: float, ay: float, bx: float, by: float) -> float:
                vx, vy = bx - ax, by - ay
                wx, wy = cx - ax, cy - ay
                t = _clamp01((wx * vx + wy * vy) / (vx * vx + vy * vy))
                return math.hypot(cx - (ax + t * vx), cy - (ay + t * vy))
            d_chk = min(seg_dist(-16.0, 1.0, -4.0, 13.0), seg_dist(-4.0, 13.0, 18.0, -11.0)) - 5.2
            col = _mix(col, (255.0, 255.0, 255.0), 0.5 - d_chk / 1.3)

            rows.extend((
                int(max(0, min(255, round(col[0])))),
                int(max(0, min(255, round(col[1])))),
                int(max(0, min(255, round(col[2])))),
                int(max(0, min(255, round(col[3] * 255.0)))),
            ))
    write_png(out_path, w, h, bytes(rows), rgba=True)


def generate_feature_graphic(out_path: Path) -> None:
    w, h = 1024, 500
    slate_top = (15.0, 23.0, 42.0)     # #0f172a
    slate_bot = (23.0, 34.0, 56.0)
    card_bg = (30.0, 41.0, 59.0)       # #1e293b
    card_bd = (51.0, 65.0, 85.0)       # #334155
    bell_col = (248.0, 250.0, 252.0)   # #f8fafc
    emerald = (16.0, 185.0, 129.0)     # #10b981
    amber = (245.0, 158.0, 11.0)       # #f59e0b
    crimson = (239.0, 68.0, 68.0)      # #ef4444
    blue = (59.0, 130.0, 246.0)        # #3b82f6
    bar_light = (148.0, 163.0, 184.0)  # #94a3b8
    bar_dim = (71.0, 85.0, 105.0)      # #475569

    # Option E severity-rail abstract cards on the right side
    cards = [
        (510.0, 108.0, 430.0, 74.0, crimson, 0.90),
        (510.0, 206.0, 430.0, 74.0, amber, 0.85),
        (510.0, 304.0, 430.0, 74.0, emerald, 0.90),
        (510.0, 402.0, 430.0, 52.0, blue, 0.70),
    ]

    rows = bytearray()
    for y in range(h):
        rows.append(0)
        py = y + 0.5
        t = y / float(h - 1)
        bg = (
            slate_top[0] * (1.0 - t) + slate_bot[0] * t,
            slate_top[1] * (1.0 - t) + slate_bot[1] * t,
            slate_top[2] * (1.0 - t) + slate_bot[2] * t,
        )
        for x in range(w):
            px = x + 0.5
            col = (bg[0], bg[1], bg[2], 1.0)

            # Subtle dot grid in background
            gx = (x % 32) - 16
            gy = (y % 32) - 16
            if gx * gx + gy * gy <= 1:
                col = _mix(col, (148.0, 163.0, 184.0), 0.08)

            # Ambient emerald glow around left emblem
            dg = math.hypot(px - 260.0, py - 250.0)
            if dg < 260.0:
                col = _mix(col, emerald, ((1.0 - dg / 260.0) ** 2) * 0.22)

            # Left emblem rounded badge
            d_emb = _sdf_rounded_box(px, py, 260.0, 250.0, 132.0, 132.0, 44.0)
            col = _mix(col, card_bd, 0.5 - d_emb / 1.5)
            col = _mix(col, card_bg, 0.5 - (d_emb + 2.5) / 1.5)
            col = _mix(col, bell_col, _bell_alpha(px, py, 260.0, 252.0, 148.0))
            d_dot = math.hypot(px - 322.0, py - 182.0)
            col = _mix(col, slate_top, 0.5 - (d_dot - 35.0) / 1.5)
            col = _mix(col, emerald, 0.5 - (d_dot - 26.0) / 1.5)

            # Right-side stylized Option E alert cards (no rasterized text needed)
            for left, top, cw, ch, rail_col, rail_a in cards:
                cx, cy = left + cw / 2.0, top + ch / 2.0
                if abs(px - cx) > cw / 2.0 + 4.0 or abs(py - cy) > ch / 2.0 + 4.0:
                    continue
                d_c = _sdf_rounded_box(px, py, cx, cy, cw / 2.0, ch / 2.0, 14.0)
                if d_c < 2.0:
                    col = _mix(col, card_bd, 0.5 - d_c / 1.5)
                    col = _mix(col, card_bg, 0.5 - (d_c + 1.5) / 1.5)
                    # Left 10px severity rail clipped inside card
                    if px < left + 10.0 and d_c < -0.5:
                        col = _mix(col, rail_col, rail_a)
                    # Severity dot + abstract subject/meta bars
                    d_sd = math.hypot(px - (left + 34.0), py - (top + ch * 0.42)) - 7.5
                    col = _mix(col, rail_col, 0.5 - d_sd / 1.2)
                    d_b1 = _sdf_rounded_box(px, py, left + 178.0, top + ch * 0.38, 120.0, 7.0, 3.5)
                    col = _mix(col, bar_light, (0.5 - d_b1 / 1.2) * 0.72)
                    if ch >= 64.0:
                        d_b2 = _sdf_rounded_box(px, py, left + 132.0, top + ch * 0.68, 74.0, 5.0, 2.5)
                        col = _mix(col, bar_dim, (0.5 - d_b2 / 1.2) * 0.65)
                    # Right status pill
                    d_pill = _sdf_rounded_box(px, py, left + cw - 48.0, top + ch * 0.50, 28.0, 11.0, 11.0)
                    col = _mix(col, rail_col, (0.5 - d_pill / 1.2) * 0.30)

            rows.extend((
                int(max(0, min(255, round(col[0])))),
                int(max(0, min(255, round(col[1])))),
                int(max(0, min(255, round(col[2])))),
            ))
    write_png(out_path, w, h, bytes(rows), rgba=False)


def main() -> None:
    icon_path = IMG_DIR / "icon.png"
    feat_path = IMG_DIR / "featureGraphic.png"
    generate_icon(icon_path)
    generate_feature_graphic(feat_path)
    print(f"Wrote {icon_path} ({icon_path.stat().st_size} bytes)")
    print(f"Wrote {feat_path} ({feat_path.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
