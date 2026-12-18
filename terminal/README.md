# Comput terminal

Run `git submodule update --init --recursive` before building. The Android library
uses only terminal-view and terminal-emulator from the pinned [Termux source](https://github.com/termux/termux-app/tree/v0.118.3).
See [upstream licensing](https://github.com/termux/termux-app/blob/v0.118.3/LICENSE.md).

On first use Shevery downloads the matching official [APT bootstrap](https://github.com/termux/termux-packages/releases/tag/bootstrap-2026.12.13-r1%2Bapt.android-7)
and checks its SHA-256 before extracting. Bash runs as the app UID. PRoot maps
the Termux paths, including home, prefix and APT cache, to noBackupFilesDir/comput-termux.
This is path translation, **not a sandbox**. Installed programs can access Shevery data.
Use trusted repositories. Uninstalling Shevery or clearing its data deletes this environment.
The external Termux service, Android plugins and nested PRoot are separate features.
Device restrictions on tracing can prevent startup.

## Native components

The following programs and libraries retain their own licenses. See
[src/main/assets/terminal-licenses](src/main/assets/terminal-licenses) for notices.
The matching Android build scripts and patches are in
[termux-packages](https://github.com/termux/termux-packages/tree/ba1355404c5b47f55a68487dc1eaabba697c420d/packages).

* [PRoot 5.1.107.105](https://github.com/termux/proot/archive/v5.1.107.105.zip), GPL-2.0, runs as a separate process.
* [talloc 2.5.0](https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz), packaged by Termux as GPL-3.0.
* [libandroid-shmem 0.7](https://github.com/termux/libandroid-shmem/archive/refs/tags/v0.7.tar.gz), BSD-3-Clause.

To reproduce, use the .deb files in packages.json from the signed Termux main
repository, or build those versions with the linked recipes. Run
`python3 terminal/prepare.py /path/to/debs` from the project root on Linux with
dpkg-deb. The script verifies the downloaded archives and copies the binaries
under Android native library filenames. It renames the talloc dependency and
SONAME in place. No downloaded program runs on the build host.

## Device smoke test

On a clean install without com.termux, open Comput → Termux and wait for Bash.
Run `pkg update`, `pkg install hello`, `hello`, `pkg upgrade`, and `echo test > ~/check`.
Rotate the screen and check shell state. Reopen the terminal offline, run
`hello` and `cat ~/check`, then `pkg uninstall hello`. Check ADB / sh separately.
