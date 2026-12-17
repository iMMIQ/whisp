#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Check Git candidates and staged blobs without printing matched secret values."""

from pathlib import Path
import ipaddress
import hashlib
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
RULES = {
    "personal filesystem path": re.compile(
        r"/(?:home|Users|mnt|media)/[^\s\"'<>]+|[A-Za-z]:\\Users\\", re.I
    ),
    "private key material": re.compile(r"-----BEGIN (?:[A-Z ]+ )?PRIVATE KEY-----"),
    "access token": re.compile(
        r"\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[A-Z0-9]{16})\b"
    ),
    "literal signing password": re.compile(
        r"(?:storePassword|keyPassword)\s*[=:]\s*[\"'][^\"']+[\"']"
    ),
}
PROPERTIES_PASSWORD = re.compile(r"^\s*(?:storePassword|keyPassword)\s*[=:]\s*\S+")
IPV4 = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")
IPV6_PRIVATE = re.compile(
    r"(?<![0-9A-Fa-f:])(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):[0-9a-f:]{2,}(?![0-9A-Fa-f:])",
    re.I,
)
ALLOWED_TEST_IPS = {"10.0.2.2", "127.0.0.1"}
BLOCKED_SUFFIXES = {
    ".p12",
    ".pfx",
    ".pem",
    ".key",
    ".jks",
    ".keystore",
    ".apk",
    ".aab",
    ".apks",
    ".mp3",
    ".m4a",
    ".flac",
    ".wav",
    ".ogg",
    ".opus",
    ".aac",
    ".mp4",
    ".m4v",
    ".mkv",
    ".webm",
    ".mov",
    ".3gp",
    ".ts",
    ".m2ts",
    ".mpg",
    ".mpeg",
    ".db",
    ".sqlite",
    ".log",
    ".zip",
}
SYNTHETIC_FIXTURES = {
    "app/src/androidTest/assets/video-portrait-example.mp4": "6a6a356d58d2f3bee2dc4b3cc483a8b8b7aa1599f122fae133e2c7807ea6a896",
    "app/src/androidTest/assets/video-example.mp4": "ce8830c5f7aed6acd87f15d668cb315288bda07c0884a384af62ff6f5ba580d4",
}

BLOCKED_PARTS = {
    ".cxx",
    ".signing",
    ".gradle",
    ".kotlin",
    ".venv",
    "build",
    "fixtures",
    "screenshots",
    "artifacts",
}


def git(*args):
    return subprocess.check_output(["git", "-C", str(ROOT), *args])


def inspect(name, data, origin):
    if name in SYNTHETIC_FIXTURES:
        if hashlib.sha256(data).hexdigest() == SYNTHETIC_FIXTURES[name]:
            return []
        return [f"{origin}:{name}:0: synthetic fixture checksum changed"]
    findings = []
    path = Path(name)
    if (
        BLOCKED_PARTS.intersection(path.parts)
        or path.suffix.lower() in BLOCKED_SUFFIXES
        or path.name == "local.properties"
        or path.name.startswith(".env")
    ):
        findings.append((0, "excluded private or generated file"))
    if name == "gradle/wrapper/gradle-wrapper.jar":
        return findings
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return findings + [(0, "unreviewed binary file")]
    is_config_file = path.suffix.lower() in {
        ".properties",
        ".cfg",
        ".ini",
    } or path.name.startswith(".env")
    for number, line in enumerate(text.splitlines(), 1):
        if is_config_file and PROPERTIES_PASSWORD.search(line):
            findings.append((number, "literal signing password"))
        for label, rule in RULES.items():
            # A share named /media/ in an example URL is not a host mount path.
            candidate = (
                re.sub(r"\b(?:https?|smb|nfs|content)://[^\s\"'<>]+", "", line)
                if label == "personal filesystem path"
                else line
            )
            if rule.search(candidate):
                findings.append((number, label))
        for match in IPV4.finditer(line):
            value = match.group()
            try:
                address = ipaddress.IPv4Address(value)
            except ipaddress.AddressValueError:
                continue
            first, second, _, _ = address.packed
            if (
                first == 10
                or (first == 100 and 64 <= second <= 127)
                or (first == 169 and second == 254)
                or (first == 172 and 16 <= second <= 31)
                or (first == 192 and second == 168)
            ) and value not in ALLOWED_TEST_IPS:
                findings.append((number, "private network address"))
        for match in IPV6_PRIVATE.finditer(line):
            try:
                v6 = ipaddress.IPv6Address(match.group())
            except ipaddress.AddressValueError:
                continue
            if v6.is_private or v6.is_link_local:
                findings.append((number, "private IPv6 address"))
    return [f"{origin}:{name}:{line}: {label}" for line, label in findings]


def main():
    try:
        candidates = git(
            "ls-files", "--cached", "--others", "--exclude-standard", "-z"
        ).split(b"\0")
        staged = git("ls-files", "--stage", "-z").split(b"\0")
    except subprocess.CalledProcessError:
        sys.exit("Run this check in an initialized Git repository.")
    findings = []
    checked = 0
    for raw in sorted(set(candidates) - {b""}):
        name = raw.decode()
        path = ROOT / name
        if path.is_symlink():
            findings.append(f"working:{name}:0: symlink requires manual review")
        elif path.is_file():
            findings.extend(inspect(name, path.read_bytes(), "working"))
            checked += 1
    for record in filter(None, staged):
        metadata, raw = record.split(b"\t", 1)
        mode, blob, stage = metadata.split()
        name = raw.decode()
        if stage != b"0" or mode in (b"120000", b"160000"):
            findings.append(f"staged:{name}:0: unresolved, symlink, or gitlink entry")
        else:
            findings.extend(
                inspect(name, git("cat-file", "blob", blob.decode()), "staged")
            )
    if findings:
        print("Public content check failed (values withheld):")
        for finding in sorted(set(findings)):
            print(finding)
        return 1
    print(
        f"Public content check passed for {checked} candidate files and their staged versions."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
