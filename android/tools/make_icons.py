#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成安卓启动图标（纯 Python，不依赖 Pillow）。

图案：黑色圆角方块 + 白色对话气泡 + 三个黑点，跟网页的黑白配色一致。
用 4 倍超采样再降采样，得到平滑边缘。
"""
import os
import struct
import zlib

SS = 4          # 超采样倍数
DENSITIES = [(48, "mdpi"), (72, "hdpi"), (96, "xhdpi"), (144, "xxhdpi"), (192, "xxxhdpi")]
OUT_ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")


def rounded_rect(x, y, x0, y0, x1, y1, r):
    """点是否落在圆角矩形内。"""
    if x < x0 or x > x1 or y < y0 or y > y1:
        return False
    cx = min(max(x, x0 + r), x1 - r)
    cy = min(max(y, y0 + r), y1 - r)
    dx = x - cx
    dy = y - cy
    return dx * dx + dy * dy <= r * r


def in_triangle(px, py, ax, ay, bx, by, cx, cy):
    d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by)
    d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy)
    d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay)
    has_neg = (d1 < 0) or (d2 < 0) or (d3 < 0)
    has_pos = (d1 > 0) or (d2 > 0) or (d3 > 0)
    return not (has_neg and has_pos)


def render(size):
    w = size * SS
    f = float(w)
    # 版面比例
    bg_r = 0.235 * f
    bx0, by0 = 0.185 * f, 0.215 * f
    bx1, by1 = 0.815 * f, 0.625 * f
    br = 0.105 * f
    tail = (0.315 * f, 0.575 * f, 0.305 * f, 0.765 * f, 0.505 * f, 0.615 * f)
    dot_r = 0.038 * f
    dot_y = 0.425 * f
    dots = (0.325 * f, 0.500 * f, 0.675 * f)

    # 每个采样点 -> (premul_r, premul_g, premul_b, alpha)
    rows = []
    for y in range(w):
        py = y + 0.5
        row = []
        for x in range(w):
            px = x + 0.5
            if not rounded_rect(px, py, bg_r * 0.0 + 0.0, 0.0, f, f, bg_r):
                row.append((0.0, 0.0, 0.0, 0.0))
                continue
            # 黑底
            r = g = b = 0.0
            a = 255.0
            if rounded_rect(px, py, bx0, by0, bx1, by1, br) or in_triangle(px, py, *tail):
                r = g = b = 255.0
                for dx in dots:
                    ddx = px - dx
                    ddy = py - dot_y
                    if ddx * ddx + ddy * ddy <= dot_r * dot_r:
                        r = g = b = 0.0
                        break
            row.append((r * a / 255.0, g * a / 255.0, b * a / 255.0, a))
        rows.append(row)

    # 超采样求平均（预乘空间）
    out = bytearray()
    for y in range(0, w, SS):
        out.append(0)  # PNG 行过滤类型 0
        for x in range(0, w, SS):
            sr = sg = sb = sa = 0.0
            for dy in range(SS):
                row = rows[y + dy]
                for dx in range(SS):
                    r, g, b, a = row[x + dx]
                    sr += r
                    sg += g
                    sb += b
                    sa += a
            n = float(SS * SS)
            sa /= n
            if sa <= 0.0:
                out.extend((0, 0, 0, 0))
            else:
                out.extend((
                    min(255, int(round(sr / n * 255.0 / sa))),
                    min(255, int(round(sg / n * 255.0 / sa))),
                    min(255, int(round(sb / n * 255.0 / sa))),
                    min(255, int(round(sa))),
                ))
    return bytes(out), w


def chunk(tag, data):
    return (struct.pack(">I", len(data)) + tag + data
            + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))


def write_png(path, size):
    raw, _ = render(size)
    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    png = (b"\x89PNG\r\n\x1a\n"
           + chunk(b"IHDR", ihdr)
           + chunk(b"IDAT", zlib.compress(raw, 9))
           + chunk(b"IEND", b""))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as fh:
        fh.write(png)
    print("wrote %s (%d bytes, %dx%d)" % (path, len(png), size, size))


def main():
    for size, density in DENSITIES:
        path = os.path.join(OUT_ROOT, "mipmap-" + density, "ic_launcher.png")
        write_png(path, size)


if __name__ == "__main__":
    main()
