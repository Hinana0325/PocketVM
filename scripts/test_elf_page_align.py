#!/usr/bin/env python3
"""scripts/elf-page-align.py 的自测（纯标准库，无第三方依赖）。

    python3 scripts/test_elf_page_align.py

覆盖：4 KB 对齐的旧库在 16 KB 口径下被 --check/--verify 拦下、--fix 重排后通过
严格复核且段内容逐字节不变、APK 内 .so 与 STORED 条目的 zip 对齐检查。
"""

from __future__ import annotations

import importlib.util
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).with_name("elf-page-align.py")
_spec = importlib.util.spec_from_file_location("elf_page_align", SCRIPT)
assert _spec and _spec.loader
mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(mod)

PT_LOAD = 1
EM_AARCH64 = 0xB7


def make_elf(loads, machine=EM_AARCH64) -> bytes:
    """最小 ELF64 小端头 + 若干 PT_LOAD：loads = [(offset, vaddr, filesz, align)]。"""
    phoff = 64
    phentsize = 56
    size = max([0x200] + [off + filesz for off, _va, filesz, _al in loads])
    buf = bytearray(size)
    buf[0:4] = b"\x7fELF"
    buf[4] = 2  # ELFCLASS64
    buf[5] = 1  # little-endian
    buf[6] = 1  # EV_CURRENT
    struct.pack_into("<HHI", buf, 16, 3, machine, 1)  # e_type=ET_DYN, e_machine, e_version
    struct.pack_into("<Q", buf, 32, phoff)  # e_phoff
    struct.pack_into("<HHH", buf, 52, 64, phentsize, len(loads))  # ehsize/phentsize/phnum
    for i, (off, va, filesz, align) in enumerate(loads):
        struct.pack_into(
            "<IIQQQQQQ", buf, phoff + i * phentsize,
            PT_LOAD, 5, off, va, va, filesz, filesz, align,
        )
    return bytes(buf)


class ElfPageAlignTest(unittest.TestCase):

    def test_old_4k_library_fails_check_and_strict_verify(self):
        # 4 KB 对齐的旧库：p_align=0x1000，且 p_offset/p_vaddr 只对 4 KB 同余。
        data = make_elf([(0, 0, 0x200, 0x1000), (0x200, 0x2200, 0x80, 0x1000)])
        ok, _lines = mod.check_bytes(data)
        self.assertFalse(ok)
        problems = mod.strict_problems(data)
        self.assertTrue(any("p_align" in p for p in problems))
        self.assertTrue(any("同余" in p for p in problems))

    def test_fix_relayout_passes_strict_verify_and_preserves_content(self):
        original = make_elf([(0, 0, 0x200, 0x1000), (0x200, 0x2200, 0x80, 0x1000)])
        original = original[:0x200] + b"\xab" * 0x80
        rebuilt, _log = mod.relayout(original)
        self.assertIsNotNone(rebuilt)
        assert rebuilt is not None
        self.assertEqual([], mod.verify_equivalence(original, rebuilt))
        self.assertEqual([], mod.strict_problems(rebuilt))

        _ehdr, phdrs, _shdrs = mod.parse(rebuilt)
        loads = mod.load_segments(phdrs)
        self.assertEqual(2, len(loads))
        self.assertEqual(0, loads[0]["offset"])
        self.assertEqual(0x2200, loads[1]["vaddr"])  # p_vaddr 不变
        self.assertEqual(0, (loads[1]["vaddr"] - loads[1]["offset"]) % 0x4000)
        self.assertGreaterEqual(loads[1]["align"], 0x4000)
        self.assertEqual(
            b"\xab" * 0x80,
            rebuilt[loads[1]["offset"]:loads[1]["offset"] + 0x80],
        )
        # 已是 16 KB 对齐的文件重排是幂等的（无需改）。
        again, log = mod.relayout(rebuilt)
        self.assertIsNone(again)
        self.assertIn("已达标", log[0])

    def test_non_aarch64_is_rejected_by_strict_verify(self):
        data = make_elf([(0, 0, 0x200, 0x4000)], machine=0x3E)  # x86-64
        problems = mod.strict_problems(data)
        self.assertTrue(any("AArch64" in p for p in problems))

    def test_apk_entries_are_checked_including_dependency_libs(self):
        good = make_elf([(0, 0, 0x200, 0x4000)])
        bad = make_elf([(0, 0, 0x200, 0x1000)])
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "test.apk"
            with zipfile.ZipFile(apk, "w", zipfile.ZIP_DEFLATED) as zf:
                zf.writestr("lib/arm64-v8a/libgood.so", good)
                zf.writestr("lib/arm64-v8a/libbad.so", bad)
            entries = list(mod.iter_targets([str(apk)]))
        self.assertEqual(2, len(entries))
        by_name = {name: (data, probs) for name, data, _p, probs in entries}
        ok_good, _ = mod.check_bytes(by_name["test.apk!lib/arm64-v8a/libgood.so"][0])
        ok_bad, _ = mod.check_bytes(by_name["test.apk!lib/arm64-v8a/libbad.so"][0])
        self.assertTrue(ok_good)
        self.assertFalse(ok_bad)

    def test_stored_apk_entry_checks_zip_data_offset(self):
        good = make_elf([(0, 0, 0x200, 0x4000)])
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "stored.apk"
            with zipfile.ZipFile(apk, "w", zipfile.ZIP_STORED) as zf:
                zf.writestr("lib/arm64-v8a/libgood.so", good)
            entries = list(mod.iter_targets([str(apk)]))
        self.assertEqual(1, len(entries))
        _name, _data, _path, extra = entries[0]
        # zip 里紧挨着本地文件头存放、data offset 落在 0x44 附近，不应 16 KB 对齐。
        self.assertTrue(any("zip data offset" in p for p in extra))

    def test_cli_exit_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "libbad.so"
            bad.write_bytes(make_elf([(0, 0, 0x200, 0x1000)]))
            self.assertEqual(1, self._run(["--check", str(bad)]))
            self.assertEqual(0, self._run(["--fix", str(bad)]))
            self.assertEqual(0, self._run(["--verify", str(bad)]))

    def _run(self, argv) -> int:
        old = sys.argv
        try:
            sys.argv = [str(SCRIPT)] + list(argv)
            return mod.main()
        finally:
            sys.argv = old


if __name__ == "__main__":
    unittest.main()