#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 DeepSeek 导出的历史对话 ZIP 压小，让它在手机上能导入成功。

背景：App 在 WebView 里解析 ZIP、把图片以 Blob 写进 IndexedDB。图片是原始分辨率
时（几十 MB），部分机型会在写入阶段把 WebView 渲染进程撑爆（原生崩溃），
表现就是「弹了确认框但没有对话写进来」。把图片缩到长边 1024 / JPEG 80 之后，
压缩后在真机上可以正常导入（一次实测：556 个会话 + 229 张图片，约 80 秒完成）。

用法：
    python trim_archive.py 输入.zip 输出.zip [--max-edge 1024] [--quality 80]

只动 `_files/` 目录里的图片，会话 JSON（chat_sessions/*.json）、manifest.json、
chat_session_index.json 全部原样保留。
"""
import argparse
import io
import os
import sys
import zipfile

IMAGE_EXT = ('.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp', '.tif', '.tiff', '.avif')


def shrink(data, max_edge, quality):
    """把一张图片缩到长边 max_edge 并转成 JPEG，失败返回 None。"""
    from PIL import Image
    try:
        im = Image.open(io.BytesIO(data))
        im.load()
        if max(im.size) > max_edge:
            im.thumbnail((max_edge, max_edge), Image.LANCZOS)
        if im.mode in ('RGBA', 'LA', 'P'):
            base = Image.new('RGB', im.size, (255, 255, 255))
            rgba = im.convert('RGBA')
            base.paste(rgba, mask=rgba.split()[-1])
            im = base
        elif im.mode != 'RGB':
            im = im.convert('RGB')
        buf = io.BytesIO()
        im.save(buf, 'JPEG', quality=quality, optimize=True, progressive=True)
        return buf.getvalue()
    except Exception as exc:  # 单张图片坏了不影响整体
        print('  跳过一张图片：%s' % exc, file=sys.stderr)
        return None


def main():
    ap = argparse.ArgumentParser(description='压缩 DeepSeek 导出档案里的图片')
    ap.add_argument('src')
    ap.add_argument('dst')
    ap.add_argument('--max-edge', type=int, default=1024)
    ap.add_argument('--quality', type=int, default=80)
    args = ap.parse_args()

    before = after = 0
    changed = 0
    with zipfile.ZipFile(args.src) as src, zipfile.ZipFile(args.dst, 'w', zipfile.ZIP_DEFLATED) as dst:
        for info in src.infolist():
            if info.filename.endswith('/'):
                continue
            data = src.read(info.filename)
            if '_files/' in info.filename and info.filename.lower().endswith(IMAGE_EXT):
                before += len(data)
                small = shrink(data, args.max_edge, args.quality)
                if small is not None and len(small) < len(data):
                    data = small
                    changed += 1
                after += len(data)
            dst.writestr(info.filename, data)

    if before:
        print('图片：%.1f MB -> %.1f MB（改写 %d 张）' % (before / 1e6, after / 1e6, changed))
    print('输出：%s (%.1f MB)' % (args.dst, os.path.getsize(args.dst) / 1e6))


if __name__ == '__main__':
    main()
