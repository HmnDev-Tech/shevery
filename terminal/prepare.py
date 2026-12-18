"""Reproduce the APK's native PRoot executables from verified Termux .debs."""
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

root = Path(__file__).resolve().parent
archives = Path(sys.argv[1])
abis = {"arm": "armeabi-v7a", "aarch64": "arm64-v8a", "i686": "x86", "x86_64": "x86_64"}
files = {"bin/proot": "libproot.so", "libexec/proot/loader": "libproot-loader.so",
         "lib/libtalloc.so": "libtalloc-2.so", "lib/libandroid-shmem.so": "libandroid-shmem.so"}
with tempfile.TemporaryDirectory() as tmp:
    for name, sha256 in json.loads((root / "packages.json").read_text()).items():
        archive = archives / name
        if hashlib.sha256(archive.read_bytes()).hexdigest() != sha256:
            raise ValueError(name)
        arch = name.split("_", 2)[2].removesuffix(".deb")
        subprocess.run(["dpkg-deb", "-x", archive, Path(tmp) / arch], check=True)
    for arch, abi in abis.items():
        dest = root / "src/main/jniLibs" / abi
        dest.mkdir(parents=True, exist_ok=True)
        for source, output in files.items():
            data = (Path(tmp) / arch / "data/data/com.termux/files/usr" / source).read_bytes()
            # Android extracts lib*.so only. Keep ELF string offsets and alignment intact.
            data = data.replace(b"libtalloc.so.2\0", b"libtalloc-2.so\0")
            (dest / output).write_bytes(data)
