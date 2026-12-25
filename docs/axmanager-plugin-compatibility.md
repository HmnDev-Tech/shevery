# AxManager plugins in ADB Modules

Shevery recognizes ZIP packages with a numeric `axeronPlugin` field (up to
30000) and numeric `versionCode` in `module.prop`. Install the ZIP through
ADB Modules, then choose the execution privilege before running it. Setup
(`customize.sh`) is deferred until the first authorized invocation.

- **ADB:** requires a running Shevery shell service (UID 2000).
- **User:** runs as the Shevery app UID, not as an isolated sandbox.
- **Root:** requires a running Shevery root service (UID 0).

A plugin's selected identity never silently falls back to another UID.
Existing ADB modules retain their disposable snapshots for shell/root and
their existing installation directory for user execution. AxManager plugins
instead use a persistent, per-installation, per-UID execution directory.
Changing the identity or replacing a ZIP removes the old working directory;
replacement ZIPs do not inherit elevated privileges. Only trusted code should
be granted any execution identity. Root has full device access, and user
mode can access Shevery's private app data.

The runtime supports `action.sh`, `service.sh`, `post-fs-data.sh` and
`uninstall.sh`, common installer functions, `system/bin`, and shared state
between commands. Process cleanup relies on the inherited generation marker
and the visibility of Android's process filesystem. Restoring a backup
requires removing activated AxManager plugins first; runtime data and
privilege grants are not restored.

WebUI pages are served from the plugin's web root under an isolated HTTPS
origin. The `ksu` and `Axeron` facades provide synchronous and asynchronous
execution, streaming spawn, module information, and basic file operations.
A WebView with document-start scripting support is required. Shevery's
existing access policy and command approval rules still apply.

This is a compatibility implementation, not the AxManager server itself.
AxManager's global BusyBox/tool bundle, cross-plugin executable links,
`ax://` helper imports, package/icon APIs, file output streams and
`system.prop` processing are not implemented here. The original ZIP is
available to the installer, and a standalone `SKIPUNZIP=1` declaration skips the default runtime payload. Dynamic installer directives and scripts that generate new entry points are not fully supported.
Plugins relying on these features may require changes.
