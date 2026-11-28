#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把项目根目录的网页产物同步到 app/src/main/assets/www。

根目录那份是可直接用浏览器/静态服务器打开的版本，assets 里这份是给 APK 用的，
内容必须一致，所以用脚本同步而不是手工复制（会清掉 assets 里多余的文件）。
"""
import filecmp
import os
import shutil
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ANDROID_DIR = os.path.abspath(os.path.join(HERE, ".."))
ROOT = os.path.abspath(os.path.join(ANDROID_DIR, ".."))
DEST = os.path.join(ANDROID_DIR, "app", "src", "main", "assets", "www")
SOURCES = ["index.html", "static"]


def collect():
    """返回 (相对路径列表, 期望的目录集合)。"""
    files = []
    wanted_dirs = set()
    for name in SOURCES:
        src = os.path.join(ROOT, name)
        if not os.path.exists(src):
            raise SystemExit("根目录缺少文件：%s" % src)
        if os.path.isfile(src):
            files.append(name)
            continue
        for base, dirs, names in os.walk(src):
            rel_dir = os.path.relpath(base, ROOT)
            wanted_dirs.add(rel_dir.replace(os.sep, "/"))
            for n in names:
                files.append(os.path.join(rel_dir, n).replace(os.sep, "/"))
    return sorted(files), wanted_dirs


def main():
    files, dirs = collect()
    if not os.path.isdir(DEST):
        os.makedirs(DEST)
    copied = 0
    for rel in files:
        src = os.path.join(ROOT, rel)
        dst = os.path.join(DEST, rel)
        d = os.path.dirname(dst)
        if d and not os.path.isdir(d):
            os.makedirs(d)
        if os.path.isfile(dst) and filecmp.cmp(src, dst, shallow=False):
            continue
        shutil.copy2(src, dst)
        copied += 1

    keep = set(files)
    removed = 0
    for base, dirnames, names in os.walk(DEST):
        for n in names:
            rel = os.path.relpath(os.path.join(base, n), DEST).replace(os.sep, "/")
            if rel not in keep:
                os.remove(os.path.join(base, n))
                removed += 1
        for n in list(dirnames):
            rel = os.path.relpath(os.path.join(base, n), DEST).replace(os.sep, "/")
            if rel not in dirs:
                shutil.rmtree(os.path.join(base, n), ignore_errors=True)
                dirnames.remove(n)

    total = sum(os.path.getsize(os.path.join(DEST, f)) for f in keep)
    print("同步完成：%d 个文件（更新 %d，删除 %d，共 %.1f MB）"
          % (len(keep), copied, removed, total / 1024.0 / 1024.0))
    for check in ("static/css/mono.css",):
        if check not in keep:
            print("警告：缺少 %s" % check, file=sys.stderr)


if __name__ == "__main__":
    main()
