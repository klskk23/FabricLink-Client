#!/usr/bin/env python3
"""Writes app/src/main/assets/THIRD-PARTY-NOTICES.txt: every third-party
component in the release APK, its licence and where to get its source, in the
desktop's format (desktop/app/scripts/notices.mjs). Run by generate.sh.

  notices.py <deps.txt> <gradle cache> <ovpn3 dir> <ndk dir> <output>

deps.txt is `gradlew :app:dependencies --configuration releaseRuntimeClasspath`;
POMs and jars come from the Gradle cache (modules-2/files-2.1), the native
components from the ovpn3 build (openvpn3 checkout, vcpkg copyright files) and
the NDK (libc++).
"""
import hashlib
import re
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

deps_file, cache, ovpn3, ndk, output = (Path(a) for a in sys.argv[1:6])
here = Path(__file__).resolve().parent
files = cache / "modules-2" / "files-2.1"

# ---- licence texts, each distinct text once ---------------------------------

texts = {}  # hash -> text


def text_ref(text):
    text = text.replace("\r\n", "\n").strip("\n") + "\n"
    h = hashlib.sha256(re.sub(r"\s+", " ", text).strip().encode()).hexdigest()[:16]
    texts.setdefault(h, text)
    return h


APACHE = (here / "Apache-2.0.txt").read_text()

# ---- native library ----------------------------------------------------------

version_line = (ovpn3 / "out" / "VERSION").read_text().split()  # openvpn3 release/3.11.8 <commit>
ovpn3_tag, ovpn3_commit = version_line[1], version_line[2]
src = ovpn3 / "build" / "openvpn3"
vcpkg = next((ovpn3 / "build").glob("*/vcpkg_installed"))
triplet = next(p for p in vcpkg.iterdir() if p.name.endswith("-android"))


def vcpkg_version(pkg):
    status = (vcpkg / "vcpkg" / "status").read_text()
    for block in status.split("\n\n"):
        if re.search(rf"^Package: {re.escape(pkg)}$", block, re.M) and f"Architecture: {triplet.name}" in block:
            return re.search(r"^Version: (\S+)", block, re.M).group(1)
    raise SystemExit(f"vcpkg package {pkg} not installed")


def vcpkg_copyright(pkg):
    return [{"file": "copyright (vcpkg)", "text": text_ref((triplet / "share" / pkg / "copyright").read_text())}]


def llvm_license():
    lines = (ndk / "NOTICE.toolchain").read_text().splitlines()
    start = lines.index("The LLVM Project is under the Apache License v2.0 with LLVM Exceptions:") - 1
    legacy = next(i for i in range(start, len(lines)) if lines[i].startswith("Legacy LLVM License"))
    end = next(i for i in range(legacy + 2, len(lines)) if lines[i].startswith("====="))
    return "\n".join(lines[start:end]).rstrip()


ndk_release = re.search(r"Pkg.ReleaseName = (\S+)", (ndk / "source.properties").read_text()).group(1)
openssl, lz4, asio = (vcpkg_version(p) for p in ("openssl", "lz4", "asio"))
native = [
    {
        "name": "OpenVPN 3 Core", "version": ovpn3_tag.rsplit("/", 1)[-1],
        "license": "MPL-2.0 (OpenVPN 3 Core is offered under AGPL-3.0-only or MPL-2.0; FabricLink uses it under MPL-2.0)",
        "url": "https://github.com/OpenVPN/openvpn3",
        "source": f"https://github.com/OpenVPN/openvpn3/tree/{ovpn3_commit} ({ovpn3_tag})",
        "note": "The client library and its Java bindings (generated with SWIG), unmodified.",
        "files": [
            {"file": "LICENSE.md", "text": text_ref((src / "LICENSE.md").read_text())},
            {"file": "LICENSES/MPL-2.0.txt", "text": text_ref((src / "LICENSES" / "MPL-2.0.txt").read_text())},
        ],
    },
    {
        "name": "OpenSSL", "version": openssl, "license": "Apache-2.0", "url": "https://www.openssl.org",
        "source": f"https://github.com/openssl/openssl/releases/download/openssl-{openssl}/openssl-{openssl}.tar.gz",
        "files": vcpkg_copyright("openssl"),
    },
    {
        "name": "LZ4", "version": lz4, "license": "BSD-2-Clause", "url": "https://github.com/lz4/lz4",
        "source": f"https://github.com/lz4/lz4/releases/download/v{lz4}/lz4-{lz4}.tar.gz",
        "note": "Only the LZ4 library (the lib directory, BSD-2-Clause) is included.",
        "files": vcpkg_copyright("lz4"),
    },
    {
        "name": "Asio", "version": asio, "license": "BSL-1.0", "url": "https://think-async.com/Asio/",
        "source": f"https://github.com/chriskohlhoff/asio/archive/refs/tags/asio-{asio.replace('.', '-')}.tar.gz",
        "files": vcpkg_copyright("asio"),
    },
    {
        "name": "LLVM libc++, libc++abi and compiler runtime", "version": f"(Android NDK {ndk_release})",
        "license": "Apache-2.0 WITH LLVM-exception", "url": "https://llvm.org",
        "source": "https://android.googlesource.com/toolchain/llvm-project",
        "note": "The C++ standard library, linked statically.",
        "files": [{"file": "LICENSE.TXT", "text": text_ref(llvm_license())}],
    },
]

# ---- Java and Kotlin libraries -----------------------------------------------

coords = set()
for line in deps_file.read_text().splitlines():
    if not re.match(r"^[|+\\ ]*[+\\]--- ", line) or line.rstrip().endswith("(c)") or "project :" in line:
        continue
    m = re.search(r"--- ([^:\s]+):([^:\s]+)(?::([^\s]+))?(?: -> ([^\s]+))?", line)
    group, name, version, resolved = m.groups()
    version = resolved or version
    if version:
        coords.add((group, name, version.split("{")[0]))


def module_dir(g, n, v):
    return files / g / n / v


def pom(g, n, v):
    for p in module_dir(g, n, v).glob(f"*/{n}-{v}.pom"):
        return ET.parse(p).getroot()
    return None


def ns(tag):
    return "{http://maven.apache.org/POM/4.0.0}" + tag


def find(el, path):
    for tag in path.split("/"):
        if el is None:
            return None
        el = el.find(ns(tag)) if el.find(ns(tag)) is not None else el.find(tag)
    return el


def pom_info(g, n, v, depth=0):
    """(licences [(name, url)], project url, packaging, description name) following parent POMs."""
    root = pom(g, n, v)
    if root is None:
        raise SystemExit(f"no POM in the Gradle cache for {g}:{n}:{v}")
    lic = [((find(l, "name").text or "").strip(), (find(l, "url").text or "").strip() if find(l, "url") is not None else "")
           for l in (list(find(root, "licenses")) if find(root, "licenses") is not None else [])]
    url = find(root, "url")
    url = url.text.strip() if url is not None and url.text else None
    packaging = find(root, "packaging")
    packaging = packaging.text.strip() if packaging is not None and packaging.text else "jar"
    parent = find(root, "parent")
    if (not lic or not url) and parent is not None and depth < 5:
        pg, pn, pv = (find(parent, t).text.strip() for t in ("groupId", "artifactId", "version"))
        plic, purl, _ = pom_info(pg, pn, pv, depth + 1)
        lic = lic or plic
        url = url or purl
    return lic, url, packaging


SPDX = [
    (r"apache.*2\.0|apache-2\.0", "Apache-2.0"),
    (r"bouncy castle", "MIT (Bouncy Castle Licence)"),
    (r"^mit\b|mit license", "MIT"),
]


def spdx(name, url):
    for pattern, sid in SPDX:
        if re.search(pattern, f"{name} {url}", re.I):
            return sid
    return name


LICENSE_FILE = re.compile(r"^(META-INF/)?(LICENSE|LICENCE|COPYING|NOTICE)(\.txt|\.md)?$", re.I)


def bundled_texts(g, n, v):
    """Licence and notice files inside the artifact (jar, or an aar and its classes.jar)."""
    found = {}
    for art in sorted(module_dir(g, n, v).glob(f"*/{n}-{v}.[ja]ar")):
        with zipfile.ZipFile(art) as z:
            archives = [z]
            if "classes.jar" in z.namelist():
                import io
                archives.append(zipfile.ZipFile(io.BytesIO(z.read("classes.jar"))))
            for a in archives:
                for e in a.namelist():
                    if LICENSE_FILE.match(e):
                        found[e] = a.read(e).decode("utf-8", "replace")
    return found


java = []
for g, n, v in sorted(coords):
    lic, url, packaging = pom_info(g, n, v)
    if packaging == "pom":
        continue  # a BOM or platform: nothing in the APK
    if not lic:
        raise SystemExit(f"{g}:{n}:{v}: no licence in its POM")
    ids = [spdx(name, u) for name, u in lic]
    entry = {"name": f"{g}:{n}", "version": v, "license": " AND ".join(dict.fromkeys(ids)), "url": url, "files": []}
    bundled = bundled_texts(g, n, v)
    if "Apache-2.0" in ids:
        entry["files"].append({"file": "Apache License 2.0", "text": text_ref(APACHE)})
        bundled = {k: t for k, t in bundled.items() if "NOTICE" in k.upper()}  # Apache 4(d): keep NOTICE files
    for f, t in sorted(bundled.items()):
        entry["files"].append({"file": f, "text": text_ref(t)})
    if not entry["files"]:
        raise SystemExit(f"{g}:{n}:{v}: no licence text ({entry['license']})")
    java.append(entry)

# ---- the notices file ------------------------------------------------------------

rule = "=" * 78
refs = {}
out = [
    "FabricLink for Android — third-party software notices",
    "",
    "FabricLink includes the third-party software listed below. Each entry gives",
    "its licence and project; the licence texts are at the end, numbered [n].",
    "",
]
for title, items in (("Native library (libovpn3.so)", native), ("App (Java and Kotlin libraries)", java)):
    out += [rule, title.upper(), rule, ""]
    for c in items:
        out.append(f"{c['name']} {c.get('version') or ''}".strip())
        out.append(f"  Licence: {c['license']}")
        if c.get("url"):
            out.append(f"  Project: {c['url']}")
        if c.get("source"):
            out.append(f"  Source:  {c['source']}")
        if c.get("note"):
            out.append(f"  Note:    {c['note']}")
        for f in c["files"]:
            refs.setdefault(f["text"], len(refs) + 1)
            out.append(f"  Licence text: [{refs[f['text']]}] {f['file']}")
        out.append("")
out += [rule, "LICENCE TEXTS", rule, ""]
for h, n in refs.items():
    out += [f"[{n}]", "", texts[h].rstrip(), "", "-" * 78, ""]
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text("\n".join(out))
print(f"{output}: {len(native)} native and {len(java)} Java/Kotlin components, {len(refs)} licence texts")
