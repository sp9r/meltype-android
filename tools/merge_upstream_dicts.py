#!/usr/bin/env python3
"""
Safely merge upstream Meltype v1.8.0 / AoneSenbongi Meltype-Android (f87497e) dictionaries
into app/src/main/assets/dictionaries/ while preserving all local supplemental/priority/custom entries.

Usage:
    python tools/merge_upstream_dicts.py --upstream <path-to-upstream-dictionaries-dir>
"""

from __future__ import annotations

import argparse
import pathlib
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DICT_DIR = ROOT / "app" / "src" / "main" / "assets" / "dictionaries"

DIRECT_REPLACE_FROM_UPSTREAM = [
    "contexts.txt",
    "emoji-cldr.txt",
    "japanese.txt",
    "loanwords.txt",
    "misspellings.txt",
    "readings.txt",
]

NEW_UPSTREAM_FILES = [
    "domain-it.txt",
    "domain-stations.txt",
    "domain-greek-letters.txt",
    "domain-laws.txt",
    "domain-propernouns.txt",
    "domain-medical.txt",
    "chemical-elements.txt",
    "counters.txt",
    "greetings.txt",
    "keigo.txt",
    "english-prefixes.txt",
]

EXCLUDED_PROPER_NOUNS = {"youtuber"}


def read_lines(path: pathlib.Path) -> list[str]:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n").replace("\r", "\n").splitlines()


def write_lines(path: pathlib.Path, lines: list[str]) -> None:
    text = "\n".join(lines).rstrip("\n") + "\n"
    path.write_text(text, encoding="utf-8", newline="\n")


def strip_comment(line: str) -> str:
    idx = line.find("#")
    return (line[:idx] if idx >= 0 else line).strip()


def merge_line_additive_with_upstream_base(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    up_lines = read_lines(up_path)
    up_data = {strip_comment(x) for x in up_lines if strip_comment(x)}
    local_lines = read_lines(local_path)

    extra_blocks: list[str] = []
    pending_comments: list[str] = []
    for raw in local_lines:
        stripped = raw.strip()
        if not stripped:
            pending_comments.clear()
            continue
        if stripped.startswith("#"):
            pending_comments.append(raw)
            continue
        data = strip_comment(raw)
        if data not in up_data:
            if pending_comments:
                if extra_blocks:
                    extra_blocks.append("")
                extra_blocks.extend(pending_comments)
                pending_comments.clear()
            extra_blocks.append(raw)
            up_data.add(data)
        else:
            pending_comments.clear()

    if not extra_blocks:
        return up_lines
    return up_lines + ["", "# --- Local custom & supplemental entries ---"] + extra_blocks


def merge_candidates(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    up_lines = read_lines(up_path)
    local_lines = read_lines(local_path)

    local_marker_idx = None
    for i, line in enumerate(local_lines):
        if line.strip().startswith("# --- Local additions ---") or line.strip().startswith("# --- Supplemental"):
            local_marker_idx = i
            break

    up_data = {strip_comment(x) for x in up_lines if strip_comment(x)}
    pre_marker_extra: list[str] = []
    if local_marker_idx is not None:
        for raw in local_lines[:local_marker_idx]:
            d = strip_comment(raw)
            if d and d not in up_data:
                pre_marker_extra.append(raw)
                up_data.add(d)
        tail_lines = local_lines[local_marker_idx:]
    else:
        tail_lines = []
        for raw in local_lines:
            d = strip_comment(raw)
            if d and d not in up_data:
                tail_lines.append(raw)
                up_data.add(d)

    out = list(up_lines)
    if pre_marker_extra:
        out += ["", "# --- Local pre-supplemental entries ---"] + pre_marker_extra
    if tail_lines:
        out += [""] + tail_lines
    return out


def merge_phrases(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    local_lines = read_lines(local_path)
    up_lines = read_lines(up_path)

    def plain_key(line: str) -> str | None:
        s = line.strip()
        if not s or s.startswith("#") or "\t" not in s:
            return None
        r = s.split("\t", 1)[0].strip().lstrip("^").replace("|", "")
        return r or None

    seen_keys: set[str] = set()
    for raw in local_lines:
        k = plain_key(raw)
        if k:
            seen_keys.add(k)

    added: list[str] = []
    pending_comments: list[str] = []
    for raw in up_lines:
        s = raw.strip()
        if not s:
            pending_comments.clear()
            continue
        if s.startswith("#"):
            pending_comments.append(raw)
            continue
        k = plain_key(raw)
        if k and k not in seen_keys:
            if pending_comments:
                added.extend(pending_comments)
                pending_comments.clear()
            added.append(raw)
            seen_keys.add(k)
        else:
            pending_comments.clear()

    if not added:
        return local_lines
    return local_lines + ["", "# --- Upstream v1.8.0 additions ---"] + added


def merge_english(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    up_lines = read_lines(up_path)
    local_lines = read_lines(local_path)

    up_words: set[str] = set()
    for raw in up_lines:
        d = strip_comment(raw)
        if d:
            for tok in d.split():
                up_words.add(tok.lower())

    extra_lines: list[str] = []
    pending_comments: list[str] = []
    for raw in local_lines:
        s = raw.strip()
        if not s:
            pending_comments.clear()
            continue
        if s.startswith("#"):
            pending_comments.append(raw)
            continue
        toks = [t for t in strip_comment(raw).split() if t.lower() not in up_words]
        if toks:
            if pending_comments:
                if extra_lines:
                    extra_lines.append("")
                extra_lines.extend(pending_comments)
                pending_comments.clear()
            extra_lines.append(" ".join(toks))
            for t in toks:
                up_words.add(t.lower())
        else:
            pending_comments.clear()

    if not extra_lines:
        return up_lines
    return up_lines + [""] + extra_lines


def merge_english_readable(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    return merge_english(local_path, up_path)


def merge_propernouns(local_path: pathlib.Path, up_path: pathlib.Path) -> list[str]:
    local_lines = read_lines(local_path)
    up_lines = read_lines(up_path)

    local_tokens: set[str] = set()
    local_tab_keys: set[str] = set()
    for raw in local_lines:
        d = strip_comment(raw)
        if not d:
            continue
        if "\t" in d:
            local_tab_keys.add(d.split("\t", 1)[0].strip().lower())
        else:
            for tok in d.split():
                local_tokens.add(tok.lower())

    added_lines: list[str] = []
    for raw in up_lines:
        d = strip_comment(raw)
        if not d:
            continue
        if "\t" in d:
            key = d.split("\t", 1)[0].strip().lower()
            if key not in local_tab_keys and key not in EXCLUDED_PROPER_NOUNS:
                added_lines.append(d)
                local_tab_keys.add(key)
        else:
            toks = [t for t in d.split() if t.lower() not in local_tokens and t.lower() not in EXCLUDED_PROPER_NOUNS]
            if toks:
                added_lines.append(" ".join(toks))
                for t in toks:
                    local_tokens.add(t.lower())

    if not added_lines:
        return local_lines
    return local_lines + ["", "# --- Upstream v1.8.0 additions ---"] + added_lines


def verify_custom_vocab(dict_dir: pathlib.Path) -> list[str]:
    checks = [
        ("candidates.txt", ["洗濯", "乾燥", "ヒドい", "ツラい", "キリが", "ガチ", "電磁気", "!せんたく", "!かんそう", "!ひどい", "!つらい", "!きりが", "!がち"]),
        ("brands.txt", ["TP-Link", "Tapo", "Synology", "Wi-Fi", "USB-C", "PayPay"]),
        ("propernouns.txt", ["LE SSERAFIM", "ILLIT", "TP-Link", ".NET", "C++", "uBlock"]),
        ("english-readable.txt", ["rise", "izone", "ime", "illit", "oppo"]),
        ("english.txt", ["sin", "cos", "tan", "thumbnail", "esim", "zenz"]),
        ("countries.txt", ["Cote", "Ivoire", "Colombia", "Czechia"]),
    ]
    missing: list[str] = []
    for fname, tokens in checks:
        content = (dict_dir / fname).read_text(encoding="utf-8")
        for tok in tokens:
            if tok not in content:
                missing.append(f"{fname}: missing {tok!r}")
    # Also verify YouTuber is not in propernouns.txt (keep lowercase youtuber priority)
    pn_tokens = set()
    for raw in read_lines(dict_dir / "propernouns.txt"):
        d = strip_comment(raw)
        if d and "\t" not in d:
            pn_tokens.update(t.lower() for t in d.split())
    if "youtuber" in pn_tokens:
        missing.append("propernouns.txt: unexpected 'YouTuber'")
    return missing


def main() -> int:
    parser = argparse.ArgumentParser(description="Merge upstream Meltype v1.8.0 dictionaries safely.")
    parser.add_argument("--upstream", required=True, help="Path to upstream dictionaries/ directory")
    args = parser.parse_args()

    up_dir = pathlib.Path(args.upstream).resolve()
    if not up_dir.is_dir():
        print(f"ERROR: upstream directory not found: {up_dir}", file=sys.stderr)
        return 2

    for fname in DIRECT_REPLACE_FROM_UPSTREAM:
        src = up_dir / fname
        dst = DICT_DIR / fname
        write_lines(dst, read_lines(src))
        print(f"[updated] {fname} ({len(read_lines(dst))} lines)")

    write_lines(DICT_DIR / "brands.txt", merge_line_additive_with_upstream_base(DICT_DIR / "brands.txt", up_dir / "brands.txt"))
    print(f"[merged] brands.txt ({len(read_lines(DICT_DIR / 'brands.txt'))} lines)")

    write_lines(DICT_DIR / "countries.txt", merge_line_additive_with_upstream_base(DICT_DIR / "countries.txt", up_dir / "countries.txt"))
    print(f"[merged] countries.txt ({len(read_lines(DICT_DIR / 'countries.txt'))} lines)")

    write_lines(DICT_DIR / "candidates.txt", merge_candidates(DICT_DIR / "candidates.txt", up_dir / "candidates.txt"))
    print(f"[merged] candidates.txt ({len(read_lines(DICT_DIR / 'candidates.txt'))} lines)")

    write_lines(DICT_DIR / "phrases.txt", merge_phrases(DICT_DIR / "phrases.txt", up_dir / "phrases.txt"))
    print(f"[merged] phrases.txt ({len(read_lines(DICT_DIR / 'phrases.txt'))} lines)")

    write_lines(DICT_DIR / "english.txt", merge_english(DICT_DIR / "english.txt", up_dir / "english.txt"))
    print(f"[merged] english.txt ({len(read_lines(DICT_DIR / 'english.txt'))} lines)")

    write_lines(DICT_DIR / "english-readable.txt", merge_english_readable(DICT_DIR / "english-readable.txt", up_dir / "english-readable.txt"))
    print(f"[merged] english-readable.txt ({len(read_lines(DICT_DIR / 'english-readable.txt'))} lines)")

    write_lines(DICT_DIR / "propernouns.txt", merge_propernouns(DICT_DIR / "propernouns.txt", up_dir / "propernouns.txt"))
    print(f"[merged] propernouns.txt ({len(read_lines(DICT_DIR / 'propernouns.txt'))} lines)")

    for fname in NEW_UPSTREAM_FILES:
        src = up_dir / fname
        dst = DICT_DIR / fname
        if not src.is_file():
            print(f"ERROR: missing new upstream file: {src}", file=sys.stderr)
            return 2
        write_lines(dst, read_lines(src))
        print(f"[added] {fname} ({len(read_lines(dst))} lines)")

    missing = verify_custom_vocab(DICT_DIR)
    if missing:
        print("VERIFICATION FAILED:", file=sys.stderr)
        for m in missing:
            print("  -", m, file=sys.stderr)
        return 1

    print("[verified] All custom/priority/upstream vocabulary checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
