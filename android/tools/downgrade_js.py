#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把 webpack 产物里的 ES2021「逻辑赋值运算符」降级成 ES2020 可解析的写法。

背景：安卓 System WebView 83（Chrome 83 / V8 8.3）不支持 `||=` `&&=` `??=`（Chrome 85 才有），
解析到就抛 `Uncaught SyntaxError: Unexpected token '='`，整个 bundle 不执行 → 白屏。

改写规则（只动这 21 处，且仅当左侧是简单标识符/成员表达式时才改）：
    X ||= Y   ->  X || (X = Y)
    X &&= Y   ->  X && (X = Y)
    X ??= Y   ->  X ?? (X = Y)
这样既保持「只在需要时才赋值」的语义，也不需要重新打包。

用法：
    python tools/downgrade_js.py            # 只报告，不写文件
    python tools/downgrade_js.py --apply    # 就地改写
    python tools/downgrade_js.py --apply 路径1 路径2 ...
"""
import glob
import os
import re
import sys

OPS = ("||=", "&&=", "??=")
IDENT_RE = re.compile(r"[A-Za-z_$\u0080-\uffff]")
IDENT_CHAR_RE = re.compile(r"[A-Za-z0-9_$\u0080-\uffff]")
# 允许的左侧形式：this / 标识符，后跟 .prop 或 [简单索引] 的链
LHS_RE = re.compile(
    r"^(?:this|[A-Za-z_$\u0080-\uffff][\w$\u0080-\uffff]*)"
    r"(?:\.(?:[A-Za-z_$\u0080-\uffff][\w$\u0080-\uffff]*)|\[[^\[\]]*\])*$"
)


def _skip_string(s, i):
    """i 指向引号，返回字符串结束后的下标。"""
    q = s[i]
    i += 1
    n = len(s)
    while i < n:
        c = s[i]
        if c == "\\":
            i += 2
            continue
        if c == q:
            return i + 1
        i += 1
    return n


def _skip_template(s, i):
    """i 指向反引号，返回模板字符串结束后的下标（${} 内部按代码计深度）。"""
    i += 1
    n = len(s)
    depth = 0
    while i < n:
        c = s[i]
        if c == "\\":
            i += 2
            continue
        if depth == 0:
            if c == "`":
                return i + 1
            if c == "$" and i + 1 < n and s[i + 1] == "{":
                depth = 1
                i += 2
                continue
            i += 1
            continue
        # 在 ${ ... } 里
        if c in "\"'":
            i = _skip_string(s, i)
            continue
        if c == "`":
            i = _skip_template(s, i)
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
        i += 1
    return n


def scan_lhs(s, op_start):
    """从运算符位置往前扫出赋值左侧，返回 (start, end) 或 None。"""
    j = op_start - 1
    while j >= 0 and s[j] in " \t\r\n":
        j -= 1
    end = j
    while j >= 0:
        c = s[j]
        if c == "]":
            depth = 0
            k = j
            while k >= 0:
                if s[k] == "]":
                    depth += 1
                elif s[k] == "[":
                    depth -= 1
                    if depth == 0:
                        break
                k -= 1
            if k < 0:
                return None
            j = k - 1
            continue
        if IDENT_CHAR_RE.match(c):
            j -= 1
            continue
        if c == ".":
            if j >= 1 and s[j - 1] == "?":
                j -= 2
            else:
                j -= 1
            continue
        break
    start = j + 1
    while start <= end and s[start] in " \t\r\n":
        start += 1
    if start > end:
        return None
    return start, end + 1


REGEX_PREV = set("(,=:[!&|?{};+-*%<>~^")
# 这些关键字后面出现的 '/' 一定是正则开头，而不是除号
REGEX_KEYWORDS = {
    "return", "typeof", "instanceof", "in", "of", "new", "delete", "void",
    "throw", "case", "do", "else", "yield", "await",
}


def _skip_regex(s, i):
    """i 指向起始 '/', 返回正则字面量结束后的下标。"""
    i += 1
    n = len(s)
    in_class = False
    while i < n:
        c = s[i]
        if c == "\\":
            i += 2
            continue
        if c == "[":
            in_class = True
        elif c == "]":
            in_class = False
        elif c == "/" and not in_class:
            i += 1
            while i < n and (s[i].isalnum() or s[i] in "_$"):
                i += 1
            return i
        elif c == "\n":
            return i
        i += 1
    return n


def _match_brace(s, i):
    """i 指向 '{'，返回与之配对的 '}' 下标。"""
    n = len(s)
    depth = 0
    while i < n:
        c = s[i]
        if c in "\"'":
            i = _skip_string(s, i)
            continue
        if c == "`":
            i = _skip_template(s, i)
            continue
        if c == "/" and i + 1 < n and s[i + 1] in "/*":
            if s[i + 1] == "/":
                k = s.find("\n", i)
                i = n if k < 0 else k
            else:
                k = s.find("*/", i + 2)
                i = n if k < 0 else k + 2
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def find_static_blocks(s):
    """找出所有 class 静态初始化块 `static{...}`，返回 [(ident_start, brace_open, brace_close)]。"""
    found = []
    i = 0
    n = len(s)
    prev_kind = ""   # "word" / "punct" / ""
    prev_text = ""
    while i < n:
        c = s[i]
        if c in "\"'":
            i = _skip_string(s, i)
            prev_kind, prev_text = "word", "x"   # 字面量后面出现 '/' 是除号，按标识符处理
            continue
        if c == "`":
            i = _skip_template(s, i)
            prev_kind, prev_text = "word", "x"
            continue
        if c == "/" and i + 1 < n:
            if s[i + 1] == "/":
                k = s.find("\n", i)
                i = n if k < 0 else k
                continue
            if s[i + 1] == "*":
                k = s.find("*/", i + 2)
                i = n if k < 0 else k + 2
                continue
            is_regex = (
                prev_kind == ""
                or (prev_kind == "word" and prev_text in REGEX_KEYWORDS)
                or (prev_kind == "punct" and prev_text in REGEX_PREV)
            )
            if is_regex:
                i = _skip_regex(s, i)
                prev_kind, prev_text = "word", "x"   # 正则求值结果视作操作数
                continue
        if c.isalpha() or c in "_$":
            j = i
            while j < n and (s[j].isalnum() or s[j] in "_$"):
                j += 1
            word = s[i:j]
            if word == "static":
                k = j
                while k < n and s[k] in " \t\r\n":
                    k += 1
                if k < n and s[k] == "{":
                    close = _match_brace(s, k)
                    if close > 0:
                        found.append((i, k, close))
            prev_kind, prev_text = "word", word
            i = j
            continue
        if not c.isspace():
            prev_kind, prev_text = "punct", c
        i += 1
    return found


def rewrite_static_blocks(s):
    """`static{BODY}` -> `static __sbN=(()=>{BODY})()`，语义等价（静态块里的 this 就是类本身）。"""
    blocks = find_static_blocks(s)
    out = s
    for idx, (word_start, brace_open, brace_close) in enumerate(reversed(blocks), 1):
        name = "__sb%d" % (len(blocks) - idx + 1)
        body = out[brace_open:brace_close + 1]
        out = out[:word_start] + "static %s=(()=>%s)();" % (name, body) + out[brace_close + 1:]
    return out, len(blocks)


def scan_rhs_end(s, i):
    """从 i 开始找赋值右侧表达式的结束位置（深度 0 的 , ; ) ] } 或换行）。"""
    n = len(s)
    depth = 0
    start = i
    while i < n:
        c = s[i]
        if c in "\"'":
            i = _skip_string(s, i)
            continue
        if c == "`":
            i = _skip_template(s, i)
            continue
        if c == "/" and i + 1 < n and s[i + 1] in "/*":
            if s[i + 1] == "/":
                k = s.find("\n", i)
                i = n if k < 0 else k
            else:
                k = s.find("*/", i + 2)
                i = n if k < 0 else k + 2
            continue
        if c in "([{":
            depth += 1
        elif c in ")]}":
            if depth == 0:
                return i
            depth -= 1
        elif depth == 0 and c in ",;\n":
            return i
        i += 1
    return min(i, n) if i > start else i


def plan(s, path):
    """返回 [(start, end_of_lhs, op, rhs_text, new_text)]，从后往前排好序。"""
    edits = []
    skipped = []
    for m in re.finditer(r"\|\|=|&&=|\?\?=", s):
        op = m.group()
        ls = scan_lhs(s, m.start())
        if ls is None:
            skipped.append((m.start(), op, "左侧扫描失败"))
            continue
        lhs = s[ls[0]:ls[1]]
        if not LHS_RE.match(lhs):
            skipped.append((m.start(), op, "左侧不是简单标识符/成员表达式: %r" % lhs))
            continue
        rhs_end = scan_rhs_end(s, m.end())
        rhs = s[m.end():rhs_end]
        new = "%s %s (%s = %s)" % (lhs, op[:-1], lhs, rhs)
        edits.append((ls[0], m.end(), rhs_end, op, lhs, rhs, new))
    return edits, skipped


def apply_file(path, write=False):
    with open(path, encoding="utf-8", errors="surrogateescape") as f:
        s = f.read()
    edits, skipped = plan(s, path)
    print("=" * 100)
    print("%s  命中 %d 处，跳过 %d 处" % (path, len(edits), len(skipped)))
    for off, op, why in skipped:
        print("  跳过 @%d %s  (%s)" % (off, op, why))
    out = s
    for start, op_end, rhs_end, op, lhs, rhs, new in sorted(edits, key=lambda e: -e[0]):
        print("  @%-7d %s" % (start, new[:160]))
        out = out[:start] + new + out[rhs_end:]
    out, n_blocks = rewrite_static_blocks(out)
    if n_blocks:
        print("  class 静态块 static{} 降级 %d 处 -> static __sbN=(()=>{...})()" % n_blocks)
    if write and out != s:
        with open(path, "w", encoding="utf-8", errors="surrogateescape", newline="") as f:
            f.write(out)
        print("  已写回 %s" % path)
    return len(edits)


def main(argv):
    write = "--apply" in argv
    paths = [a for a in argv if not a.startswith("--")]
    if not paths:
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        web = os.path.join(root, "app", "src", "main", "assets", "www")
        paths = [os.path.join(web, "static", "js", "main.6fd9c886.js")]
        async_dir = os.path.join(web, "static", "js", "async")
        paths += sorted(glob.glob(os.path.join(async_dir, "*.js")))
    total = 0
    for p in paths:
        if not os.path.exists(p):
            print("缺文件: %s" % p)
            continue
        total += apply_file(p, write=write)
    print("=" * 100)
    print("共改写 %d 处；模式：%s" % (total, "已写回" if write else "仅预览（加 --apply 写回）"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
