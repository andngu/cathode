# Cathode Launcher (`dev.cathode.launcher`)

Zero-external-dependency Android TV home screen designed to pair with Cathode Bridge (`dev.cathode.bridge`).

## Try the launcher without changing the default home app

1. Install and [provision the Bridge](../README.md). Install the launcher APK from the same build. The current Gradle release variants both use the local debug signing key. For distribution, sign both APKs with the same persistent release key.
2. Enable notification access for the Bridge so it can read playback. Configure [the gateway token and playback routes](../../README.md#goodnight-and-launcher-integration) and restart the gateway. Setting `CATHODE_TMDB_TOKEN` sends recent playback titles to TMDB.
3. Open Cathode Launcher from the TV app list or run `adb shell am start -n dev.cathode.launcher/.MainActivity`. The media rows appear once they have content. To check publication, query `tv_upcoming` and look for a nonzero `updated_ms`.
4. To test a watchlist item, call `tv_watchlist` with `{"action":"add","media_type":"movie","tmdb_id":550,"package":"com.example.player"}`. Replace the example package with an installed player. Return to the launcher after the next refresh. Use `"action":"remove"` with the same media type and ID to remove the entry.

The loopback feed is readable by other apps on this TV. It includes viewing progress and artwork. Turning off the gateway stops updates and leaves the last saved feed on the TV.

## Architecture & Dependencies

- **Zero runtime dependencies**: Built solely on Android platform APIs (`HttpURLConnection`, `BitmapFactory`, `Canvas`, `SharedPreferences`, `PackageManager`). `junit:4.13.2` is test-only.
- **Strict JSON parser** (`data/StrictJson.kt`): Self-contained RFC 8259 parser with length and nesting limits so feed parsing runs identically on Android and JVM unit tests.
- **Loopback feed client** (`data/FeedClient.kt`): Talks exclusively to `http://127.0.0.1:8766` (`/launcher/feed` and `/launcher/art/{id}`). Redirects are disabled (`instanceFollowRedirects = false` and HTTP 3xx rejected), timeouts are short, and response sizes are bounded (512 KB JSON, 384 KB JPEG artwork).
- **Network security config** (`res/xml/network_security_config.xml`): Denies cleartext traffic globally (`usesCleartextTraffic="false"`) and allows cleartext only for `127.0.0.1`.
- **Stale-while-revalidate caching** (`data/FeedRepository.kt`, `data/FeedCache.kt`):
  - `onResume()` reuses the in-memory feed before starting a background refresh. The target of a first paint under 50 ms still needs measurement on hardware.
  - Cold start hydrates the atomic on-disk feed JSON/ETag cache before revalidating with `If-None-Match`.
  - Artwork uses a bounded in-memory LRU cache (`8 MB` cap, downsampled `RGB_565` bitmaps) and a bounded on-disk JPEG cache (`16 MB` / `80` files max, unreferenced files and `.tmp` leftovers pruned on feed updates).
  - Decoded bitmaps update matching cards in-place without tearing down rows or disturbing D-pad focus.

## Home Screen Rows & Controls

1. **Continue Watching** (shown when feed has items): Wide 16:9 cards with cached artwork, bottom progress bar, episode/time-remaining label, and corner app-icon badge. Selecting sends a resume broadcast to the Bridge.
2. **Pinned Apps**: Hero app tiles backed by `PinStore` and `LauncherCatalog`, preserving the uninstalled Spotify Play Store placeholder.
3. **Release Calendar** (shown when feed has items): Horizontal strip of upcoming and newly available episodes/movies with date/status pills (`TONIGHT`, `NOW`, `TOMORROW`, `FRI`, `JAN 14`). Selecting an aired item resumes playback; selecting an unreleased item opens a dark D-pad-friendly details dialog.
4. **Apps**: Compact 6-column grid of all remaining installed TV apps.
5. **Header Settings button**: Launches Android TV Settings.

### D-pad Controls

- **Arrows**: Deterministic cross-row navigation across visible rows, auto-scrolling horizontally and vertically with unclipped focus rings.
- **OK**: Resume/play media card, open details dialog for unreleased calendar card, launch app, or open Settings.
- **Hold OK / Menu** (on app tiles): Pin or unpin apps.
- **Back**: Consumed on Home so pressing Back never exits or flickers.

## Bridge Resume IPC

Selecting a Continue Watching item or an available Release Calendar item triggers an explicit broadcast via `LauncherResumeClient`:

- Target: `dev.cathode.bridge/dev.cathode.bridge.launcher.LauncherResumeReceiver`
- Action: `dev.cathode.bridge.ACTION_LAUNCHER_RESUME`
- Extra: `card_id` (validated against `^[A-Za-z0-9_-]{1,64}$`)
- Permission: `dev.cathode.bridge.permission.LAUNCHER_RESUME` (`signature` protection level)

Both `dev.cathode.bridge` and `dev.cathode.launcher` must be signed with the same key. The launcher verifies `PackageManager.checkSignatures(...) == SIGNATURE_MATCH` before sending. If the Bridge is unavailable or unsigned/mismatched, the launcher falls back to launching the card's `packageName` directly (if installed) or shows a brief toast. Public feed responses never expose deep-link URIs or macro names.

## Build, Test & Lint

From `android/` with `JAVA_HOME` pointing at JDK 17 and `local.properties` configured:

```bash
./gradlew --offline :launcher:testDebugUnitTest :launcher:assembleRelease :launcher:lintDebug
```
