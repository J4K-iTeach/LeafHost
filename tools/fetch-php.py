#!/usr/bin/env python3
"""Fetch a real PHP CLI for Android and bundle it as jniLibs.

Source: the official Termux package repository
(https://packages.termux.dev/apt/termux-main), which builds PHP
against Android's Bionic libc for aarch64 / arm / i686 / x86_64 -
exactly LeafHost's four ABIs. A desktop static-php-cli (musl/glibc)
binary is NOT used: it would exec, but its resolver reads
/etc/resolv.conf, which Android does not provide, so DNS (and every
Telegram/Discord call by hostname) would fail. Bionic-linked PHP
resolves through Android's netd like any native app code.

Method, per ABI:
  1. Download the Packages index, resolve `php` plus its recursive
     Depends, download every .deb and verify its SHA-256 and size
     against the index. Fail closed on any mismatch or missing
     package. LEAFHOST_PHP_VERSION, when set, pins the exact php
     version and fails the build if the index has moved on.
  2. Extract all libraries into a pool, then keep only the DT_NEEDED
     closure of the php binary plus the curated extension modules
     below (this prunes e.g. ICU/GD when their extensions are not
     bundled, keeping the APK growth bounded).
  3. Rename everything to lib*.so (the only names the package
     manager extracts into the exec-allowed nativeLibraryDir):
     php -> libphp.so, extensions -> libphp_ext_<name>.so, versioned
     sonames -> lib<stem>_<version>.so. Rewrite DT_NEEDED and
     DT_SONAME with patchelf and set RPATH to $ORIGIN so the closure
     resolves beside libphp.so. LD_LIBRARY_PATH also points there.
  4. Verify every remaining DT_NEEDED is either an Android system
     library or a file we just placed in jniLibs/<abi>/, and that
     the ELF machine matches the ABI. Any gap fails the build
     instead of shipping a PHP that cannot start.

Licensing: PHP is under the PHP License 3.01; bundled dependency
libraries keep their own licenses (OpenSSL, curl, libxml2, ...).
The exact php version and .deb SHA-256 values are recorded in
app/src/main/assets/php/php-version.txt and the build log.
"""
import argparse
import hashlib
import io
import os
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.request

REPO = "https://packages.termux.dev/apt/termux-main"
ABI_TO_ARCH = {
    "arm64-v8a": "aarch64",
    "armeabi-v7a": "arm",
    "x86": "i686",
    "x86_64": "x86_64",
}
ELF_MACHINE = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86": 3, "x86_64": 62}
# Android system libraries resolved by the linker from /system/lib*.
# libc++_shared.so is packaged by the NDK STL (CMake c++_shared), so
# the Termux libc++ package is deliberately not duplicated.
SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
    "libc++_shared.so", "libz.so", "libEGL.so", "libGLESv2.so",
    "libjnigraphics.so", "libmediandk.so", "libnativewindow.so",
    "libOpenSLES.so", "libvulkan.so", "libaaudio.so", "libcamera2ndk.so",
}
SKIP_PACKAGES = {"libc++"}  # provided by the NDK STL packaging
# Curated shared extensions, in php.ini load order. Only modules that
# exist in the php .deb are bundled; the rest are built into the
# binary or intentionally left out for size (intl/ICU, gd, tidy...).
EXTENSIONS = [
    "xml", "dom", "simplexml", "xmlreader", "xmlwriter",
    "openssl", "curl", "mbstring", "iconv", "ctype", "tokenizer",
    "fileinfo", "exif", "ftp", "sockets", "bcmath", "zip",
    "sqlite3", "pdo", "pdo_sqlite", "pcntl", "posix", "phar",
    "bz2", "zlib", "calendar", "gettext", "gmp",
]


def fail(msg):
    print(f"ERROR: {msg}", file=sys.stderr)
    sys.exit(1)


def download(url):
    req = urllib.request.Request(url, headers={"User-Agent": "LeafHost-CI"})
    with urllib.request.urlopen(req, timeout=180) as resp:
        return resp.read()


def parse_packages(text):
    """Parse a Debian Packages index into {name: stanza dict}."""
    packages = {}
    provides = {}
    for stanza in re.split(r"\n\n+", text.strip()):
        fields = {}
        key = None
        for line in stanza.splitlines():
            if line.startswith((" ", "\t")) and key:
                fields[key] += "\n" + line.strip()
            elif ":" in line:
                key, value = line.split(":", 1)
                key = key.strip()
                fields[key] = value.strip()
        name = fields.get("Package")
        if not name:
            continue
        packages[name] = fields
        for provided in re.split(r",\s*", fields.get("Provides", "")):
            provided = provided.split(" ")[0].strip()
            if provided:
                provides.setdefault(provided, name)
    return packages, provides


def parse_depends(value):
    names = []
    for part in re.split(r",\s*", value or ""):
        part = part.strip()
        if not part:
            continue
        # First alternative wins; strip version/arch qualifiers.
        name = part.split("|")[0].strip()
        name = re.sub(r"\s*\(.*?\)\s*", "", name)
        name = name.split(":")[0].strip()
        if name:
            names.append(name)
    return names


def resolve(packages, provides, root):
    """Recursive Depends closure of root, fail-closed."""
    order = []
    seen = set()
    stack = [root]
    while stack:
        name = stack.pop()
        if name in SKIP_PACKAGES:
            continue
        real = name if name in packages else provides.get(name)
        if real is None:
            fail(f"package {name!r} not found in Termux index")
        if real in seen or real in SKIP_PACKAGES:
            continue
        seen.add(real)
        order.append(real)
        stack.extend(parse_depends(packages[real].get("Depends", "")))
    return order


def extract_deb(data):
    """Return {path: bytes} for regular files in a .deb (ar archive)."""
    if not data.startswith(b"!<arch>\n"):
        fail("downloaded file is not a .deb (ar) archive")
    offset = 8
    payload = None
    while offset + 60 <= len(data):
        header = data[offset:offset + 60]
        name = header[0:16].decode("ascii", "replace").strip()
        try:
            size = int(header[48:58].decode("ascii").strip())
        except ValueError:
            fail("corrupt .deb ar header")
        body = data[offset + 60:offset + 60 + size]
        if name.startswith("data.tar"):
            payload = (name, body)
        offset += 60 + size + (size % 2)
    if payload is None:
        fail(".deb has no data.tar payload")
    name, body = payload
    mode = {"data.tar.xz": "r:xz", "data.tar.gz": "r:gz",
            "data.tar.bz2": "r:bz2", "data.tar": "r:"}.get(name.rstrip("/"))
    if mode is None:
        fail(f"unsupported .deb payload {name} (need xz/gz/bz2)")
    files = {}
    links = {}
    with tarfile.open(fileobj=io.BytesIO(body), mode=mode) as tar:
        for member in tar.getmembers():
            path = member.name.lstrip("./")
            if member.isfile():
                files[path] = tar.extractfile(member).read()
            elif member.issym() or member.islnk():
                links[path] = member.linkname.lstrip("./")
    # Resolve symlinks (versioned sonames usually link to the real file).
    for path, target in links.items():
        candidates = [target,
                      os.path.normpath(os.path.join(os.path.dirname(path),
                                                    target))]
        for cand in candidates:
            if cand in files:
                files[path] = files[cand]
                break
    return files


def elf_needed(path):
    out = subprocess.run(["readelf", "-d", path], capture_output=True,
                         text=True)
    if out.returncode != 0:
        fail(f"readelf failed on {path}: {out.stderr.strip()}")
    return re.findall(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out.stdout)


def elf_machine(path):
    with open(path, "rb") as fh:
        header = fh.read(20)
    if len(header) < 20 or header[:4] != b"\x7fELF":
        fail(f"{path} is not an ELF file")
    little = header[5] != 2
    return int.from_bytes(header[18:20], "little" if little else "big")


def renamed(soname):
    """libcurl.so.4 -> libcurl_4.so; libfoo.so -> libfoo.so."""
    if soname == "libphp.so":
        # The CLI binary itself ships as libphp.so in jniLibs; a
        # shared libphp from the pool must not collide with it.
        return "libphp_core.so"
    match = re.match(r"^(lib.+)\.so\.([0-9][0-9A-Za-z.]*)$", soname)
    if match:
        stem = re.sub(r"[^A-Za-z0-9_+-]", "_", match.group(1))
        version = match.group(2).replace(".", "_")
        return f"{stem}_{version}.so"
    if soname.endswith(".so"):
        return soname
    return re.sub(r"[^A-Za-z0-9_+-]", "_", soname) + ".so"


def fetch_abi(abi, root, work):
    arch = ABI_TO_ARCH[abi]
    print(f"=== PHP for {abi} (Termux arch {arch}) ===")
    index_url = f"{REPO}/dists/stable/main/binary-{arch}/Packages"
    packages, provides = parse_packages(download(index_url).decode("utf-8"))
    if "php" not in packages:
        fail(f"no php package in Termux index for {arch}")
    php_version = packages["php"].get("Version", "")
    pinned = os.environ.get("LEAFHOST_PHP_VERSION", "").strip()
    if pinned and pinned != php_version:
        fail(f"pinned LEAFHOST_PHP_VERSION={pinned} but Termux index "
             f"for {arch} has php {php_version}; update the pin")
    print(f"php version: {php_version}")

    pool = {}       # basename -> bytes (libraries)
    php_binary = None
    extension_files = {}  # ext name -> bytes
    records = []
    for name in resolve(packages, provides, "php"):
        stanza = packages[name]
        filename = stanza.get("Filename", "")
        expected_sha = stanza.get("SHA256", "").lower()
        expected_size = int(stanza.get("Size", "0") or 0)
        if not filename or not expected_sha:
            fail(f"index stanza for {name} lacks Filename/SHA256")
        data = download(f"{REPO}/{filename}")
        sha = hashlib.sha256(data).hexdigest()
        if sha != expected_sha:
            fail(f"SHA-256 mismatch for {name}: index {expected_sha}, "
                 f"downloaded {sha}")
        if expected_size and len(data) != expected_size:
            fail(f"size mismatch for {name}")
        records.append(f"{name} {stanza.get('Version', '')} {sha}")
        print(f"  {name} {stanza.get('Version', '')} "
              f"({len(data)} bytes, sha256 verified)")
        for path, content in extract_deb(data).items():
            base = os.path.basename(path)
            if path.endswith("/bin/php") or path == "bin/php":
                php_binary = content
            elif "/lib/php" in path and base.endswith(".so"):
                ext = base[:-3]
                if ext in EXTENSIONS:
                    extension_files[ext] = content
            elif "/lib/" in path and ".so" in base:
                # Keep the longest (most versioned) name per content.
                if base not in pool or len(content) > len(pool[base]):
                    pool[base] = content
    if php_binary is None:
        fail("php .deb contained no bin/php executable")

    abi_work = os.path.join(work, abi)
    os.makedirs(abi_work, exist_ok=True)

    def stage(filename, content):
        path = os.path.join(abi_work, filename)
        with open(path, "wb") as fh:
            fh.write(content)
        return path

    # Roots of the closure: php itself + curated extensions present.
    roots = {"libphp.so": stage("libphp.so", php_binary)}
    bundled_exts = [e for e in EXTENSIONS if e in extension_files]
    for ext in bundled_exts:
        roots[f"libphp_ext_{ext}.so"] = stage(
            f"libphp_ext_{ext}.so", extension_files[ext])
    print(f"extensions bundled: {', '.join(bundled_exts) or '(none shared)'}")

    # DT_NEEDED closure over the pool.
    chosen = dict(roots)          # output name -> staged path
    soname_map = {}               # original soname -> output name
    queue = list(roots.values())
    while queue:
        needed = elf_needed(queue.pop())
        for soname in needed:
            if soname in SYSTEM_LIBS or soname in soname_map:
                continue
            if soname not in pool:
                fail(f"{abi}: DT_NEEDED {soname} is neither an Android "
                     f"system library nor in the Termux dependency pool")
            out_name = renamed(soname)
            if out_name in chosen and soname_map.get(soname) != out_name:
                fail(f"{abi}: rename collision for {soname} -> {out_name}")
            soname_map[soname] = out_name
            path = stage(out_name, pool[soname])
            chosen[out_name] = path
            queue.append(path)

    # Rewrite NEEDED/SONAME/RPATH so the closure resolves in place.
    for out_name, path in chosen.items():
        if elf_machine(path) != ELF_MACHINE[abi]:
            fail(f"{abi}: {out_name} has wrong ELF machine "
                 f"{elf_machine(path)}, expected {ELF_MACHINE[abi]}")
        for soname in elf_needed(path):
            if soname in soname_map:
                subprocess.run(
                    ["patchelf", "--replace-needed", soname,
                     soname_map[soname], path], check=True)
        if out_name != "libphp.so":
            subprocess.run(["patchelf", "--set-soname", out_name, path],
                           check=True)
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", path],
                       check=True)

    # Final verification: nothing unresolved may ship.
    for out_name, path in chosen.items():
        for soname in elf_needed(path):
            if soname not in SYSTEM_LIBS and soname not in chosen:
                fail(f"{abi}: {out_name} still needs unresolved {soname}")

    jni_dir = os.path.join(root, "app/src/main/jniLibs", abi)
    os.makedirs(jni_dir, exist_ok=True)
    total = 0
    for out_name, path in sorted(chosen.items()):
        dest = os.path.join(jni_dir, out_name)
        shutil.copyfile(path, dest)
        os.chmod(dest, 0o755)
        total += os.path.getsize(dest)
        print(f"  jniLibs/{abi}/{out_name} ({os.path.getsize(dest)} bytes)")
    print(f"PHP closure for {abi}: {len(chosen)} files, {total} bytes total")
    return php_version, bundled_exts, records


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--abis", required=True,
                        help="comma list, e.g. arm64-v8a,armeabi-v7a")
    parser.add_argument("--root", default=".")
    args = parser.parse_args()
    if shutil.which("patchelf") is None or shutil.which("readelf") is None:
        fail("patchelf and readelf are required (apt-get install patchelf binutils)")
    abis = [a.strip() for a in args.abis.split(",") if a.strip()]
    for abi in abis:
        if abi not in ABI_TO_ARCH:
            fail(f"unknown ABI {abi}")
    work = os.path.join(args.root, "app/build/php-fetch")
    os.makedirs(work, exist_ok=True)
    all_exts = []
    version_lines = []
    for abi in abis:
        version, exts, records = fetch_abi(abi, args.root, work)
        for ext in exts:
            if ext not in all_exts:
                all_exts.append(ext)
        version_lines.append(f"{abi} php {version}")
        version_lines.extend(f"{abi} {r}" for r in records)
    # Extension load order follows EXTENSIONS, not discovery order.
    ordered = [e for e in EXTENSIONS if e in all_exts]
    assets = os.path.join(args.root, "app/src/main/assets/php")
    os.makedirs(assets, exist_ok=True)
    with open(os.path.join(assets, "extensions.txt"), "w") as fh:
        fh.write("\n".join(ordered) + ("\n" if ordered else ""))
    with open(os.path.join(assets, "php-version.txt"), "w") as fh:
        fh.write("\n".join(version_lines) + "\n")
    print("PHP fetch complete for:", ", ".join(abis))


if __name__ == "__main__":
    main()
