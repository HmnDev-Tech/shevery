# Device Owner & Profile Owner Guide

Shevery includes a full-featured **Device Owner** and **Profile Owner** management system (`DeviceOwnerManager`, `DeviceOwnerScreen`), alongside native **Dhizuku API** compatibility (`DhizukuProvider`).

Wiki mirror: https://github.com/HmnDev-Tech/shevery/wiki/Device-Owner

---

## Overview

In Android's enterprise architecture (`DevicePolicyManager`), a **Device Owner** or **Profile Owner** app holds elevated privileges that persist across reboots without root:

- **DPM-assisted ADB**: Enable USB debugging (`adb_enabled`) and Wireless debugging (`adb_wifi_enabled` on Android 11+) programmatically via `DevicePolicyManager.setGlobalSetting`, even without `WRITE_SECURE_SETTINGS`.
- **Silent Package Operations**: Install and uninstall APKs (including compatibility stubs and self-updates) via `PackageInstaller` sessions with `--bypass-low-target-sdk-block` on Android 14+.
- **App Delegation Scopes**: Delegate granular `DevicePolicyManager` capabilities to other apps without handing over full ownership.
- **Native Dhizuku Server**: Act as a drop-in provider (`com.rosan.dhizuku.aidl.IDhizuku` v1 & v2) for Dhizuku-compatible apps.
- **Ownership Transfer**: Transfer Device/Profile Owner status to another `DeviceAdminReceiver` app on Android 9+ (API 28+).

---

## Activating Device Owner or Profile Owner

Navigate to **Settings → Device Owner**. When Shevery is not yet an owner, the screen shows a tab selector for **Device Owner** and **Profile Owner**.

For either **Device Owner** activation method, use a device with no accounts, secondary users, or work profile. Freezing an app does not remove its accounts from Android. On one-tap failure, copy the error from the dialog and review it for private details before sharing. Use a spare device or emulator to investigate setup problems rather than resetting your everyday phone.

### Method 1: 1-Tap Activation via Shizuku (Recommended)

If the Shevery/Shizuku server is already running (via Wireless Debugging, PC ADB, or Root):

1. Open **Settings → Device Owner**.
2. Select either the **Device Owner** or **Profile Owner** tab.
3. Tap **Activate via Shizuku**.
4. Shevery executes the `dpm` command through the active Shizuku binder and verifies ownership immediately.

### Method 2: ADB Command from PC

Run one of the following commands via `adb shell`:

**Device Owner**:
```bash
adb shell dpm set-device-owner com.hamondev.shevery/moe.shizuku.manager.receiver.SheveryDeviceAdminReceiver
```

**Profile Owner** (for the primary user profile):
```bash
adb shell dpm set-profile-owner com.hamondev.shevery/moe.shizuku.manager.receiver.SheveryDeviceAdminReceiver
```

---

## App Delegation & Native Dhizuku Support

Once Device Owner or Profile Owner is active, open **Settings → Device Owner → App Delegation** (`DeviceOwnerDelegationScreen`).

### Delegated Scopes

You can grant or revoke supported Android `DevicePolicyManager` delegation scopes per application:

| Scope Constant | Label | Description |
|---|---|---|
| `delegation-app-restrictions` | **App Restrictions** | Configure managed configurations and app restrictions |
| `delegation-block-uninstall` | **Block Uninstall** | Prevent specified applications from being uninstalled |
| `delegation-permission-grant` | **Permission Granting** | Grant or revoke runtime permissions without user prompts |
| `delegation-package-access` | **Package Access (Freeze)** | Hide, unhide, and suspend applications |
| `delegation-enable-system-app` | **Enable System Apps** | Enable pre-installed disabled system applications |

### Dhizuku API Authorization & Strict Whitelist Mode

Shevery exposes `DhizukuProvider` to serve apps that request `com.rosan.dhizuku.permission.API` or `com.rosan.dhizuku.permission.API_V2`:

- Filter the app list between **Dhizuku apps only** and **All installed apps**.
- Grant or revoke **Full Dhizuku access** separately from Shizuku access, either in App Delegation or in the app's detail page under Manage apps. Full access exposes the unrestricted Device Owner bridge; grant it only to trusted clients.
- The granular scopes dialog grants native Android delegation only. Saving the scope selection revokes the unrestricted API grant. Native scopes do not themselves authorize the Dhizuku Binder. For older installs, ambiguous scoped grants are not migrated to full access; reauthorize explicitly if necessary.
- Standard client permission requests can now display the consent dialog directly. On Android versions that withhold launch identity, the dialog identifies the installed target and warns that the caller could not be verified; no automatic grant is made. Strict whitelist mode still denies unapproved requests.
- To suspend new Dhizuku calls without removing ownership, enable **Pause Dhizuku bridge** in Device Owner settings. One-time grants expire; persistent grants are retained. This does not clear Android user restrictions, native delegation scopes, or undo operations already performed by clients. HyperOS Dual Apps compatibility depends on the ROM.

- **Strict Whitelist Mode**: Toggle at the top of the App Delegation screen to restrict Device Owner operations exclusively to explicitly authorized packages.
- If a third-party app checks that `com.rosan.dhizuku` is installed by package name, install the **Dhizuku Compatibility Stub** under **Settings → Application → Compatibility Stubs** (see [Stealth Edition & Compatibility Stubs](stealth-and-stubs.md)).

---

## Transferring Ownership

### From original Dhizuku to Shevery

On Android 9+, install Shevery alongside the original Dhizuku and use Dhizuku's ownership-transfer UI to select Shevery's device admin receiver. Confirm Shevery has become the owner before uninstalling the original app. Only then install the Dhizuku Compatibility Stub: it uses the same package name as the original app and has a different signing identity. This transfer avoids the initial provisioning flow that requires removing accounts. Reauthorize clients after the transfer.

### From Shevery to another app

To transfer Device Owner or Profile Owner status to another app (e.g., Dhizuku, Test DPC, Amarok, Hail):

1. Open **Settings → Device Owner → Transfer Ownership** (`DeviceOwnerTransferScreen`).
2. Select the target app from the list of installed apps that declare a `DeviceAdminReceiver`.
3. Tap the checkmark icon in the top bar and confirm the warning dialog.
4. Shevery automatically activates the target receiver if needed (`ensureAdminActive`) and calls `DevicePolicyManager.transferOwnership()`.

---

## Deactivating Owner Status

Under **Settings → Device Owner → Danger Zone**:

1. Tap **Deactivate Device Owner** (or **Deactivate Profile Owner**).
2. Wait for the **5-second safety countdown** in the confirmation dialog.
3. Confirm (biometric/device credential authentication is requested if **Device Owner settings & transfer** protection is enabled in **Settings → Security**).
4. Shevery calls `clearDeviceOwnerApp` / `clearProfileOwner` and removes the active device admin.

---

## Source Files

- `manager/src/main/java/moe/shizuku/manager/deviceowner/DeviceOwnerManager.kt`
- `manager/src/main/java/moe/shizuku/manager/settings/DeviceOwnerScreen.kt`
- `manager/src/main/java/moe/shizuku/manager/settings/DeviceOwnerDelegationScreen.kt`
- `manager/src/main/java/moe/shizuku/manager/settings/DeviceOwnerTransferScreen.kt`
- `manager/src/main/java/moe/shizuku/manager/dhizuku/DhizukuProvider.kt`
