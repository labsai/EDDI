## docs: README, release notes and upgrade guide for 6.8.0 (2026-12-22)

**Repo:** EDDI (`chore/release-6.8.0-prep`)

**What changed and why:**

- [README](../../README.md): it still named Slack as the only channel. It now lists Teams, Discord and email, document work, Google Shared Drives and SharePoint as knowledge-base sources, Agent Health and ML-DSA signing keys.
- [Release notes](../release-notes.md): a 6.8.0 row. Its date reads "not yet released" and is filled in when the tag is created.
- [Upgrade guide](../upgrading-from-6.5.md): three sections were missing: the Slack changes (unmentioned thread replies, the `teamId` check against the bot token), the order for a rolling upgrade before the first ML-DSA key, and the OpenAI models that now use the Responses API.
- [Teams](../teams-integration.md) and [Microsoft 365](../microsoft-365.md) said "Since v6.7.0"; both first ship in 6.8.0.

**Decision:** organizations are not mentioned, because they cannot be enabled in 6.8.0.

**Next:** set the release date in the release notes when 6.8.0 is tagged.
