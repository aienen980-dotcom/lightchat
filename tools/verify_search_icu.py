#!/usr/bin/env python3
"""Check literal search regexes with native ICU, independently of OpenJDK.

Run from the source tree with python tools/verify_search_icu.py. Requires
libicui18n (e.g. libicu76 on Debian). An optional directory argument selects
a different Kotlin network/search directory for a before/after comparison.
"""
import ctypes as ct
import ctypes.util
import json
from pathlib import Path
import re
import sys


class ParseError(ct.Structure):
    _fields_ = [("line", ct.c_int32), ("offset", ct.c_int32),
                ("pre", ct.c_uint16 * 16), ("post", ct.c_uint16 * 16)]


def native_icu():
    path = ctypes.util.find_library("icui18n")
    if not path:
        raise SystemExit("Native ICU i18n library required")
    lib = ct.CDLL(path)
    suffixes = [""] + ["_" + v for v in re.findall(r"\d+", path)]
    for suffix in suffixes:
        fn = getattr(lib, "uregex_open" + suffix, None)
        if fn:
            break
    else:
        raise SystemExit("ICU regex functions unavailable in " + path)
    fn.restype = ct.c_void_p
    fn.argtypes = [ct.c_void_p, ct.c_int32, ct.c_uint32,
                   ct.POINTER(ParseError), ct.POINTER(ct.c_int32)]
    close = getattr(lib, "uregex_close" + suffix)
    close.argtypes = [ct.c_void_p]
    close.restype = None
    name = getattr(lib, "u_errorName" + suffix)
    name.argtypes = [ct.c_int32]
    name.restype = ct.c_char_p
    print("Native regex compiler:", path)
    return fn, close, name


def literals(src):
    # Do not silently turn a quoted literal ending in " into a shorter regex.
    pattern = r'(?s)\bRegex\(\s*(?:"""(.*?)"""|("(?:\\.|[^"\\])*"))\s*[,)]'
    for m in re.finditer(pattern, src):
        literal = m[1] if m[1] is not None else json.loads(m[2])
        if not re.search(r'(?<!\\)\$[a-zA-Z_{]', literal):
            yield src.count("\n", 0, m.start()) + 1, literal


def main():
    root = Path(__file__).resolve().parents[1]
    search = Path(sys.argv[1]) if len(sys.argv) > 1 else (
        root / "app/src/main/java/com/lightchat/app/network/search")
    compile_pattern, close, error_name = native_icu()
    checked = failed = 0
    covered = set()
    inputs = sorted(search.glob("*.kt"))
    if len(sys.argv) == 1:
        chat = search.parents[1] / "ui/chat"
        inputs += [chat / name for name in ("SearchRoundAuthorization.kt", "SearchSourceLinks.kt")]
    for src in inputs:
        for line, expr in literals(src.read_text(encoding="utf-8")):
            checked += 1
            covered.add(src.name)
            data = expr.encode("utf-16-le" if sys.byteorder == "little" else "utf-16-be")
            parse = ParseError()
            error = ct.c_int32()
            # UREGEX_ERROR_ON_UNKNOWN_ESCAPES is set by Android's Pattern.
            pattern = compile_pattern(data, len(data) // 2, 512, ct.byref(parse), ct.byref(error))
            if error.value > 0 or not pattern:
                failed += 1
                print(f"{src.name}:{line} {error_name(error.value).decode()} offset {parse.offset}")
            if pattern:
                close(pattern)
    if not {"FreeSearch.kt", "SearchRelevance.kt", "TurnSearchPolicy.kt"}.issubset(covered):
        raise SystemExit("Missing search patterns")
    print(f"{checked} constant Kotlin search regexes checked, {failed} rejected")
    return int(failed != 0)


if __name__ == "__main__":
    sys.exit(main())
