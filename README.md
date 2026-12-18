# Shevery

<div align="center">

[![Stars](https://img.shields.io/github/stars/HmnDev-Tech/shevery?style=for-the-badge&color=yellow)](https://github.com/HmnDev-Tech/shevery/stargazers) [![Forks](https://img.shields.io/github/forks/HmnDev-Tech/shevery?style=for-the-badge&color=orange)](https://github.com/HmnDev-Tech/shevery/network/members) [![Downloads](https://img.shields.io/github/downloads/HmnDev-Tech/shevery/total?style=for-the-badge&color=green)](https://github.com/HmnDev-Tech/shevery/releases) [![Build Android APK](https://img.shields.io/github/actions/workflow/status/HmnDev-Tech/shevery/apk-build.yml?branch=main&style=for-the-badge&label=build)](https://github.com/HmnDev-Tech/shevery/actions/workflows/apk-build.yml) [![Telegram](https://img.shields.io/badge/Telegram-2CA5E0?style=for-the-badge&logo=telegram&logoColor=white)](https://t.me/hmndevtech)

</div>


[English](README.md) | [Русский](README.ru.md) | [Қазақша](README.kk.md) | [Qazaqşa (Latın)](README.kk-Latn.md) | [Português](README.pt.md) | [Español](README.es.md) | [العربية](README.ar.md) | [简体中文](README.zh-CN.md) | [日本語](README.ja.md)

## Fork status

> [!IMPORTANT]
> **Side-by-Side Installation Supported:** Thanks to its independent package ID (`com.hamondev.shevery`) and isolated permission namespace, you **can now install Shevery directly alongside other Shizuku implementations** without uninstalling them first. For legacy apps that explicitly check for `moe.shizuku.privileged.api`, you can optionally enable Compatibility Stubs in Settings once original Shizuku is removed.
> Upstream project reference: <https://github.com/RikkaApps/Shizuku>

## Fork additions

- Jetpack Compose manager UI with Material 3 Expressive components, motion, switches, and rounded icon treatment.
- **Comput → Termux** opens a private Bash session with the Termux package manager. The first launch downloads a verified bootstrap (~33 MB). Try `pkg update`, `pkg install hello` and `hello`. Packages and home files persist in Shevery. Commands can access Shevery data. [Runtime sources and build notes](terminal/README.md).
- **Comput** runs device shell commands through Shevery and non-interactive commands through [Termux](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent). Open Comput → External Termux for setup, then try `pkg update` and `pkg install -y hello`. Packages live in Termux. Each command starts a new shell. Use the expand button for full screen and Back to exit.
- **Logs** with app diagnostics, search, warning and error filters, and report export.
- **Device Owner Management & Integration**: Full Device Owner management (app delegation scopes, ownership transfer, DPM-assisted ADB) inspired by and compatible with Dhizuku.
- **Biometric Security & Protection**: Master switch to require biometric or device PIN/pattern/password authentication with configurable timeouts and granular action protection.
- Android 16/17 target work with current SDK/build tooling in this fork.
- ADB Modules screen for installing and managing ZIP modules.
- Module features: `module.prop`, banner, enable/disable switch, `action.sh`, policy-gated `service.sh`, local WebUI, delete, path checks, size limits, output limits, and last-run logs.
- Module policy settings: Safe mode, Full access, and background action control.
- Module Catalog with direct install.

## Documentation

- [Shevery Wiki](https://github.com/HmnDev-Tech/shevery/wiki)
- [Device Owner & Profile Owner guide](docs/device-owner.md)
- [Stealth Edition & Compatibility Stubs](docs/stealth-and-stubs.md)
- [Accessibility Manager, USB Debugging Hiding & Network Firewall](docs/lab-and-extras.md)
- [Tasker & MacroDroid Automation Guide](docs/tasker-plugin.md)
- [Intents Reference](docs/intents.md)
- [ADB Modules guide](docs/adb-modules-guide.md)
- [ADB Modules API reference](docs/adb-modules-api.md)
- [ADB Modules publishing & GitHub Catalog guide](docs/github-catalog.md)
- [Shizuku Connectors API](docs/shizuku-connectors.md)
- [Android 17 Compatibility](docs/android-17-compatibility.md)
- [ErrorProtect Watchdog & Starter Recovery](docs/errorprotect.md)

## Background

When developing apps that requires root, the most common method is to run some commands in the su shell. For example, there is an app that uses the `pm enable/disable` command to enable/disable components.

This method has very big disadvantages:

1. **Extremely slow** (Multiple process creation)
2. Needs to process texts (**Super unreliable**)
3. The possibility is limited to available commands
4. Even if ADB has sufficient permissions, the app requires root privileges to run

Shizuku uses a completely different way. See detailed description below.

## User guide & Download

<https://shizuku.rikka.app/>

## Screenshots

<details>
  <summary> Click to open Screenshots</summary>
  <br/>
  <table>
    <tr>
      <td align="center"><img src="screenshots/main.png" width="300" /><br/><b>Main Screen</b></td>
    </tr>
    <tr>
      <td align="center"><img src="screenshots/modules.png" width="300" /><br/><b>ADB Modules</b></td>
      <td align="center"><img src="screenshots/settings.png" width="300" /><br/><b>Settings</b></td>
    </tr>
  </table>
</details>

## How does Shevery works?

First, we need to talk about how app use system APIs. For example, if the app wants to get installed apps, we all know we should use `PackageManager#getInstalledPackages()`. This is actually an interprocess communication (IPC) process of the app process and system server process, just the Android framework did the inner works for us.

Android uses `binder` to do this type of IPC. `Binder` allows the server-side to learn the uid and pid of the client-side, so that the system server can check if the app has the permission to do the operation.

Usually, if there is a "manager" (e.g., `PackageManager`) for apps to use, there should be a "service" (e.g., `PackageManagerService`) in the system server process. We can simply think if the app holds the `binder` of the "service", it can communicate with the "service". The app process will receive binders of system services on start.

Shizuku guides users to run a process, Shizuku server, with root or ADB first. When the app starts, the `binder` to Shizuku server will also be sent to the app.

The most important feature Shevery provides is something like be a middle man to receive requests from the app, sent them to the system server, and send back the results. You can see the `transactRemote` method in `rikka.shizuku.server.ShizukuService` class, and `moe.shizuku.api.ShizukuBinderWrapper` class for the detail.

So, we reached our goal, to use system APIs with higher permission. And to the app, it is almost identical to the use of system APIs directly.

## Developer guide

### API & sample

https://github.com/RikkaApps/Shizuku-API

### Migrating from pre-v11

> Existing applications still works, of course.

https://github.com/RikkaApps/Shizuku-API#migration-guide-for-existing-applications-use-shizuku-pre-v11

### Attention

1. ADB permissions are limited

   ADB has limited permissions and different on various system versions. You can see permissions granted to ADB [here](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/packages/Shell/AndroidManifest.xml).

   Before calling the API, you can use `ShizukuService#getUid` to check if Shizuku is running user ADB, or use `ShizukuService#checkPermission` to check if the server has sufficient permissions.

2. Hidden API limitation from Android 9

   As of Android 9, the usage of the hidden APIs is limited for normal apps. Please use other methods (such as <https://github.com/LSPosed/AndroidHiddenApiBypass>).

3. Android 8.0 & ADB

   At present, the way Shizuku service gets the app process is to combine `IActivityManager#registerProcessObserver` and `IActivityManager#registerUidObserver` (26+) to ensure that the app process will be sent when the app starts. However, on API 26, ADB lacks permissions to use `registerUidObserver`, so if you need to use Shizuku in a process that might not be started by an Activity, it is recommended to trigger the send binder by starting a transparent activity.

4. Direct use of `transactRemote` requires attention

   * The API may be different under different Android versions, please be sure to check it carefully. Also, the `android.app.IActivityManager` has the aidl form in API 26 and later, and `android.app.IActivityManager$Stub` exists only on API 26.

   * `SystemServiceHelper.getTransactionCode` may not get the correct transaction code, such as `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages` does not exist on API 25 and there is `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages_47` (this situation has been dealt with, but it is not excluded that there may be other circumstances). This problem is not encountered with the `ShizukuBinderWrapper` method.

## Developing Shizuku itself

### Build

- Clone with `git clone --recurse-submodules`
- Run gradle task `:manager:assembleDebug` or `:manager:assembleRelease`

The `:manager:assembleDebug` task generates a debuggable server. You can attach a debugger to `shizuku_server` to debug the server. Be aware that, in Android Studio, "Run/Debug configurations" - "Always install with package manager" should be checked, so that the server will use the latest code.

### GitHub sign-in in Android builds

Register a dedicated [GitHub OAuth App](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/creating-an-oauth-app) and enable Device Flow. Set its public Client ID as the repository Actions variable `SHEVERY_GITHUB_OAUTH_CLIENT_ID` for the APK workflow, or export the same environment variable before running Gradle. Shevery requests public read access and the APK needs no client secret.

### CI builds

Every push to `main`, `dev` and `nightly`, and every pull request, runs the [Build Android APK](https://github.com/HmnDev-Tech/shevery/actions/workflows/apk-build.yml) workflow. Each run **always uploads both artifacts** — there is no debug-or-release choice:

| Artifact | Gradle task | Description |
| --- | --- | --- |
| `shevery-debug` | `:manager:assembleDebug` | Debuggable APK for testing; the server can be debugged with an attached debugger |
| `shevery-release` | `:manager:assembleRelease` | Release APK, signed with the release keystore when the secrets are configured, otherwise it falls back to debug signing |

The release artifact is signature-verified with `apksigner` in every run. Fork pull requests build both variants with a generated keystore, so untrusted code never touches the release signing key.

## License

All code files in this project are licensed under Apache 2.0

## Credits

* [kerneldroid](https://github.com/kerneldroid) - for parts of App UI, Catalog Modules System and Android 17 support.
* [iamr0s/Dhizuku](https://github.com/iamr0s/Dhizuku) - for Dhizuku Device Owner architecture and API concepts integrated into Shevery.
* [RikkaApps/Shizuku](https://github.com/rikkaapps/Shizuku) - for Shizuku API and main sources.
* [Landon Moran](https://github.com/LandonMoran) - for Dhizuku, TCP and etc. fixes.
* [DP-Hridayan](https://github.com/DP-Hridayan/aShellYou) - for earlier console UI contributions.
* [protonpony/Shizuku-Keeper](https://github.com/protonpony/Shizuku-Keeper) - for "Autostart on boot via Wireless Debugging".


## And...

Now, you can publish your ADB module! 
Follow this steps:
- Create your module.
- Create GH Repository for this module.
- Add topic "shevery-modules"
- Add sources and Release with module.

> [!CAUTION]
> **Free App Notice**
> 
>  Shevery is a **completely free app**. Do not pay any third-party file managers or cloud services to download this application.

### For fresh builds/CI of Shevery, go to [Actions](https://github.com/HmnDev-Tech/shevery/actions/workflows/apk-build.yml) — every run attaches both a `shevery-debug` and a `shevery-release` APK artifact. But this APKs are unstable and can contain some bugs. If you found bugs on latest CI, you can report about it in Issues.
