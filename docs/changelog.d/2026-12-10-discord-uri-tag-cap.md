## Discord: HTTP metrics URI-tag cap raised to 600 (2026-12-10)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

The Discord endpoints take the API to 401 distinct paths, so `max-uri-tags=500` left less than the 100
tags of headroom `HttpMetricsUriTagsConfigTest.capCoversTheApi` requires. The cap is now 600.
