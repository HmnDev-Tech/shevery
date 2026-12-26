# Comput terminal

Run `git submodule update --init --recursive` before building. The Android library
uses only terminal-view and terminal-emulator from the pinned [Termux source](https://github.com/termux/termux-app/tree/v0.118.3).
See [upstream licensing](https://github.com/termux/termux-app/blob/v0.118.3/LICENSE.md).

On first use Shevery downloads the matching official [APT bootstrap](https://github.com/termux/termux-packages/releases/tag/bootstrap-2026.12.13-r1%2Bapt.android-7)
and checks its SHA-256 before extracting. Bash runs as the app UID. PRoot maps
the Termux paths, including home, prefix and APT cache, to noBackupFilesDir/comput-termux.
This is path translation, **not a sandbox**. Installed programs can access Shevery data.
Use trusted repositories. Uninstalling Shevery or clearing its data deletes this environment.
Comput does not depend on an external Termux app. The bundled Ubuntu command
launches Linux as a separate PRoot process, not a nested tracer.

## Ubuntu in the built-in terminal

From the regular Termux Bash (type `exit` first if automatic rish is active):

```sh
pkg install curl tar coreutils
proot-distro install ubuntu
proot-distro login ubuntu
cat /etc/os-release
apt update
apt install -y nano
exit
```

This built-in compatibility command supports `install ubuntu`, `login ubuntu`
and `list`. It installs a SHA-256-pinned official Ubuntu Base 24.04.5 LTS
rootfs for arm64, armhf or amd64, and keeps it in Termux home under
`.shevery-distros/ubuntu`. The i686 Ubuntu image is not provided upstream.
The Linux process runs under Shevery's real app UID (fake root within PRoot);
no true root, systemd or kernel modules are provided. DNS defaults to
1.1.1.1 and 8.8.8.8 in the guest; edit `/etc/resolv.conf` to change it.
Only run trusted packages: PRoot is not a security sandbox.
Exit Ubuntu to return to the original Termux session. Reopen it to verify
packages persist. No separate Termux app or second PRoot tracer is required.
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

The interactive shell belongs to a foreground service. Leaving Comput, rotating
the screen, or switching apps keeps the session and its child processes alive.
Tap the service notification to reattach to the same PTY. The service holds a
partial wake lock until the session exits or is explicitly stopped. Use the
notification stop action to end the session and release the wake lock.
Android can still terminate the process, restrict network access in Doze, or
stop it after a force-stop. Commands are never automatically replayed.

Background smoke test: run `sleep 30; echo done > ~/background-check`, return to
Home, lock the device, then unlock and reopen the terminal. Verify the file and
shell history in the existing session. Run `pkg install hello` on a clean prefix,
tap Y then Enter at the prompt, and verify `hello`. Repeat with N and Enter for
a package that has not been installed. The shortcut keys do not open the IME.
