#!/usr/bin/env python3
"""
Fetch and place the optional zenz (neural kana-kanji rerank) assets.

Sources (official only):
  - llama.cpp source, tag b12939               https://github.com/ggml-org/llama.cpp (MIT)
    (built into libzenzjni.so by the Gradle externalNativeBuild with the Android NDK; no prebuilt binaries are used)
  - zenz-v3.2 GGUF (Q5_K_M) by Miwa-Keita     https://huggingface.co/Miwa-Keita (CC BY-SA 4.0)

Output (all gitignored):
  app/src/main/cpp/third_party/llama.cpp/      (llama.cpp source at the pinned commit)
  app/src/main/assets/zenz.gguf                (model, pre-tokenizer name patched for llama.cpp b12939)

Usage: python tools/fetch_zenz_assets.py [--model small|xsmall]   (default: small)
"""
from __future__ import annotations

import argparse
import pathlib
import shutil
import struct
import subprocess
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from fetch_mozc_assets import CACHE_DIR, PROJECT_ROOT, download_file  # noqa: E402

LLAMA_TAG = "b12939"
LLAMA_REPO = "https://github.com/ggml-org/llama.cpp"
LLAMA_COMMIT = "0df40737cdbfc607aab2f21a5b75eec6d36be656"

MODELS = {
    "small": (
        "https://huggingface.co/Miwa-Keita/zenz-v3.2-small-gguf/resolve/main/ggml-model-Q5_K_M.gguf",
        "29c223d4c23327b80fd13ebb5ab2555057a46317997d5da391584ffbef0db673",
    ),
    "xsmall": (
        "https://huggingface.co/Miwa-Keita/zenz-v3.2-xsmall-gguf/resolve/main/ggml-model-Q5_K_M.gguf",
        "00c64b3d318045a708d0cad5434faccab10f5481a49e6362864551fd0995fa58",
    ),
}

def patch_gguf_pre(b: bytes, new_pre: str = "default") -> bytes:
    """llama.cpp b12939 rejects tokenizer.ggml.pre = gpt2-small-japanese-char; rewrite it to 'default'."""
    pos = 4
    if b[:4] != b"GGUF":
        raise ValueError("not GGUF")

    def rd(fmt):
        nonlocal pos
        v = struct.unpack_from("<" + fmt, b, pos)
        pos += struct.calcsize("<" + fmt)
        return v[0] if len(v) == 1 else v

    def rstr():
        nonlocal pos
        n = rd("Q")
        s = b[pos:pos + n]
        pos += n
        return s

    sizes = {0: 1, 1: 1, 2: 2, 3: 2, 4: 4, 5: 4, 6: 4, 7: 1, 10: 8, 11: 8, 12: 8}

    def skipval(t):
        nonlocal pos
        if t in sizes:
            pos += sizes[t]
        elif t == 8:
            rstr()
        elif t == 9:
            et = rd("I")
            n = rd("Q")
            for _ in range(n):
                skipval(et)
        else:
            raise ValueError(t)

    rd("I")
    nt = rd("Q")
    nkv = rd("Q")
    target = None
    alignment = 32
    for _ in range(nkv):
        k = rstr()
        t = rd("I")
        vs = pos
        if k == b"general.alignment":
            alignment = struct.unpack_from("<I", b, pos)[0]
        skipval(t)
        if k == b"tokenizer.ggml.pre":
            target = (vs, pos)
    if target is None:
        return b
    for _ in range(nt):
        rstr()
        nd = rd("I")
        pos += 8 * nd + 4 + 8
    data_start = (pos + alignment - 1) // alignment * alignment
    vs, ve = target
    head = b[:vs] + struct.pack("<Q", len(new_pre)) + new_pre.encode() + b[ve:pos]
    head += b"\0" * ((-len(head)) % alignment)
    return head + b[data_start:]


def fetch_llama_source() -> None:
    dest = PROJECT_ROOT / "app" / "src" / "main" / "cpp" / "third_party" / "llama.cpp"

    def head() -> str:
        r = subprocess.run(["git", "-C", str(dest), "rev-parse", "HEAD"], capture_output=True, text=True)
        return r.stdout.strip() if r.returncode == 0 else ""

    if (dest / "CMakeLists.txt").exists() and head() == LLAMA_COMMIT:
        print(f"[llama.cpp] {LLAMA_TAG} already present")
        return
    if dest.exists():
        shutil.rmtree(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    # Some Windows-hostile paths in the UI sources fail to check out; the library does not need them.
    subprocess.run(["git", "-c", "core.longpaths=true", "clone", "--depth", "1", "--branch", LLAMA_TAG, LLAMA_REPO, str(dest)], check=False)
    subprocess.run(["git", "-C", str(dest), "reset", "-q"], check=False)
    if head() != LLAMA_COMMIT or not (dest / "CMakeLists.txt").exists():
        raise SystemExit(f"llama.cpp {LLAMA_TAG} fetch failed or commit mismatch (expected {LLAMA_COMMIT})")
    print(f"[llama.cpp] {LLAMA_TAG} {LLAMA_COMMIT}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", choices=sorted(MODELS), default="small")
    args = ap.parse_args()

    fetch_llama_source()

    assets = PROJECT_ROOT / "app" / "src" / "main" / "assets"
    assets.mkdir(parents=True, exist_ok=True)

    url, sha = MODELS[args.model]
    gguf = CACHE_DIR / f"zenz-v3.2-{args.model}-Q5_K_M.gguf"
    download_file(url, gguf, sha)
    patched = patch_gguf_pre(gguf.read_bytes())
    (assets / "zenz.gguf").write_bytes(patched)
    print(f"[model] zenz.gguf ({args.model}) {len(patched):,} bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
