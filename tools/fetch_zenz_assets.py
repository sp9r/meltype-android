#!/usr/bin/env python3
"""
Fetch, verify, strip and place the optional zenz (neural kana-kanji rerank) assets.

Sources (official only):
  - llama.cpp prebuilt Android arm64 release  https://github.com/ggml-org/llama.cpp (MIT)
  - zenz-v3.2 GGUF (Q5_K_M) by Miwa-Keita     https://huggingface.co/Miwa-Keita (CC BY-SA 4.0)

Output (all gitignored):
  app/src/main/jniLibs/arm64-v8a/libzenzserver.so  (llama-server entry stub)
  app/src/main/jniLibs/arm64-v8a/lib*.so           (stripped llama.cpp / ggml libs the server needs)
  app/src/main/assets/zenz.gguf                    (model, pre-tokenizer name patched for llama.cpp b12939)

Usage: python tools/fetch_zenz_assets.py [--model small|xsmall]   (default: small)
"""
from __future__ import annotations

import argparse
import io
import pathlib
import struct
import sys
import tarfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from fetch_mozc_assets import CACHE_DIR, PROJECT_ROOT, download_file, sha256_file  # noqa: E402

LLAMA_TAG = "b12939"
LLAMA_URL = f"https://github.com/ggml-org/llama.cpp/releases/download/{LLAMA_TAG}/llama-{LLAMA_TAG}-bin-android-arm64.tar.gz"
LLAMA_SHA256 = "d184c4340da71794fa2a0b3e0dd979ca67816fc1866172a5e5392ad286eaf19d"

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

# Files llama-server needs at run time (the cpu backends are picked at run time by CPU features).
NEEDED_LIBS = [
    "libllama-server-impl.so", "libllama-common.so", "libllama.so",
    "libggml.so", "libggml-base.so", "libmtmd.so",
]
SERVER_STUB = ("llama-server", "libzenzserver.so")


def strip_elf(data: bytes) -> bytes:
    """Drop everything after the last PT_LOAD segment (debug sections) and clear the section header table."""
    if data[:4] != b"\x7fELF" or data[4] != 2:
        raise ValueError("not a 64-bit ELF")
    e_phoff = struct.unpack_from("<Q", data, 0x20)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 0x36)
    end = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type = struct.unpack_from("<I", data, off)[0]
        if p_type == 1:  # PT_LOAD
            p_offset, _, _, p_filesz = struct.unpack_from("<QQQQ", data, off + 8)
            end = max(end, p_offset + p_filesz)
    if end <= 0 or end > len(data):
        raise ValueError("bad PT_LOAD range")
    out = bytearray(data[:end])
    # The Android linker insists on a section header table that contains .dynamic, so append a minimal one:
    # [null, .dynstr, .dynamic (both copied from the original), .shstrtab] with the string table placed right before it.
    e_shoff, = struct.unpack_from("<Q", data, 0x28)
    e_shentsize, e_shnum = struct.unpack_from("<HH", data, 0x3A)
    dyn = None
    dynstr = None
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        if struct.unpack_from("<I", data, off + 4)[0] == 6:  # SHT_DYNAMIC
            dyn = bytearray(data[off:off + 64])
            link = struct.unpack_from("<I", data, off + 40)[0]
            dynstr = bytes(data[e_shoff + link * e_shentsize:e_shoff + link * e_shentsize + 64])
    if dyn is None or dynstr is None:
        raise ValueError("no .dynamic section")
    struct.pack_into("<I", dyn, 40, 1)  # sh_link -> the copied .dynstr below
    out += bytes(-len(out) % 8)
    strtab_off = len(out)
    strtab = bytes([0]) + b".shstrtab" + bytes([0])
    out += strtab
    out += bytes(-len(out) % 8)
    shoff = len(out)
    out += bytes(64)  # SHT_NULL
    out += dynstr
    out += dyn
    out += struct.pack("<IIQQQQIIQQ", 1, 3, 0, 0, strtab_off, len(strtab), 0, 0, 1, 0)  # SHT_STRTAB
    struct.pack_into("<Q", out, 0x28, shoff)  # e_shoff
    struct.pack_into("<HH", out, 0x3C, 4, 3)  # e_shnum, e_shstrndx
    return bytes(out)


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


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", choices=sorted(MODELS), default="small")
    args = ap.parse_args()

    tgz = CACHE_DIR / f"llama-{LLAMA_TAG}-bin-android-arm64.tar.gz"
    download_file(LLAMA_URL, tgz, LLAMA_SHA256)
    if sha256_file(tgz) != LLAMA_SHA256:
        print("llama.cpp archive SHA-256 mismatch", file=sys.stderr)
        return 1

    jni = PROJECT_ROOT / "app" / "src" / "main" / "jniLibs" / "arm64-v8a"
    assets = PROJECT_ROOT / "app" / "src" / "main" / "assets"
    jni.mkdir(parents=True, exist_ok=True)
    assets.mkdir(parents=True, exist_ok=True)

    total = 0
    with tarfile.open(tgz) as tf:
        members = {pathlib.PurePosixPath(m.name).name: m for m in tf.getmembers() if m.isfile()}
        wanted = [(n, n) for n in NEEDED_LIBS] + [SERVER_STUB]
        wanted += [(n, n) for n in sorted(members) if n.startswith("libggml-cpu-") and n.endswith(".so")]
        for src, dst in wanted:
            data = tf.extractfile(members[src]).read()
            small = strip_elf(data) if src != SERVER_STUB[0] else data
            (jni / dst).write_bytes(small)
            total += len(small)
            print(f"[lib] {dst}: {len(data):,} -> {len(small):,}")
    print(f"[libs total] {total:,} bytes")

    url, sha = MODELS[args.model]
    gguf = CACHE_DIR / f"zenz-v3.2-{args.model}-Q5_K_M.gguf"
    download_file(url, gguf, sha)
    patched = patch_gguf_pre(gguf.read_bytes())
    (assets / "zenz.gguf").write_bytes(patched)
    print(f"[model] zenz.gguf ({args.model}) {len(patched):,} bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
