# Missing Android translations

The workflow targets `dev`, proposes one review PR at a time, and never merges it.
It reads existing Android locale folders only, skips non-translatable resources,
and adds missing strings or fills empty values (including existing plurals and
string arrays). The source of truth is each module's default values resources.

- Reuses the repository's `GEMINI_API_KEYS` secret. The executable uses HTTPS,
  preserves formatting markers and rejects invalid output. Keys rotate; temporary service limits
  preserve completed resources rather than discarding a partial batch.
- Batches up to 1,000 entries per run. Review machine translations for language
  quality, technical terms and locale-specific plural rules before merging.
- Runs on resource changes in `dev` and manually. GitHub schedules run on the
  default branch (`main`), so the daily schedule becomes active when this
  workflow reaches `main`.
- In Settings → Actions → General, allow GitHub Actions to create pull requests.
  Bot-created PRs may require approval before their checks run.
- For a local count without API calls:
  `python3 .github/localization/fill.py --check`.
