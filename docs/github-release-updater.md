# GitHub releases updater

Builds can update themselves from the GitHub releases of a repository instead of the Telegram update channel. The
feature is off unless the build sets `GITHUB_UPDATE_REPO`; builds without it behave exactly as before.

When enabled, the app reads the manifest of the latest release,
`https://github.com/<repo>/releases/latest/download/update.json`, once a day and on demand, downloads the APK that fits
the device from `https://github.com/<repo>/releases/download/<tag>/<apk>`, verifies it and installs it with
`PackageInstaller`. The Telegram channel updater is not used in such builds.

The updater does not use the REST API (`api.github.com`): anonymous API requests are limited to 60 an hour per IP
address, and behind a shared VPN or NAT exit other clients use that up, so checks there fail with HTTP 403. Release
downloads are redirected to GitHub's CDN and are not subject to that limit. If GitHub still refuses a request with a
rate limit (HTTP 429, or 403 with `Retry-After` or `x-ratelimit-remaining: 0`), the error says so and when to retry,
and the daily check is postponed until then (at least an hour, at most a day after the failure).

The update row at the top of the Nagram settings shows the installed version and the state of the updater (a known
newer release, download progress, the last error). A tap installs a known update right away, or checks and offers what
it finds; a long press turns the daily check on or off. A newer release found by the daily check is offered in a
dialog the next time the app is in the foreground, and stays in the row after **Later**.

## Build properties

| Property | Required | Meaning |
| --- | --- | --- |
| `GITHUB_UPDATE_REPO` | yes | `owner/repo` whose releases are checked. Empty disables the updater. |
| `GITHUB_UPDATE_ASSET_FILTER` | if the repository publishes (or may ever publish) more than one runtime flavor, and for APK names without an ABI | Case-insensitive part of the APK name that this build must pick, e.g. `-lite` / `-full` or `-normal-` / `-plugin-`. |
| `GITHUB_RELEASE_TAG` | no | Tag the build is published under, shown as the installed version in the update dialog (defaults to the version name). |

Each property is taken from the first of these sources that defines it, even with a blank value (so
`-PGITHUB_UPDATE_REPO=` turns the updater off whatever the other sources say):

1. a Gradle property: `./gradlew -PGITHUB_UPDATE_REPO=owner/repo ...`;
2. `local.properties`, or the base64 `LOCAL_PROPERTIES` environment variable, which replaces `local.properties`
   entirely when set;
3. an environment variable of the same name.

`GITHUB_UPDATE_REPO` is validated at configuration time. The updater is never active in debug builds.

## What a release must contain

The updater only looks at the release GitHub marks as **latest** (drafts and prereleases are never latest), and only
through public download URLs, so the repository must be public.

- **APK assets** named with `[A-Za-z0-9._-]` only. Per flavor, either one APK per ABI with the ABI in its name
  (`...-arm64-v8a.apk`, `...-armeabi-v7a.apk`, `...-x86.apk`, `...-x86_64.apk`), and/or a `...-universal.apk`. The
  device's primary ABI is preferred, then the universal APK, then its other ABIs. An APK without an ABI in its name
  (such as canary's `-lite.apk` / `-full.apk`) is only picked when `GITHUB_UPDATE_ASSET_FILTER` leaves exactly that
  one APK. If several APKs fit equally, nothing is installed.

  The package name and signing key are the same for every flavor, so they cannot tell flavors apart: if the repository
  publishes, or may ever publish, more than one runtime flavor (even in separate releases), every build must set
  `GITHUB_UPDATE_ASSET_FILTER` to its own flavor.
- **`update.json`**, an asset with that exact name describing the release:

  ```json
  {
    "tag": "13.4.6-g434028",
    "versionCode": 100161,
    "notes": "Text shown in the update dialog",
    "apks": [
      {"name": "NagramXF-13.4.6-g434028-100161-arm64-v8a.apk", "size": 98765432, "sha256": "<64 hex digits>"}
    ]
  }
  ```

  `tag` is the tag of this release (the APK is downloaded from it); it must not contain `/`, `\`, `?`, `#`, `%` or
  whitespace, so a tag like `release/v1.2.3` is rejected. `versionCode` is the `versionCode` of the APKs in the
  release: an update is offered only when it is higher than the installed version code. `apks` lists every APK of the
  release with its exact size in bytes and SHA-256 digest. A release without `update.json` is reported as such and
  never installed.
- **The same signing key** as the installed app.

Before installing, the app checks the download size, the SHA-256 digest, and the APK's package name, version code and
signing certificates against the installed app.

A `SHA256SUMS` file and a `versionCode N` line in the release notes are not read by the updater, but older builds of
it (which used the REST API) need them, so keep publishing them while such builds may be installed.

GitHub rewrites some characters in asset names (the parentheses in `NagramXF-v13.4.4-abc1234(1255)-lite.apk`, for
example). Rename the APKs to `[A-Za-z0-9._-]` names first, then hash, describe and upload those same files.

## Example: GitHub Actions

The job needs `permissions: contents: write` to create the release.

```yaml
      - name: Build
        env:
          LOCAL_PROPERTIES: ${{ secrets.LOCAL_PROPERTIES }}
        run: |
          ./gradlew :TMessagesProj:assembleNormalRelease \
            -PGITHUB_UPDATE_REPO="$GITHUB_REPOSITORY" \
            -PGITHUB_RELEASE_TAG="$GITHUB_REF_NAME"

      - name: Release
        env:
          GH_TOKEN: ${{ github.token }}
        run: |
          set -euo pipefail
          OUT=$RUNNER_TEMP/release
          mkdir -p "$OUT"
          CODE=
          for apk in TMessagesProj/build/outputs/apk/normal/release/*.apk; do
            badging=$("$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$apk")
            c=$(printf '%s\n' "$badging" | sed -n "s/^package: .* versionCode='\([0-9]*\)'.*/\1/p")
            [ -n "$c" ] && [ "$c" -gt 0 ] || { echo "no versionCode in $apk"; exit 1; }
            [ -z "$CODE" ] || [ "$CODE" = "$c" ] || { echo "APKs with different version codes"; exit 1; }
            CODE=$c
            # Safe asset name: keep the flavor/ABI suffix, drop the parentheses.
            name=$(basename "$apk" | tr '()' '..' | tr -c 'A-Za-z0-9._\n-' '_')
            cp "$apk" "$OUT/$name"
          done
          [ -n "$CODE" ] || { echo "no APK built"; exit 1; }
          NOTES="Release notes"
          (cd "$OUT" && sha256sum *.apk > SHA256SUMS)
          # The manifest the updater reads through releases/latest/download/update.json.
          for apk in "$OUT"/*.apk; do
            jq -n --arg name "$(basename "$apk")" --argjson size "$(stat -c %s "$apk")" \
              --arg sha256 "$(sha256sum "$apk" | cut -d' ' -f1)" '{name: $name, size: $size, sha256: $sha256}'
          done | jq -s --arg tag "$GITHUB_REF_NAME" --argjson code "$CODE" --arg notes "$NOTES" \
            '{tag: $tag, versionCode: $code, notes: $notes, apks: .}' > "$OUT/update.json"
          gh release create "$GITHUB_REF_NAME" "$OUT"/*.apk "$OUT/SHA256SUMS" "$OUT/update.json" --latest \
            --title "$GITHUB_REF_NAME" --notes "$NOTES

          versionCode $CODE"
```

The version code has to grow with every release: it comes from `verCode` in `TMessagesProj/build.gradle`.
