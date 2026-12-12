## ✉️ feat(manager): email S/MIME settings, the `SMIME_SIGNING` connection form, the self-test panel and the operator prompt — v3 phase C2 UI (2026-12-09)

**Repo:** EDDI · **Branch:** `feat/email-smime`

The Manager side of the S/MIME, self-test and `emailControl` backend that landed in the phase C2 backend change
(`2026-11-21-feat-email-smime`). Targets `main`; the backend was squash-merged first.

### What changed and why

- **Email settings.** An S/MIME section (`emailControl.smime.sign`, the signing connection) and the SMTP fields in trigger
  mode, where the relay serves only the self-test. The create dialog and the channel page write `emailControl` and check
  it with the backend's save-time rules.
- **`SMIME_SIGNING` connection form.** App-kit validation, labels and the certificate and password fields (vault
  references only).
- **Self-test panel** on the channel page, one title per finding code (including `smime.untrusted-root` and
  `smime.chain-broken`), in all 11 locales. It polls one request at a time, keeps asking until the server answers
  `done` or `expired`, clears a stale poll error, and resets its verdict when the integration or the viewed version changes.
- **Operator.** The prompt describes `emailControl`, `SMIME_SIGNING`, the maximum hold, the untrusted-root rule, the
  chain and bundle refusals and the self-test, with a pointer to the `email-integration` sections for the detail. No
  allow-list change. Operator revision is `main`'s plus one.
- **Docs.** `email-integration.md` names the Manager's **Run self-test** button.

### Merge note

`feat/email-smime-backend` was squash-merged into `main` as #1514, so this branch was merged with `origin/main` using the
last backend commit it contained as the merge base; the backend files are `main`'s. Where `main` had condensed the operator
prompt's email section, the S/MIME text was re-fitted to it.

### i18n fix

The merge with `main` had left the self-test and S/MIME strings inside the `emailSenders` namespace of every locale file;
they are back under `emailChannel`, where the components ask for them (`i18n:check` and `i18n-drift.test.ts` were red).
