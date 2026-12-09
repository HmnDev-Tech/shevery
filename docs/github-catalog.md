# GitHub Catalog

Online module discovery system for Shevery ADB modules.

## How It Works

Modules are discovered via GitHub Topics search (`topic:shevery-modules`). Module authors tag their repos with this topic. No central registry required.

**Flow:**
1. User signs in through GitHub using the one-time code shown in Shevery
2. App searches GitHub: `GET /search/repositories?q=topic:shevery-modules`
3. Each repo is validated — checks for `module.prop` in root or subdirectories
4. Modules are cached locally (6h TTL)
5. User browses catalog, selects install mode (sources or release ZIP)

## Module Limits

- Max 4 modules per user (across all their repos)
- Official owner (`HmnDev-Tech`) is exempt from limits
- Repos from users exceeding the limit are skipped during discovery

## Install Modes

**From Sources:**
- Fetches files from GitHub Contents API
- Resolves default branch dynamically (not hardcoded)
- Builds clean ZIP: module.prop, *.sh, banner.*, webui/** (all files)
- Installs via existing `AdbModuleManager.install()`

**From Release ZIP:**
- Downloads asset from GitHub Releases
- Matches asset by module ID pattern
- Installs directly

## Security

- Token stored encrypted on-device via `TokenStore` using AndroidX Security `EncryptedSharedPreferences` backed by `MasterKey` (AES256-GCM / AES256-SIV)
- Token NOT logged to logcat
- Catalog and updater send the OAuth credential to the GitHub API over HTTPS

## Platform Support

| Platform | Catalog UI | Token Settings | Lab Menu |
|----------|-----------|----------------|----------|
| Phone | CatalogScreen.kt | UpdateSettingsScreen.kt | Via SettingsScreen |

## API Usage

- Unauthenticated: 60 req/hour (limited)
- With GitHub sign-in: 5,000 req/hour
- Rate limit tracked across all API calls
- ETag conditional requests used where possible (304 = free)

## Files

```
module/discovery/
├── ModuleDiscoveryManager.kt   # Orchestrator: search → validate → cache
├── ModuleValidator.kt          # module.prop validation + nested dir scan
├── DiscoveredModule.kt         # Data class for discovered modules
├── GitHubModels.kt             # GitHub API response models
├── DiscoveryCache.kt           # SharedPreferences cache (6h TTL)
└── RateLimitTracker.kt         # GitHub rate limit tracking

module/update/
├── ModuleInstaller.kt          # Install flow (sources + release)
├── SourceZipBuilder.kt         # Clean ZIP from source files
├── UpdateChecker.kt            # Check for module updates
├── UpdateResult.kt             # Update check result model
├── UpdateSettingsScreen.kt     # Phone settings for updates
└── GitHubReleaseModels.kt      # GitHub Release API models

module/catalog/
├── CatalogScreen.kt            # Phone catalog UI
├── TokenStore.kt               # Token storage
```
