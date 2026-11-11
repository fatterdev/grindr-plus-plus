#!/usr/bin/env python3
"""Build the lab-only LSPatch loader variant used by Track F (PairIP loader/VM).

The product loader (``org.lsposed.lspatch.loader.LSPApplication``) always:
  1. reads ``assets/lspatch/origin.apk`` from the wrapper,
  2. extracts it to ``cache/lspatch/origin/<crc>.apk``,
  3. rewrites ``ApplicationInfo.sourceDir`` / ``publicSourceDir`` to that file.

This script rebuilds ``assets/lspatch/loader.dex`` with two lab edits:

* A2  - keep ``sourceDir`` on the wrapper APK and skip the extraction;
* A2L - A2 plus a ``LAB-A2 sourceDir`` log line (runtime proof).

It does not ship anything: the output jar is meant to be swapped into
``app/libs/lspatch.jar`` temporarily for a lab build and restored afterwards.

Tooling (not committed): baksmali/smali 2.5.2 plus dexlib2/util/jcommander/
guava/antlr jars.  Point ``--tools-dir`` at a directory containing them, or
pass the individual jars.  The exact smali snippets are asserted so a different
LSPatch build fails loudly instead of producing a silently wrong loader.
"""

from __future__ import annotations

import argparse
import hashlib
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ORIGINAL_BLOCK = """    .line 304
    invoke-virtual {v8}, Ljava/lang/Object;->toString()Ljava/lang/String;

    move-result-object v7

    iput-object v7, v10, Landroid/content/pm/ApplicationInfo;->sourceDir:Ljava/lang/String;

    .line 305
    invoke-virtual {v8}, Ljava/lang/Object;->toString()Ljava/lang/String;

    move-result-object v7

    iput-object v7, v10, Landroid/content/pm/ApplicationInfo;->publicSourceDir:Ljava/lang/String;"""

PATCHED_BLOCK = """    .line 304
    # LAB A2: keep ApplicationInfo.sourceDir/publicSourceDir on the wrapper APK.
    # The original assignment (extracted origin.apk) is intentionally disabled.
    nop

    .line 305
    nop"""

EXTRACT_BRANCH = "    if-nez v7, :cond_11a"
SKIP_EXTRACT = "    # LAB A2: never extract assets/lspatch/origin.apk; the wrapper is the sourceDir.\n    goto :cond_11a"

LOG_ANCHOR = """    .line 328
    invoke-static {v9, v1, v0}, Lde/robv/android/xposed/XposedHelpers;->setObjectField(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)V"""

LOG_INSERT = (
    LOG_ANCHOR
    + """

    # LAB A2L: prove which path ApplicationInfo.sourceDir kept at runtime.
    iget-object v1, v10, Landroid/content/pm/ApplicationInfo;->sourceDir:Ljava/lang/String;

    const-string v0, "LAB-A2 sourceDir"

    invoke-static {v0, v1}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I"""
)


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def classpath(tools: Path, names: list[str]) -> str:
    missing = [n for n in names if not (tools / n).is_file()]
    if missing:
        raise SystemExit(f"missing tools in {tools}: {', '.join(missing)}")
    return ";".join(str(tools / n) for n in names)


def run_java(java: str, cp: str, main: str, args: list[str]) -> None:
    cmd = [java, "-cp", cp, main, *args]
    print("+", " ".join(cmd))
    subprocess.run(cmd, check=True)


def extract_loader(jar: Path, out: Path) -> None:
    with zipfile.ZipFile(jar) as zf:
        out.write_bytes(zf.read("assets/lspatch/loader.dex"))


def rebuild_jar(src_jar: Path, out_jar: Path, loader: Path) -> None:
    with (
        zipfile.ZipFile(src_jar) as zin,
        zipfile.ZipFile(out_jar, "w", zipfile.ZIP_DEFLATED) as zout,
    ):
        for info in zin.infolist():
            if info.filename == "assets/lspatch/loader.dex":
                continue
            zout.writestr(info, zin.read(info.filename))
        zout.writestr("assets/lspatch/loader.dex", loader.read_bytes())


def patch_smali(smali: Path, mode: str) -> None:
    app = smali / "org" / "lsposed" / "lspatch" / "loader" / "LSPApplication.smali"
    text = app.read_text(encoding="utf-8")

    if text.count(ORIGINAL_BLOCK) != 1:
        raise SystemExit("sourceDir/publicSourceDir block not found exactly once")
    text = text.replace(ORIGINAL_BLOCK, PATCHED_BLOCK)

    if text.count(EXTRACT_BRANCH) != 1:
        raise SystemExit("origin.apk extraction branch not found exactly once")
    text = text.replace(EXTRACT_BRANCH, SKIP_EXTRACT)

    if mode == "a2l":
        if text.count(LOG_ANCHOR) != 1:
            raise SystemExit("setObjectField anchor not found exactly once")
        text = text.replace(LOG_ANCHOR, LOG_INSERT)

    app.write_text(text, encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--lspatch-jar",
        type=Path,
        default=Path("app/libs/lspatch.jar"),
        help="input fat LSPatch jar (default: app/libs/lspatch.jar)",
    )
    parser.add_argument(
        "--tools-dir",
        type=Path,
        required=True,
        help="directory with baksmali/smali 2.5.2 and their runtime jars",
    )
    parser.add_argument(
        "--work-dir",
        type=Path,
        default=Path("tmp-grid-lab/lspatch-loader-lab"),
        help="lab scratch directory (git-ignored)",
    )
    parser.add_argument(
        "--out-jar",
        type=Path,
        default=None,
        help="output lab jar (default: <work-dir>/lspatch-lab-<mode>.jar)",
    )
    parser.add_argument("--mode", choices=("a2", "a2l"), default="a2")
    parser.add_argument(
        "--java",
        default=shutil.which("java") or "java",
        help="java executable (use the JBR/JDK 17 java)",
    )
    args = parser.parse_args()

    if not args.lspatch_jar.is_file():
        raise SystemExit(f"missing input jar: {args.lspatch_jar}")
    tools = args.tools_dir
    work = args.work_dir
    work.mkdir(parents=True, exist_ok=True)
    out_jar = args.out_jar or (work / f"lspatch-lab-{args.mode}.jar")

    baksmali_cp = classpath(
        tools,
        [
            "baksmali-2.5.2.jar",
            "dexlib2-2.5.2.jar",
            "util-2.5.2.jar",
            "jcommander-1.64.jar",
            "guava-27.1-android.jar",
        ],
    )
    smali_cp = classpath(
        tools,
        [
            "smali-2.5.2.jar",
            "dexlib2-2.5.2.jar",
            "util-2.5.2.jar",
            "jcommander-1.64.jar",
            "guava-27.1-android.jar",
            "antlr-3.5.2.jar",
            "antlr-runtime-3.5.2.jar",
            "stringtemplate-3.2.1.jar",
        ],
    )

    original_dex = work / "loader-original.dex"
    extract_loader(args.lspatch_jar, original_dex)
    print(f"input loader.dex sha256={sha256(original_dex)}")

    smali_dir = work / f"smali-loader-{args.mode}"
    if smali_dir.exists():
        shutil.rmtree(smali_dir)
    run_java(
        args.java,
        baksmali_cp,
        "org.jf.baksmali.Main",
        ["d", str(original_dex), "-o", str(smali_dir)],
    )
    patch_smali(smali_dir, args.mode)

    patched_dex = work / f"loader-{args.mode}.dex"
    run_java(
        args.java,
        smali_cp,
        "org.jf.smali.Main",
        ["assemble", str(smali_dir), "-o", str(patched_dex)],
    )
    print(f"patched loader.dex sha256={sha256(patched_dex)}")

    rebuild_jar(args.lspatch_jar, out_jar, patched_dex)
    print(f"lab jar: {out_jar} ({out_jar.stat().st_size} bytes)")
    print("remember to restore app/libs/lspatch.jar after the lab build")
    return 0


if __name__ == "__main__":
    sys.exit(main())
