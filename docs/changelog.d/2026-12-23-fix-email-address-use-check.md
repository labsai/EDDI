## 🔒 fix(email): changing an email integration's address or switching replies on checks USE on its connections (2026-12-23)

**Repo:** EDDI (`fix/email-address-use-check`)

- **An `address` change is a new use of the connection.** An update that keeps the stored mail login does not ask for USE
  on the connection again. [`EmailChannelSupport.mailLoginKept`](../../src/main/java/ai/labs/eddi/integrations/email/EmailChannelSupport.java)
  now compares the mailbox address as well as the connection name and the IMAP and SMTP origins, because an OAuth login
  opens the mailbox `address` names, and a `MAILBOX` connection picks its grant by it.
- **No exemption for `BASIC`.** Such a connection logs in as its own user name, but `address` is still the sender its
  replies go out as. An exemption would also have to read the connection's auth type before USE is established, and that
  type can change after the save.
- **Switching from `trigger` to `conversation` mode is a new use too,** also when `smtpHost` was already set for the
  self-test: the mailbox then starts sending what the agent writes. Switching back with the relay kept is not.
- **The S/MIME signing connection follows the same rules.** `signingKept` compares the address and the mode too, so USE on
  the signing connection is checked before its certificate is looked at for a new address.
- **Unrelated edits stay possible without USE:** sender lists, roles, targets and held-mail decisions. Addresses are
  compared normalised, so a change of upper or lower case is not a new address.
- **Docs:** [Email integration](../email-integration.md) now says which edits check USE again.
- **Upgrade note:** an editor who changes `address` now needs USE on the mail connection and, with signing on, on
  the signing connection; so does one who switches replies on. Stored integrations are unaffected
  until then.
