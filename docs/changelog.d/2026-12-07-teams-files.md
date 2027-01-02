## ✨ feat(teams): files sent to the bot in a personal chat (T4) (2026-12-07)

**Repo:** EDDI (`feat/teams-files`, on `main` after the Teams integration (#1588) merged)

### What changed and why

A Teams integration with `platformConfig.files` set to `true` now reads the files a user sends the bot in a personal
chat. They are stored in the conversation's attachments and reach the turn the way the email channel passes them:
an `attachment_<n>` context entry (`storageRef`, `fileName`) per stored file, plus `teamsFiles` with every file and
its `attachmentId` or skip reason. A message that is only a file becomes the input `Attached: <names>`, and the user
is told which files were left out. Off by default; with it off nothing is downloaded and the app manifest is unchanged.

- **`TeamsFileDownloader`** (new) fetches only the attachment's `downloadUrl`, exactly as received: `https`, a
  single-label host directly under `sharepoint.com`, no user info, the default port, `SsrfPolicy.STRICT`, no
  redirects (a 3xx is a failure), the body capped by `eddi.teams.max-file-bytes` (10 MiB) and refused whole rather
  than truncated. Executables are refused by name and by content (`AttachmentClassifier.isExecutable`, now public).
  The URL is never logged or stored, because its `tempauth` parameter is a credential; logs name the host only.
- **Token.** A bearer is sent only when the integration's `fileConnection` names a certificate
  (`private_key_jwt`) client-credentials connection that is still the bot's own (client id, the tenant's pinned token
  endpoint, scope `https://<fileHost>/.default`), its `baseUrlAllowlist` admits the URL, the URL's host is
  `fileHost`, and the file belongs to the integration's tenant. Otherwise a link that still carries `tempauth` is
  fetched without a token; anything else is skipped as `no_token`.
- **Save checks.** `ChannelTypeDescriptor` gained `additionalConnectionKeys()` and `validateAdditionalConnection()`;
  `ChannelConnectionCredentials.validateForSave` applies the use check and the type's checks to each extra connection.
  Teams requires the certificate, the allowlist entry for `https://<fileHost>`, and a token obtained at save time
  (`proveServiceIdentity`). `ConnectionResolver.oauthClientAuthMethodOf` reads the method without resolving anything.
- **Manifest.** `supportsFiles` follows `files`. `File.ReadSelected.User` (RSC, `Application`) is declared only with
  files on and only from 2027-01-15, through an injectable clock, because Teams refuses to install an app that
  declares it earlier. A package built before that date has to be built again, with a higher `packageVersion`.
- Docs: `teams-integration.md` → Files, the two new keys, the setting; `configuration-reference.md`.

### Design decisions

- **Option B, with a change the approval did not foresee.** Microsoft's file-bot page (updated 2026-12-04,
  <https://learn.microsoft.com/en-us/microsoftteams/platform/bots/how-to/bots-filesv4>) confirms both dates: the
  `tempauth` fallback ends 2027-03-01 and the RSC permission is accepted from 2027-01-15. It also requires the token
  to be an app-only token for the file's SharePoint host obtained with a certificate, a federated credential or a
  managed identity; a client-secret token gets 401 from 2027-03-01. So `fileConnection` must use `private_key_jwt`,
  and the design pins one host per integration (`fileHost`): OneDrive in the other geographies of a multi-geo tenant
  and sovereign clouds (where Teams offers no bot files) are not supported.
- `GraphClient`'s host check is unchanged; the downloader is separate and narrower.
- Only personal chats: in channels and group chats Teams sends links, not file attachments.
- One file is downloaded and stored at a time, so an activity holds at most one file in memory; at most five files per
  message. If the conversation turns out to have ended, the stored files are copied to the fresh one.
- **Platform Operator unchanged.** Its Teams line already sends admins to `teams-integration` for fields and setup,
  where the Files section is; a prompt edit would only add a revision bump that collides with other operator PRs.

### Review fixes (independent review of a5e6efddae, 2026-12-17)

- **Downloads keep to the message's deadline.** `download` takes the handler's `givesUpAt`; a file that cannot start
  with two seconds to spare is skipped as `timeout`, and each request gets only the time left (at most 30 s).
- **Memory is bounded.** At most eight downloads run at once per node (`MAX_CONCURRENT_DOWNLOADS`); a file still
  waiting for a slot at the deadline is skipped as `busy`.
- **An ended conversation's files are moved, not copied.** After the copy into the replacement conversation the
  original is deleted, so a file is stored and counted against the quotas once; a failed copy is named to the user.
- **The token reaches only the shared file's area.** On a OneDrive host it is sent only for paths under `/personal/`;
  the docs ask for an app registration without SharePoint or Graph application permissions.
- **A refused token falls back to `tempauth`.** A 401 or 403 with the token, while the link still carries `tempauth`,
  is retried once without it.
- **Not changed, documented:** after 2027-03-01 only the home tenant and one OneDrive host get tokens; other files are
  skipped as `no token` and the user is told. A host list is a follow-up if a multi-geo tenant needs it.
- **Refuted:** the extra-connection check in `ChannelConnectionCredentials.validateForSave` runs after the early
  return taken when `platformConfig.connection` is absent. For Teams that branch cannot be reached (`connection` is
  required and its absence refuses the save), and no other type declares an additional connection key.

### Verification

Unit tests: `TeamsFileDownloaderTest` (targets, tempauth, encoding kept, token only for its host, tenant and
certificate, fallback, redirect, oversize, executables), `TeamsChannelTypeTest` (keys, save checks),
`RestTeamsAppPackageTest` (date gate), `TeamsActivityHandlerTest` (context, skipped notice, personal-only). No live
tenant test: downloading needs a Teams tenant and a bot with a certificate.

### Next

On or after 2027-01-15, regenerate and update installed app packages. Live-test against a tenant before 2027-03-01.

### Updated to `main` (2027-01-01)

- Saving an integration requires membership of the spaces its credentials name. `fileConnection` is left out of that
  check, like `connection`: a shared connection is governed by the use check, which the save already makes.
- Files of a message the conversation did not take (it waits for an approval, or the turn never started) are removed
  again. They stayed stored, counted against the quotas, and were stored once more when the message was sent again.
- The download token is refused for a path that leaves `/personal/` through `.` or `..`, encoded or not, and `fileHost`
  must be a OneDrive host (`<tenant>-my.sharepoint.com`).

### Fix found by the live test (2027-01-02)

A file was stored without a type. Only formats with a signature can be told from their content, so a `.txt`, `.csv` or
`.md` was stored as `application/octet-stream` and a `.docx` as a ZIP, and the agent was told the type is unsupported
instead of getting the content. `TeamsFileDownloader.mimeTypeOf` now takes the type from the file name where the content
agrees with it (`DocumentExtractors.claimedMimeType` names the endings), readable text under any other ending is
`text/plain`, and everything else is left to the store's detection. Found against running instances on MongoDB and
PostgreSQL; the unit tests had expected the missing type. Agents read text and PDF attachments only, in every channel,
so an Office file now carries its right type but still has no readable text; `teams-integration.md` says so.

A review of that fix found that text attachments were always decoded as UTF-8: a German Excel export (Windows-1252) lost
its umlauts and a UTF-16 file arrived as garbage. `AttachmentTextExtractor` now uses the decoder document ingestion
already had (`PlainTextExtractor.decode`), so this is fixed for attachments of every channel and for uploads.

### Review fixes (2027-01-02)

- A message whose files used up its time no longer starts a turn that would be given up at once: its files are removed
  and the user is told that the agent did not get the message. The same holds when moving the files out of an ended
  conversation took too long, and they are also removed when its replacement cannot be opened or has ended as well.
- Files are also removed when the message is refused before a turn exists (quota, agent not deployed, processing
  restricted) and when a queued turn is dropped after the wait for it has ended. A message whose turn is known not to
  have run is answered with "the agent did not get your message" instead of "may still be working".
- A download that fails unexpectedly (a connection store that is down, for one) skips that file only; the other files
  and the skip notice go on.
- A download slot is held until the file is stored (`Outcome` is closeable), so eight slots bound the memory downloads
  take. It was given back before the bytes were stored.
- A test shows that the use check covers `fileConnection` on its own. It also found that the refusal named
  `platformConfig.connection` next to `platformConfig.fileConnection`; it names only the second now.
