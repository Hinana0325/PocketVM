#!/usr/bin/env python3
"""检查 / 修正 arm64 ELF 的 PT_LOAD 页对齐（Android 16 KB 页要求 p_align >= 0x4000）。

用法：
  python scripts/elf-page-align.py --check  <目录或文件...>
  python scripts/elf-page-align.py --fix    <目录或文件...>
  python scripts/elf-page-align.py --verify <目录或文件...>

为什么需要：Android 15+ 的 16 KB 页设备上，linker64 对每个 PT_LOAD 要求
`p_align >= 0x4000` **并且** `p_offset ≡ p_vaddr (mod 0x4000)`；不满足会被拒绝加载
（`empty/misaligned PT_LOAD`）。Android 17 装机还会弹「此应用不符合 16 KB 对齐要求」
并逐个列出未对齐的库。执行层本体（QEMU / Inferno）构建时带了
`-Wl,-z,max-page-size=16384`，但 glib/nettle/gmp/lzfse/libpng/libtasn1 这批从
Alpine 交叉链取来的依赖库没带，仍是 0x1000。

--fix 做什么：不改代码、不改符号、不改 p_vaddr——只重排文件布局。每个 PT_LOAD 段整体
搬到「下一个 16 KB 页边界 + (p_vaddr % 16 KB)」处，于是段与段之间不再共享 16 KB 页
（这正是 `max-page-size=16384` 链出来的形态），p_align 提到 0x4000。段内容逐字节复制，
所以运行时内存布局与改动前完全相同。段之间原有空洞、以及不属于任何段的 section
（symtab/strtab/debug…）按顺序追加到段区之后，section 头表放文件末尾。

不能修的情况：第一段 p_offset 必须为 0（ELF 头要在文件开头）且 p_vaddr 得是
0x4000 的倍数；否则只能重新链接，脚本会报「需重建」并以非 0 退出。
"""

from __future__ import annotations

import argparse
import struct
import sys
from pathlib import Path

PT_LOAD = 1
SHT_NULL = 0
SHT_NOBITS = 8
PAGE = 0x4000

# Elf64_Ehdr 偏移
EHDR_SHoff = 40
# Elf64_Phdr 偏移
PHDR_Poffset = 8
PHDR_Palign = 48
PHDR_SIZE = 56
# Elf64_Shdr 偏移
SHDR_Shoffset = 24
SHDR_Size = 64


def _u16(data: bytes, off: int) -> int:
    return struct.unpack_from("<H", data, off)[0]


def _u32(data: bytes, off: int) -> int:
    return struct.unpack_from("<I", data, off)[0]


def _u64(data: bytes, off: int) -> int:
    return struct.unpack_from("<Q", data, off)[0]


def _align_up(value: int, alignment: int) -> int:
    if alignment <= 1:
        return value
    return (value + alignment - 1) // alignment * alignment


def parse(data: bytes):
    """返回 (ehdr 字典, phdrs 列表, shdrs 列表)。只支持 ELF64 little-endian。"""
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise ValueError("不是 ELF 文件")
    if data[4] != 2 or data[5] != 1:
        raise ValueError("只支持 ELF64 little-endian")

    ph_off = _u64(data, 32)
    sh_off = _u64(data, EHDR_SHoff)
    ehdr = {
        "e_machine": _u16(data, 18),
        "e_phoff": ph_off,
        "e_shoff": sh_off,
        "e_ehsize": _u16(data, 52),
        "e_phentsize": _u16(data, 54),
        "e_phnum": _u16(data, 56),
        "e_shentsize": _u16(data, 58),
        "e_shnum": _u16(data, 60),
    }

    phdrs = []
    for i in range(ehdr["e_phnum"]):
        base = ph_off + i * ehdr["e_phentsize"]
        phdrs.append(
            {
                "index": i,
                "type": _u32(data, base),
                "flags": _u32(data, base + 4),
                "offset": _u64(data, base + PHDR_Poffset),
                "vaddr": _u64(data, base + 16),
                "filesz": _u64(data, base + 32),
                "memsz": _u64(data, base + 40),
                "align": _u64(data, base + PHDR_Palign),
                "base": base,
            }
        )

    shdrs = []
    if sh_off and ehdr["e_shnum"]:
        for i in range(ehdr["e_shnum"]):
            base = sh_off + i * ehdr["e_shentsize"]
            shdrs.append(
                {
                    "index": i,
                    "type": _u32(data, base + 4),
                    "addr": _u64(data, base + 16),
                    "offset": _u64(data, base + SHDR_Shoffset),
                    "size": _u64(data, base + 32),
                    "addralign": _u64(data, base + 48),
                    "base": base,
                }
            )
    return ehdr, phdrs, shdrs


def load_segments(phdrs) -> list[dict]:
    return sorted((p for p in phdrs if p["type"] == PT_LOAD), key=lambda p: p["offset"])


def check_one(path: Path) -> tuple[bool, list[str]]:
    data = path.read_bytes()
    _ehdr, phdrs, _shdrs = parse(data)
    lines: list[str] = []
    ok = True
    for ph in load_segments(phdrs):
        aligned = ph["align"] >= PAGE
        congruent = (ph["vaddr"] - ph["offset"]) % PAGE == 0
        good = aligned and congruent
        ok = ok and good
        state = "ok" if good else ("需重建" if not congruent else "可改")
        lines.append(
            f"  LOAD[{ph['index']}] offset=0x{ph['offset']:x} vaddr=0x{ph['vaddr']:x} "
            f"filesz=0x{ph['filesz']:x} flags=0x{ph['flags']:x} "
            f"align=0x{ph['align']:x} → {state}"
        )
    if not load_segments(phdrs):
        ok = False
        lines.append("  没有任何 PT_LOAD 段")
    return ok, lines


def relayout(data: bytes) -> tuple[bytes | None, list[str]]:
    """重排文件布局，返回 (新内容 或 None 表示无需改, 说明行)。"""
    ehdr, phdrs, shdrs = parse(data)
    loads = load_segments(phdrs)
    if not loads:
        raise ValueError("没有 PT_LOAD 段")

    needs = [
        ph
        for ph in loads
        if ph["align"] < PAGE or (ph["vaddr"] - ph["offset"]) % PAGE != 0
    ]
    if not needs:
        return None, ["  已达标，未改动"]

    log: list[str] = []
    first = loads[0]
    head_end = max(ehdr["e_ehsize"], ehdr["e_phoff"] + ehdr["e_phnum"] * ehdr["e_phentsize"])
    if first["offset"] != 0 or first["vaddr"] % PAGE != 0 or first["filesz"] < head_end:
        raise ValueError(
            "第一段必须从文件偏移 0 开始、vaddr 是 0x4000 的倍数、且覆盖 ELF 头与程序头表；"
            "这个文件只能重新链接"
        )

    out = bytearray()
    place: dict[int, int] = {}
    for i, ph in enumerate(loads):
        # 每段从「新的 16 KB 页边界 + vaddr 在页内偏移」开始：段与段不再共享 16 KB 页，
        # 这正是 -Wl,-z,max-page-size=16384 链出来的形态。
        target = 0 if i == 0 else _align_up(len(out), PAGE) + (ph["vaddr"] % PAGE)
        if target < len(out):
            raise ValueError(f"LOAD[{ph['index']}] 布局冲突")
        out += b"\x00" * (target - len(out))
        chunk = data[ph["offset"] : ph["offset"] + ph["filesz"]]
        if len(chunk) != ph["filesz"]:
            raise ValueError(f"LOAD[{ph['index']}] 内容越界")
        out += chunk
        place[ph["offset"]] = target
        log.append(
            f"  LOAD[{ph['index']}] offset 0x{ph['offset']:x} → 0x{target:x}"
            f"，align 0x{ph['align']:x} → 0x{PAGE:x}"
        )
        ph["new_offset"] = target

    def owner(old_off: int, size: int) -> int | None:
        for ph in loads:
            if ph["offset"] <= old_off and old_off + size <= ph["offset"] + ph["filesz"]:
                return ph["offset"]
        return None

    # 段外 section（symtab/strtab/shstrtab/comment/debug…）追加到段区之后。
    for sh in shdrs:
        if sh["type"] in (SHT_NULL,) or sh["size"] == 0:
            continue
        holder = owner(sh["offset"], sh["size"])
        if holder is not None:
            sh["new_offset"] = place[holder] + (sh["offset"] - holder)
            continue
        align = sh["addralign"]
        if align <= 1 or align & (align - 1):
            align = 8
        align = min(align, 0x1000)
        target = _align_up(len(out), align)
        out += b"\x00" * (target - len(out))
        out += data[sh["offset"] : sh["offset"] + sh["size"]]
        sh["new_offset"] = target

    # section 头表放文件末尾。
    new_shoff = 0
    if shdrs:
        new_shoff = _align_up(len(out), 8)
        out += b"\x00" * (new_shoff - len(out))
        out += data[ehdr["e_shoff"] : ehdr["e_shoff"] + ehdr["e_shnum"] * ehdr["e_shentsize"]]

    # 回填：程序头的 p_offset / p_align。
    # 非 LOAD 的程序头（PT_PHDR / PT_INTERP / PT_DYNAMIC / PT_NOTE / PT_TLS /
    # PT_GNU_RELRO / PT_GNU_EH_FRAME…）也描述文件里的位置，一并跟着所属段搬家，
    # 否则 readelf -l 会自相矛盾，严格的加载器也可能按 p_offset 校验。
    for ph in phdrs:
        if ph["type"] == PT_LOAD:
            if "new_offset" in ph:
                struct.pack_into("<Q", out, ph["base"] + PHDR_Poffset, ph["new_offset"])
            struct.pack_into("<Q", out, ph["base"] + PHDR_Palign, max(ph["align"], PAGE))
            continue
        holder = owner(ph["offset"], max(ph["filesz"], 1) if ph["filesz"] else 1)
        if holder is not None and ph["type"] != 0:
            struct.pack_into(
                "<Q", out, ph["base"] + PHDR_Poffset, place[holder] + (ph["offset"] - holder)
            )

    # 回填：section 的 sh_offset。
    for sh in shdrs:
        if "new_offset" in sh:
            struct.pack_into(
                "<Q", out, new_shoff + sh["index"] * ehdr["e_shentsize"] + SHDR_Shoffset,
                sh["new_offset"],
            )

    # 回填：e_shoff。
    if shdrs:
        struct.pack_into("<Q", out, EHDR_SHoff, new_shoff)

    return bytes(out), log


def verify_equivalence(original: bytes, rebuilt: bytes) -> list[str]:
    """逐段比对：每个 PT_LOAD 的内容必须与原文件对应段逐字节相同。

    第一段（p_offset=0）里的 ELF 头与程序头表本来就要改（p_offset/p_align、e_shoff），
    所以对这一段只比头区之后的部分。
    """
    problems: list[str] = []
    old_ehdr, old_phdrs, _ = parse(original)
    _new_ehdr, new_phdrs, _ = parse(rebuilt)
    old_loads = load_segments(old_phdrs)
    new_loads = load_segments(new_phdrs)
    if len(old_loads) != len(new_loads):
        problems.append("PT_LOAD 数量变了")
        return problems
    head_end = max(
        old_ehdr["e_ehsize"],
        old_ehdr["e_phoff"] + old_ehdr["e_phnum"] * old_ehdr["e_phentsize"],
    )
    for old, new in zip(old_loads, new_loads):
        if old["vaddr"] != new["vaddr"]:
            problems.append(f"LOAD[{new['index']}] p_vaddr 变了")
        if old["filesz"] != new["filesz"] or old["memsz"] != new["memsz"]:
            problems.append(f"LOAD[{new['index']}] p_filesz/p_memsz 变了")
        if old["flags"] != new["flags"]:
            problems.append(f"LOAD[{new['index']}] p_flags 变了")
        skip = head_end if old["offset"] == 0 else 0
        a = original[old["offset"] + skip : old["offset"] + old["filesz"]]
        b = rebuilt[new["offset"] + skip : new["offset"] + new["filesz"]]
        if a != b:
            problems.append(f"LOAD[{new['index']}] 段内容与原文件不一致")
        if new["align"] < PAGE:
            problems.append(f"LOAD[{new['index']}] p_align 仍 < 0x4000")
        if (new["vaddr"] - new["offset"]) % PAGE != 0:
            problems.append(f"LOAD[{new['index']}] 改完后仍不同余")
        if new["filesz"] == 0:
            continue  # 纯 NOBITS 段不占文件页，不参与“共享页”判断
        for other in new_loads:
            if other is new or other["filesz"] == 0:
                continue
            # 段在文件里不能与其他段共享 16 KB 页（头尾都要独占页边界）
            if other["offset"] // PAGE == new["offset"] // PAGE:
                problems.append(f"LOAD[{new['index']}] 与 LOAD[{other['index']}] 共享 16 KB 页头")
            if new["filesz"] and (new["offset"] + new["filesz"] - 1) // PAGE == other["offset"] // PAGE:
                problems.append(f"LOAD[{new['index']}] 尾部与 LOAD[{other['index']}] 共享页")

    # section 头表本身要自洽：section 的文件区间必须落在新文件内，且互不重叠。
    new_ehdr, _new_phdrs2, new_shdrs = parse(rebuilt)
    if new_shdrs:
        sh_table_start = new_ehdr["e_shoff"]
        if sh_table_start + new_ehdr["e_shnum"] * new_ehdr["e_shentsize"] > len(rebuilt):
            problems.append("section 头表越界")
        ranges = []
        for sh in new_shdrs:
            if sh["type"] in (SHT_NULL, SHT_NOBITS) or sh["size"] == 0:
                continue
            if sh["offset"] + sh["size"] > len(rebuilt):
                problems.append(f"section[{sh['index']}] 越界")
                continue
            ranges.append((sh["offset"], sh["offset"] + sh["size"], sh["index"]))
        ranges.sort()
        for (a_start, a_end, a_idx), (b_start, _b_end, b_idx) in zip(ranges, ranges[1:]):
            if a_end > b_start:
                problems.append(f"section[{a_idx}] 与 section[{b_idx}] 文件区间重叠")
    return problems


def collect(targets: list[str]) -> list[Path]:
    paths: list[Path] = []
    for target in targets:
        path = Path(target)
        if path.is_dir():
            paths.extend(sorted(path.glob("*.so")))
        elif path.exists():
            paths.append(path)
        else:
            print(f"跳过（不存在）：{target}", file=sys.stderr)
    return paths


def main() -> int:
    ap = argparse.ArgumentParser()
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--fix", action="store_true")
    mode.add_argument("--verify", action="store_true")
    ap.add_argument("targets", nargs="+")
    args = ap.parse_args()

    bad = 0
    for path in collect(args.targets):
        try:
            data = path.read_bytes()
            if args.fix:
                rebuilt, log = relayout(data)
                for line in log:
                    print(f"{path.name}: {line.strip()}" if not line.startswith("  ") else f"{path.name}: {line.strip()}")
                if rebuilt is None:
                    continue
                problems = verify_equivalence(data, rebuilt)
                if problems:
                    print(f"{path.name}: 自检失败，未写回")
                    for p in problems:
                        print(f"    - {p}")
                    bad += 1
                    continue
                path.write_bytes(rebuilt)
                print(
                    f"{path.name}: 已重排（{len(data)} → {len(rebuilt)} 字节，"
                    f"段内容逐字节一致）"
                )
            else:
                ok, lines = check_one(path)
                print(f"{path.name}: {'全部满足 16 KB 要求' if ok else '不满足 16 KB 要求'}")
                for line in lines:
                    print(line)
                if not ok:
                    bad += 1
        except Exception as exc:  # noqa: BLE001 - 报告即可，别中断整批
            print(f"{path.name}: 失败（{exc}）")
            bad += 1
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
