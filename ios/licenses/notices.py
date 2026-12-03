#!/usr/bin/env python3
"""Writes ios/App/THIRD-PARTY-NOTICES.txt (bundled in the app): every
third-party component in FLOpenVPN.xcframework, its licence and where to get
its source, in the format of the Android and desktop notices. Needs a built
ios/ovpn3 (ios/ovpn3/build.sh). libc++ is part of iOS and not bundled.

  python3 ios/licenses/notices.py
"""
import hashlib
import re
from pathlib import Path

ios = Path(__file__).resolve().parent.parent
ovpn3 = ios / "ovpn3"
output = ios / "App" / "THIRD-PARTY-NOTICES.txt"

texts = {}  # hash -> (number, title, text)


def ref(title, text):
    text = text.replace("\r\n", "\n").strip("\n") + "\n"
    h = hashlib.sha256(re.sub(r"\s+", " ", text).strip().encode()).hexdigest()[:16]
    if h not in texts:
        texts[h] = (len(texts) + 1, title, text)
    return f"[{texts[h][0]}] {title}"


version = (ovpn3 / "out" / "VERSION").read_text().split()  # openvpn3 release/3.11.8 <commit>
tag, commit = version[1], version[2]
src = ovpn3 / "build" / "openvpn3"
vcpkg = ovpn3 / "build" / "vcpkg_installed"
# Device and simulator builds use the same package versions and licences.
triplet = next(p for p in sorted(vcpkg.iterdir()) if p.name.startswith("arm64-ios"))


def vcpkg_version(pkg):
    status = (vcpkg / "vcpkg" / "status").read_text()
    for block in status.split("\n\n"):
        if re.search(rf"^Package: {re.escape(pkg)}$", block, re.M) and f"Architecture: {triplet.name}" in block:
            return re.search(r"^Version: (\S+)", block, re.M).group(1)
    raise SystemExit(f"vcpkg package {pkg} not installed")


def copyright(pkg):
    return ref("copyright (vcpkg)", (triplet / "share" / pkg / "copyright").read_text())


ossl, lz4, asio = vcpkg_version("openssl"), vcpkg_version("lz4"), vcpkg_version("asio")
entries = [
    ("OpenVPN 3 Core " + tag.split("/")[-1], [
        "Licence: MPL-2.0 (OpenVPN 3 Core is offered under AGPL-3.0-only or MPL-2.0; FabricLink uses it under MPL-2.0)",
        "Project: https://github.com/OpenVPN/openvpn3",
        f"Source:  https://github.com/OpenVPN/openvpn3/tree/{commit} ({tag})",
        "Note:    The client library, unmodified, with FabricLink's Objective-C wrapper.",
        "Licence text: " + ref("LICENSE.md", (src / "LICENSE.md").read_text()),
        "Licence text: " + ref("LICENSES/MPL-2.0.txt", (src / "LICENSES" / "MPL-2.0.txt").read_text()),
    ]),
    (f"OpenSSL {ossl}", [
        "Licence: Apache-2.0",
        "Project: https://www.openssl.org",
        f"Source:  https://github.com/openssl/openssl/releases/download/openssl-{ossl}/openssl-{ossl}.tar.gz",
        "Licence text: " + copyright("openssl"),
    ]),
    (f"LZ4 {lz4}", [
        "Licence: BSD-2-Clause",
        "Project: https://github.com/lz4/lz4",
        f"Source:  https://github.com/lz4/lz4/releases/download/v{lz4}/lz4-{lz4}.tar.gz",
        "Note:    Only the LZ4 library (the lib directory, BSD-2-Clause) is included.",
        "Licence text: " + copyright("lz4"),
    ]),
    (f"Asio {asio}", [
        "Licence: BSL-1.0",
        "Project: https://think-async.com/Asio/",
        f"Source:  https://github.com/chriskohlhoff/asio/archive/refs/tags/asio-{asio.replace('.', '-')}.tar.gz",
        "Licence text: " + copyright("asio"),
    ]),
]

rule = "=" * 78
out = ["FabricLink for iOS — third-party software notices", "",
       "FabricLink includes the third-party software listed below. Each entry gives",
       "its licence and project; the licence texts are at the end, numbered [n].", "",
       rule, "NATIVE LIBRARY (FLOPENVPN)", rule, ""]
for name, lines in entries:
    out.append(name)
    out += ["  " + l for l in lines]
    out.append("")
out += [rule, "LICENCE TEXTS", rule, ""]
for n, title, text in sorted(texts.values()):
    out += ["-" * 78, f"[{n}] {title}", "-" * 78, "", text]
output.write_text("\n".join(out))
print(output, len(texts), "texts")
