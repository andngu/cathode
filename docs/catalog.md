# Gateway Catalog & Feed Publisher

`gateway/catalog.blood` compiles a cross-app **Continue Watching** row and an upcoming **Release Calendar** from watch history (`gateway/history.blood`) and persisted manual overrides (`gateway/watchlist.blood`), resolves metadata and artwork via TMDB over HTTPS, and pushes the compiled feed to the Android Bridge with authenticated `PUT /launcher/feed`.

See the [setup and MCP tools](../README.md#goodnight-and-launcher-integration) for the opt-in token, app routes, macro permissions and per-TV controls. The gateway uses the 100 most recent history rows per TV. It refreshes on startup, on watchlist or history changes and every six hours. A metadata outage leaves the previous calendar and launcher feed in place. Missing artwork or a single deleted TMDB title does not block publication.

## Entry Point

```blood
priv fn publish_catalog(
    tv: TvDevice,
    token: str,
    plays: Vec<HistoryEntry>,
    items: Vec<CatalogItem>,
    routes: Vec<CatalogRoute>,
) -> str needs { http.Client, std.sys.Clock }
```

- `tv`: target paired TV device (`tv.direct` must be a valid direct Bridge HTTP URL and Bearer token).
- `token`: TMDB v4 API read access token (sent only as `Authorization: Bearer <token>` to `https://api.themoviedb.org/3`).
- `plays`: watch history rows for the TV, **newest first**.
- `items`: persisted manual controls (`CatalogItem`), one record per `(media_type, tmdb_id)`.
- `routes`: per-app launch routes (`CatalogRoute`) with optional URI templates and macro fallback.
- Returns the **compact feed JSON (without `artwork`)** on success, or `failure(...)` on configuration/token/HTTP errors.

## Title Parsing & TMDB Resolution

`parse_media_title` cleans noisy `MediaSession` titles before searching TMDB:

- Normalizes dot- or underscore-separated scene names (`The.Last.of.Us.S01E09.1080p.WEB-DL.H264`) and Unicode dashes/bullets.
- Strips trailing streaming app suffixes (`| Hulu`, `- Netflix`, etc.) and bracketed quality/language tags (`[2160p]`, `(HD)`).
- Extracts release years (`(2024)`, `[2024]`, trailing `2024`) while preserving year-only movie titles like `1917`.
- Recognizes episode markers: `S01E02`, `S1 E2`, `S1.E2`, `S1:E2`, `S1-E2`, `S02E01-E02`, `1x02`, `Season N[,] Episode/Ep[.] M`, and standalone `Episode N` / `Ep. N` (defaults to season `1`).
- Searches `/3/search/tv` when an episode marker is present (falling back to yearless search if needed) and `/3/search/multi` otherwise.
- Results, TV details, season episode lists, movie details, and thumbnails are cached in memory for the duration of a single `publish_catalog` run.

## Canonical Merge, Thresholds & Overrides

Playback is merged across apps by canonical `(media_type, tmdb_id)`:

- **Resume package**: last-used valid app package across all apps for that item/episode, falling back to `CatalogItem.package`.
- **Progress calculation**: uses `position_ms` when `> 0`, otherwise `watched_ms`, and falls back to TMDB movie `runtime * 60_000` when `duration_ms <= 0`.
- **Minimum progress**: plays strictly below `5%` are ignored as previews/accidental starts.
- **Watched threshold**: `>= 85%` marks a movie or TV episode as watched.
- **Movies**: retired from both `continue_watching` and `upcoming_calendar` when auto-watched (`>= 85%`) or manually marked `watched = true`.
- **TV episodes**:
  - In-progress episodes (`5%..84%`) strictly beyond any watched point remain in `continue_watching` with `progress`, `remaining_ms`, and a label like `S1E2 · 30m left`.
  - Watched episodes (`>= 85%`) or manual `watched = true` overrides with `(season, episode)` advance to the next **aired** episode (`air_date <= today`), traversing season boundaries via `seasons[]` and skipping season `0` specials unless already watching season `0`.
  - Unreleased next episodes (`air_date > today`) move to `upcoming_calendar` instead of `continue_watching`.
- **Hidden items**: `hidden = true` mutes the title in Continue Watching. It preserves ongoing series updates and explicit watchlist entries in the calendar.

## Upcoming Calendar & Digital-First Dates

`upcoming_calendar` combines:

1. **Implicit ongoing TV** inferred from watch history (`in_production` or status `Returning Series` / `In Production` / `Planned`).
2. **Explicit watchlist entries** (`watchlisted = true`, excluding retired movies).

For movies, `pick_movie_release_date` prefers home-watchable release dates from `append_to_response=release_dates` (preferring US within each type before other regions):

1. Digital (`type = 4`)
2. Physical (`type = 5`)
3. TV (`type = 6`)
4. Theatrical (`type = 3`, then `2`, `1`)
5. Top-level `release_date`

Date buckets relative to the local calendar day:

| Bucket | Condition | `available` | Pill label |
| --- | --- | --- | --- |
| `available_now` | `date <= today` | `true` | `Tonight` (today) or `Available Now` |
| `this_week` | `1 <= date - today <= 7` | `false` | `Tomorrow` or short weekday |
| `coming_soon` | `date - today > 7` or undated | `false` | `Mon D` (or `TBA` if undated) |

Only digital, physical and TV release dates can mark a movie available at home. Future theatrical or general premiere dates carry a `· Theatrical` label. Once that date arrives, the card shows `Home release TBA` until a home release is confirmed.

## Routes & Safety

For each card, `catalog_resolve_route` matches `routes` by exact `package` name:

- Expands `{tmdb_id}`, `{media_type}`, `{season}`, and `{episode}` inside `uri`.
- Rejects URIs that exceed 2048 bytes, contain whitespace/control characters, leave placeholders unexpanded, or use blocked schemes (`file`, `content`, `intent`, `android-app`, `package`, `javascript`, `data`, `tel`, `sms`, `smsto`, `mailto`, `voicemail`, `blob`, `about`).
- Validates `macro` names against `^[a-z0-9][a-z0-9_-]{0,63}$` (`is_valid_macro_name`). Both `uri` and `macro` may be emitted so the Bridge can fall back `VIEW uri -> macro -> package`.
- Validates `packageName` against `BridgeHttpServer.PACKAGE_NAME_REGEX` and excludes `dev.cathode.bridge`.

## Artwork & Wire Limits

- Thumbnail source order: episode `still_path` (`w500`) -> `backdrop_path` (`w500`) -> `poster_path` (`w342`).
- Paths must be `/[A-Za-z0-9._-]+` without `..`.
- Decoded images are cropped to 16:9 (horizontal center for wide images, upper-center vertically for tall posters), resized to `320x180`, and JPEG-encoded (4:2:0, quality `80` -> `60` -> `40` fallback) to stay under `384 KiB`.
- Missing or corrupt artwork gracefully clears `art_id` on the affected card without failing publication.
- Wire limits match `android/app/src/main/java/dev/cathode/bridge/launcher/LauncherFeed.kt`:
  - Max body size: `6 MiB` (`artwork` entries stop being added before exceeding the limit)
  - Max cards per list: `40`
  - Max artwork entries: `100`
  - Max artwork JPEG bytes: `384 KiB`
  - Max title / label length: `200` / `40`
- `PUT /launcher/feed` sends `Authorization: Bearer <bridge_token>`, `Content-Type: application/json`, and `Accept: application/json`. Redirects are rejected.

## Tests

Run offline deterministic tests (stubbed TMDB HTTPS responses, synthetic PNG->JPEG resize, no live credentials or devices):

```bash
blood check
blood test -k catalog
```

## Remaining Gaps

- No live TMDB API or Android TV hardware verification was run in this environment (tests use stubbed HTTPS fixtures).
- `catalog.blood` does not perform persistent disk caching of TMDB responses/ETags across runs; caching is scoped to a single `publish_catalog` invocation.
- Multi-episode title parsing records only the first episode number (`S02E01-E02` -> `S2E1`).
- Unnumbered TV plays (apps that report only the series title) cannot auto-advance past an episode without a manual `CatalogItem` override.
