# Versioning

WCX does not use semantic versioning. The module is distributed as CI-built artifacts
with a deterministic, git-derived version scheme. There are no manual version bumps or release
branches.

## Module Version

Both values are computed at build time in `app/build.gradle.kts`.

| Field         | Source                                                                                             | Example       |
|---------------|----------------------------------------------------------------------------------------------------|---------------|
| `versionCode` | `git rev-list --count HEAD` — commit count, computed in `app/build.gradle.kts` and `ci.yml`           | `1346`        |
| `versionName` | Manually maintained display version (`versionName` in `app/build.gradle.kts`)                       | `v348`        |
| release tag   | `"v" + versionCode` — unique per build                                                              | `v1346`       |

- `versionCode` monotonically increases with every commit; nothing is manually bumped.
- `versionName` stays `v348` across diagnostic builds and is independent from `versionCode`.
- The GitHub release tag is derived from `versionCode` so repeated builds never collide.

The APK also embeds these in `BuildConfig`:

- `BuildConfig.COMMIT_HASH` — short commit hash
- `BuildConfig.TAG` — always `"WCX"`
- `BuildConfig.BUILD_TIMESTAMP` — `System.currentTimeMillis()` at build time

## Release Model

There are **no stable releases**. The project uses a continuous delivery approach:

- **Every push to `master`** triggers CI, which builds signed release APKs and publishes them.
- GitHub Releases contains a **single rolling "CI" prerelease** — overwritten each build.
- `stable-ci-N` tags (e.g., `stable-ci-6`) are occasional manual checkpoints, not regularly
  maintained.

| Artifact                  | Channel                  | Update Frequency       |
|---------------------------|--------------------------|------------------------|
| APK (per-ABI + universal) | GitHub Actions, Telegram | Every push to `master` |
| `update.json`             | GitHub CI Release        | Every push to `master` |

### update.json

Generated in CI:

```json
{
  "versionCode": 174,
  "versionName": "v174",
  "commit": "2bbf8a8"
}
```

Consumed by the module's built-in update checker. Fields mirror the build-time version
identifiers.
