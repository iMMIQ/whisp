#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Assemble a deterministic LGPL companion source archive with pinned libnfs/libsmb2 sources."""

import argparse
import gzip
import hashlib
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
CMAKE_LISTS_REL = Path("core") / "native" / "src" / "main" / "cpp" / "CMakeLists.txt"
CMAKE_LISTS = ROOT / CMAKE_LISTS_REL
FETCHCONTENT_PATTERN = re.compile(
    r"FetchContent_Declare\(\s*(libnfs|libsmb2)\b"
    r".*?\bURL\s+(\S+)"
    r".*?\bURL_HASH\s+SHA256=([0-9a-fA-F]{64})\b",
    re.S,
)


def load_upstream_sources(cmake_path: Path = CMAKE_LISTS) -> dict[str, tuple[str, str]]:
    text = cmake_path.read_text(encoding="utf-8")
    sources = {
        match.group(1): (match.group(2), match.group(3).lower())
        for match in FETCHCONTENT_PATTERN.finditer(text)
    }
    missing = {"libnfs", "libsmb2"} - sources.keys()
    if missing:
        raise RuntimeError(
            f"Missing pinned upstream sources in {cmake_path}: {', '.join(sorted(missing))}"
        )
    return {name: sources[name] for name in ("libnfs", "libsmb2")}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_verified_tarball(name: str, url: str, expected_sha: str, dest: Path) -> Path:
    archive = dest / f"{name}.tar.gz"
    urllib.request.urlretrieve(url, archive)
    actual = sha256_file(archive)
    if actual != expected_sha:
        raise RuntimeError(
            f"{name} SHA-256 mismatch: expected {expected_sha}, got {actual}"
        )
    return archive


def extract_single_root(archive: Path, target_dir: Path) -> None:
    with tarfile.open(archive, "r:gz") as tf:
        members = tf.getmembers()
        if not members:
            raise RuntimeError(f"Empty tarball: {archive}")
        prefix = members[0].name.split("/", 1)[0]
        target_dir.mkdir(parents=True, exist_ok=True)
        resolved_target = target_dir.resolve()
        for member in members:
            rel = member.name[len(prefix) :].lstrip("/")
            if not rel:
                continue
            out = (target_dir / rel).resolve()
            if resolved_target not in out.parents and out != resolved_target:
                raise RuntimeError(f"Unsafe tar entry: {member.name}")
            if member.isdir():
                out.mkdir(parents=True, exist_ok=True)
            elif member.isfile():
                out.parent.mkdir(parents=True, exist_ok=True)
                src = tf.extractfile(member)
                if src is not None:
                    with src, out.open("wb") as dst:
                        shutil.copyfileobj(src, dst)
                    mode = 0o755 if (member.mode & 0o111) else 0o644
                    os.chmod(out, mode)


def commit_timestamp(ref: str) -> int:
    raw = subprocess.check_output(
        ["git", "-C", str(ROOT), "show", "-s", "--format=%ct", ref],
        text=True,
    ).strip()
    return int(raw)


def write_deterministic_targz(stage: Path, archive_path: Path, mtime: int) -> None:
    entries: list[Path] = [stage]
    for root, dirs, files in os.walk(stage):
        dirs.sort()
        files.sort()
        root_path = Path(root)
        for name in dirs:
            entries.append(root_path / name)
        for name in files:
            entries.append(root_path / name)

    entries.sort(key=lambda p: p.relative_to(stage.parent).as_posix())

    with archive_path.open("wb") as raw_fh:
        with gzip.GzipFile(
            filename="",
            mode="wb",
            fileobj=raw_fh,
            compresslevel=9,
            mtime=0,
        ) as gz_fh:
            with tarfile.open(
                fileobj=gz_fh,
                mode="w",
                format=tarfile.PAX_FORMAT,
            ) as out_tf:
                for path in entries:
                    arcname = path.relative_to(stage.parent).as_posix()
                    st = path.lstat()
                    info = tarfile.TarInfo(name=arcname)
                    info.uid = 0
                    info.gid = 0
                    info.uname = ""
                    info.gname = ""
                    info.mtime = mtime
                    if stat.S_ISDIR(st.st_mode):
                        info.type = tarfile.DIRTYPE
                        info.mode = 0o755
                        info.size = 0
                        out_tf.addfile(info)
                    elif stat.S_ISREG(st.st_mode):
                        info.type = tarfile.REGTYPE
                        info.mode = 0o755 if (st.st_mode & 0o111) else 0o644
                        info.size = st.st_size
                        with path.open("rb") as src:
                            out_tf.addfile(info, src)
                    else:
                        raise RuntimeError(f"Unsupported non-regular entry: {arcname}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True, help="Release version (e.g. 0.5.0)")
    parser.add_argument(
        "--output-dir",
        type=Path,
        required=True,
        help="Output directory for the companion source archive and SHA256SUMS",
    )
    parser.add_argument(
        "--ref",
        default="HEAD",
        help="Git ref to export (default: HEAD)",
    )
    args = parser.parse_args()
    out_dir = args.output_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    archive_name = f"whisp-{args.version}-source.tar.gz"
    archive_path = out_dir / archive_name
    mtime = commit_timestamp(args.ref)

    with tempfile.TemporaryDirectory() as tmp_str:
        tmp = Path(tmp_str)
        stage = tmp / f"whisp-{args.version}"
        stage.mkdir(parents=True, exist_ok=True)
        repo_tar = tmp / "repo.tar"
        subprocess.run(
            [
                "git",
                "-C",
                str(ROOT),
                "archive",
                "--format=tar",
                "-o",
                str(repo_tar),
                args.ref,
            ],
            check=True,
        )
        with tarfile.open(repo_tar, "r:") as tf:
            tf.extractall(stage, filter="data")

        upstream_sources = load_upstream_sources(stage / CMAKE_LISTS_REL)
        third_party = stage / "third_party"
        for name, (url, expected_sha) in upstream_sources.items():
            tarball = fetch_verified_tarball(name, url, expected_sha, tmp)
            extract_single_root(tarball, third_party / name)

        write_deterministic_targz(stage, archive_path, mtime)

    digest = sha256_file(archive_path)
    sums_file = out_dir / "SHA256SUMS"
    sums_file.write_text(f"{digest}  {archive_name}\n", encoding="utf-8")
    print(f"Created {archive_path} ({digest})")


if __name__ == "__main__":
    main()
