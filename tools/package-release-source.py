#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Assemble a deterministic LGPL companion source archive with pinned libnfs/libsmb2 sources."""

import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
UPSTREAM_SOURCES = {
    "libnfs": (
        "https://codeload.github.com/sahlberg/libnfs/tar.gz/5b1bc60260b5ddac34900c5315010b88b73e7edd",
        "80b67a8905f7e2051245c6fadc1c4beb7a6481da278e7664fee146e3bbe4b0f1",
    ),
    "libsmb2": (
        "https://codeload.github.com/sahlberg/libsmb2/tar.gz/62a861a043fadb69ee375464efb17e94099f8f76",
        "b5a55dd1597f1de81f927015cf4cb865fe58ea48d80a0a6006f74c94eb915e29",
    ),
}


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
        for member in members:
            rel = member.name[len(prefix) :].lstrip("/")
            if not rel:
                continue
            out = (target_dir / rel).resolve()
            if target_dir.resolve() not in out.parents and out != target_dir.resolve():
                raise RuntimeError(f"Unsafe tar entry: {member.name}")
            if member.isdir():
                out.mkdir(parents=True, exist_ok=True)
            elif member.isfile():
                out.parent.mkdir(parents=True, exist_ok=True)
                src = tf.extractfile(member)
                if src is not None:
                    with src, out.open("wb") as dst:
                        shutil.copyfileobj(src, dst)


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

        third_party = stage / "third_party"
        for name, (url, expected_sha) in UPSTREAM_SOURCES.items():
            tarball = fetch_verified_tarball(name, url, expected_sha, tmp)
            extract_single_root(tarball, third_party / name)

        with tarfile.open(archive_path, "w:gz") as out_tf:
            out_tf.add(stage, arcname=stage.name)

    digest = sha256_file(archive_path)
    sums_file = out_dir / "SHA256SUMS"
    sums_file.write_text(f"{digest}  {archive_name}\n", encoding="utf-8")
    print(f"Created {archive_path} ({digest})")


if __name__ == "__main__":
    main()
