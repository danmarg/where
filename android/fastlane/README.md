fastlane documentation
----

# Installation

Make sure you have the latest version of the Xcode command line tools installed:

```sh
xcode-select --install
```

For _fastlane_ installation instructions, see [Installing _fastlane_](https://docs.fastlane.tools/#installing-fastlane)

# Available Actions

## Android

### android build_debug

```sh
[bundle exec] fastlane android build_debug
```

Build a debug APK

### android build_release

```sh
[bundle exec] fastlane android build_release
```

Build a release AAB (requires signing env vars)

### android deploy

```sh
[bundle exec] fastlane android deploy
```

Build the release AAB and upload to Google Play (internal track)

### android upload_screenshots

```sh
[bundle exec] fastlane android upload_screenshots
```

Replace the Play listing's screenshots with play_metadata/en-US/images/ (from the Store screenshots workflow; see RELEASING.md)

### android release_github_binaries

```sh
[bundle exec] fastlane android release_github_binaries
```

Build signed standardGms (universal) + standardFdroid (per-ABI split) release APKs for the current versionName and publish them as assets on a GitHub Release tagged v<versionName>. The standardFdroid APKs are the signed reference binaries F-Droid's Reproducible Builds feature diffs its own build against (see the per-Build `binary:` fields in metadata/net.af0.where.yml upstream — one per ABI). Signing stays local — nothing here touches GitHub Actions or CI secrets. Run this after committing the versionName/versionCode bump (e.g. from deploy); the APKs are built from a fresh clone of the commit the tag points at. Requires signing env vars and an authenticated `gh` CLI.

### android promote_to_closed

```sh
[bundle exec] fastlane android promote_to_closed
```

Promote the internal version to closed testing (alpha)

### android promote_to_production

```sh
[bundle exec] fastlane android promote_to_production
```

Promote the current production track version to full rollout (100%)

----

This README.md is auto-generated and will be re-generated every time [_fastlane_](https://fastlane.tools) is run.

More information about _fastlane_ can be found on [fastlane.tools](https://fastlane.tools).

The documentation of _fastlane_ can be found on [docs.fastlane.tools](https://docs.fastlane.tools).
