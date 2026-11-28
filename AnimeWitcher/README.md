# Anime Witcher — CloudStream extension

This module integrates the Anime Witcher catalogue with CloudStream:

- Search and the two catalogue sections try the `series` and `most_watched_animations` Algolia indexes when the current search settings can be retrieved.
- Search settings are fetched from the Firestore settings document when the extension runs. They are held in process memory only; no Algolia key or cookie is embedded, written to disk, or logged by this module.
- The provider tries a Firestore REST fallback for catalogue paging and title-prefix search if Algolia is unavailable. This path is intentionally narrower than Algolia's full-text search and has not been verified against live access rules.
- Episode loading tries the app's episode-summary document first, then the episodes collection. Playback tries episode quality URLs, the `servers2/all_servers` summary, the visible-server collection, CloudStream's extractors, and the app's per-server delimiter configuration.

## Local checks

```sh
./gradlew :AnimeWitcher:testDebugUnitTest :AnimeWitcher:make --no-daemon
```

Unit tests use synthetic fixtures for Firestore documents, Algolia hits, episode/server summaries, route encoding, media URL validation, and server-marker extraction. They do not contact Anime Witcher's Firestore project, Algolia, or video hosts. Access rules, current catalogue availability, and live playback links therefore still require verification in CloudStream.

The `plugins.json` entry starts with `fileSize: 0` because no local `.cs3` artifact could be built in the restricted sandbox. The included GitHub Actions workflow runs the unit tests, builds the artifact, and replaces that placeholder after a successful build. Until then, this source module is not a published/installable `.cs3` package.
