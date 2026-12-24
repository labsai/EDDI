## Teams signing keys load again: the size limit was below what Microsoft serves (2026-12-23)

**Repo:** labsai/EDDI · **Branch:** `fix/teams-signing-key-size`

- **Problem:** `TeamsSigningKeys` refused a key document over 256 KB. The Bot Connector's document (`https://login.botframework.com/v1/.well-known/keys`) is 765 KB today, because its 217 keys carry their certificate chains. No key was loaded, so every real Teams message would have been refused as signed by an unknown key. The Teams channel has not been in a release yet.
- **Fix:** the limit is 4 MB, about five times today's size. A document over it is still refused as a whole.
- **A slow key server no longer holds up messages:** fetches run in the background. Keys are renewed after 12 hours without anyone waiting; past 24 hours (nobody wrote to the bot, or renewals failed) the message that starts the renewal waits. Every wait is at most 5 seconds, and at most 20 requests wait at once; it used to last until the fetch ended. A failed renewal is repeated hourly.
- **503 instead of 401** when the key is not known and the last fetch failed or is still running: the message was not judged. Counted as `eddi_teams_requests_refused_total{reason="keys_unavailable"}`.
- **Less traffic from unknown keys:** a token with an unknown key id refetches at most every 5 minutes (was 1), and every minute only while the last fetch failed.
- **`@since`** of the Teams classes says 6.8.0, the first release that will have them.
- **Why the tests missed it:** they replaced the download itself, so the limit never applied, and the fake server of the live test served a small document. `TeamsSigningKeysTest` now enforces the limit of each request against a document twice today's size.
- **Org hand-off guard:** the background fetch loads public keys shared by the whole instance, so it needs no organisation binding; `TeamsSigningKeys` is listed in `OrgHandOffGuardTest` and says why.
