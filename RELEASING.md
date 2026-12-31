# Releasing

Where ships to four places from one `build.sh` entry point: Google Play (internal → closed
testing → production), F-Droid (via a signed GitHub Release + tag), Apple TestFlight, and the
App Store. This doc is the exact sequence for cutting a release.

## 1. Update release notes

Each store reads its "what's new" text from a plain file in the repo, always just *the current
text* — there's no versionCode/build-number bookkeeping to do here, just edit these before you
deploy:

| Store | File |
|---|---|
| Google Play | `android/fastlane/play_metadata/en-US/changelogs/default.txt` |
| F-Droid | `android/src/fdroid/play/release-notes/en-US/default.txt` |
| TestFlight + App Store | `ios/fastlane/metadata/en-US/release_notes.txt` |

Play's and F-Droid's text can legitimately differ (same as their descriptions can — F-Droid's
build has no Google Play Services/Maps), so update whichever apply. Commit these changes; the
Android deploy lane below requires a clean working tree.

If the Play Store or App Store *listing itself* (title, descriptions, screenshots) needs to
change, edit `android/fastlane/play_metadata/en-US/{title,short_description,full_description}.txt`
and `android/src/fdroid/play/listings/en-US/{title,short-description,full-description}.txt` for
Android/F-Droid. iOS listing text (name, subtitle, keywords, screenshots, etc.) is still managed
manually in App Store Connect — `ios/fastlane/metadata/en-US/` only has `release_notes.txt`, and
`release` only uploads whichever files exist there, so nothing else gets touched.

Store screenshots (App Store iPhone and iPad, Play and F-Droid phone) are generated
from the apps rather than taken by hand, when the UI they show has changed:

```
gh workflow run store-screenshots.yml --ref <branch>   # ~45 min; on main, or a branch to try one
scripts/update-store-screenshots.sh <run id>          # puts them in place; review and commit
```

F-Droid reads its set (`android/src/fdroid/play/listings/en-US/graphics/`) from the repo with its
next build. The others go up with their own lanes, not with `release`/`deploy`:
`cd ios && fastlane ios upload_screenshots` once `release` has created the version being
prepared for submission (it replaces all of that version's screenshots, so it needs both the iPhone
and iPad sets), and
`cd android && fastlane android upload_screenshots` (replaces the Play listing's). Try the latter
with `SUPPLY_VALIDATE_ONLY=true` first: Play checks the upload but nothing is published. If it stops
with "More than one release found in this track" (e.g. during a staged rollout), set
`SUPPLY_VERSION_CODE` to a version code on the production track; it only has to find a release, as
the screenshots belong to the listing. The Play set
comes from the gms build, whose map needs a `MAPS_API_KEY` repository secret that works for
debug-signed builds; without one, its map has no tiles.

## 2. Android: Google Play

```
./build.sh --deploy-android-internal
```

This is `android fastlane deploy`. It:
- Requires a clean git working tree, then bumps `versionName`/`versionCode` in
  `android/build.gradle.kts` and commits that bump by itself.
- Builds `standardGmsRelease` as an AAB.
- Prompts for the keystore password, then uploads to Play's **internal** track.

`deploy` leaves the version-bump commit local. Don't push it by hand: step 3 pushes `main`
for you once its checks pass. Review any other unpushed commits first, since they go out too, and
make them land before the bump: the next step needs the bump commit to be HEAD, so don't commit
anything on top of it (if you did, move it ahead of the bump, or push it separately and re-run
`deploy`).

Once you've tested the internal build, promote it through Play's tracks:

```
./build.sh --deploy-android-promote-alpha        # internal -> closed testing (alpha)
./build.sh --deploy-android-promote-production    # alpha -> production, 100% rollout
```

These are pure track promotions (no new binary, no metadata/changelog re-upload).

## 3. F-Droid

```
./build.sh --deploy-android-github-binaries
```

This is `android fastlane release_github_binaries`. Run it after step 2's `deploy`, from `main`
with a clean tree. It:
- Checks, before pushing `main` (the push still happens before the build and upload finish): `v<versionName>` on GitHub (a failing `git ls-remote` aborts
  the lane rather than skipping the check), then that HEAD is the version-bump commit
  (`Bump Android version to <versionName> ...`) or only adds commits after it that touch nothing
  but `ios/`, `android/fastlane/` or `*.md` files (e.g. the iOS deploy's version bump), so the tag holds HEAD's Android code. `FORCE_RETAG=1` skips the bump-commit check (the tag then goes on HEAD), and also replaces an annotated remote tag with a lightweight one.
- Stops unless HEAD is on `origin/main`; a local `main` that is only ahead (deploy's
  version-bump commit) is pushed after those checks.
- Stops if `v<versionName>` is already on GitHub at another commit: that version was released,
  so run `deploy` first. Run it again at the same commit (say, after a failed upload) and it just
  re-uploads. To repair a release at its original commit, check that commit out
  (`git checkout --detach <sha>`) and set `FORCE_RETAG=1`.
- Builds signed `standardGms` (universal) and `standardFdroid` (per-ABI) release APKs in a fresh
  clone (in a temp dir) of the commit the tag will point at, with only `local.properties` copied
  in (not `local.gradle.kts`, which may redirect build output). Both matter for F-Droid's reproducible-build check: leftover
  incremental output changes the dex, and AGP writes the checkout's commit hash into the APK
  (`META-INF/version-control-info.textproto`), so APKs built at a later HEAD never match (#508).
- Tags the version-bump commit (HEAD with `FORCE_RETAG=1`) as `v<versionName>` and pushes the tag (lightweight, so F-Droid records the commit).
- Creates a GitHub Release at that tag and uploads all the APKs as assets.

Nothing else is manual. `fdroiddata/metadata/net.af0.where.yml` has `AutoUpdateMode: Version` and
`UpdateCheckMode: Tags ^v[\d.]+$`, so F-Droid's own CI notices the new tag, updates the `Builds:`
entries, and diffs its own reproducible build against the `standardFdroid` APKs uploaded above —
give it some time (it runs on its own schedule, not on push).

## 4. iOS: TestFlight and App Store

```
./build.sh --deploy-ios-testflight    # ios fastlane beta
./build.sh --deploy-ios-appstore      # ios fastlane release
```

Both bump `CURRENT_PROJECT_VERSION` in `ios/project.yml` (regenerating the Xcode project so it
sticks), build a release IPA, and upload — `beta` to TestFlight with `release_notes.txt` as the
changelog, `release` to App Store Connect with `submit_for_review: false` (it stages the build;
you still submit for review yourself in App Store Connect) and `release_notes.txt` uploaded as
the version's release notes, nothing else touched.

One-time setup, if you haven't already: `cd ios && bundle exec fastlane bootstrap_signing`
(needs `FASTLANE_ASC_KEY_ID`/`FASTLANE_ASC_ISSUER_ID` env vars and an App Store Connect API key
`.p8` dropped in `ios/fastlane/signing/` — see the comment at the top of `ios/fastlane/Fastfile`).

## Credentials reference

| Var / file | Used by |
|---|---|
| Keystore password (prompted) | `--deploy-android-internal`, `--deploy-android-github-binaries` |
| `PLAY_STORE_JSON_KEY` (default: `android/fastlane/signing/where_play_store_api_key.json`) | `--deploy-android-promote-*` |
| `FASTLANE_ASC_KEY_ID`, `FASTLANE_ASC_ISSUER_ID`, `ios/fastlane/signing/AuthKey_*.p8` | both iOS lanes |
| `gh` CLI, authenticated | `--deploy-android-github-binaries` |

None of the above go through GitHub Actions/CI secrets — all signing and store uploads run
locally.

## Server

The server isn't released alongside the apps. Deploy it independently whenever its own changes
are ready on main:

```
./scripts/deploy-server.sh
```

This tags the current `origin/main` as `server-vYYYY.MM.DD.N` and pushes the tag; the Deploy
Server workflow deploys that commit to Fly. Merging to main does not deploy, and app release
tags (`v*`) don't either. To roll back, run the workflow by hand (`workflow_dispatch`) on an
earlier `server-v*` tag.
