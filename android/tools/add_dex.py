#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把一个文件（classes.dex）追加进已有的 APK / ZIP。

aapt2 link 产出的 APK 里只有资源、清单和 assets，没有 dex；
本机没有 zip 命令行工具，所以用标准库补进去。
"""
import os
import shutil
import sys
import zipfile


def add(apk_path, entry_name, file_path):
    tmp = apk_path + ".tmp"
    shutil.copyfile(apk_path, tmp)
    with zipfile.ZipFile(tmp, "a", zipfile.ZIP_DEFLATED) as zf:
        names = set(zf.namelist())
        if entry_name in names:
            raise SystemExit("entry already exists: " + entry_name)
        zf.write(file_path, entry_name)
    os.replace(tmp, apk_path)
    print("added %s (%d bytes) -> %s" % (entry_name, os.path.getsize(file_path), apk_path))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("usage: add_dex.py <apk> <dex-file>")
    add(sys.argv[1], "classes.dex", sys.argv[2])
