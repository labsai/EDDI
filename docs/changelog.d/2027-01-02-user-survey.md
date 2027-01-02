## ✨ feat(ui): a link to the user survey, for administrators (2027-01-02)

**Repo:** EDDI (`feat/user-survey`)

### What changed and why

Nobody knows who uses EDDI: it has no telemetry, and Docker pulls and GitHub traffic are mostly
machines. There is now a survey at `eddi.technology/survey/`, linked from the README, a new
`ADOPTERS.md`, the Manager's Updates page (administrators only) and a card on the Manager dashboard.

- `engine/usersurvey/` with `GET`/`PUT /administration/user-survey` (administrators only) decides
  when the card is due and keeps the answer in `system_settings`.
- `user-survey-card.tsx` shows it, in all 11 languages.
- `eddi.user-survey.enabled` / `EDDI_USER_SURVEY_ENABLED`, passed through by the Compose files and the
  Helm chart (`eddi.userSurvey.enabled`, chart 3.4.0).
- `PRIVACY.md` now states what EDDI sends to its makers: nothing. It also describes the
  update check's requests to GitHub, from the server and from browsers.

### Design decisions

- **A plain link, never an embedded form.** EDDI makes no request and the Content-Security-Policy is
  unchanged. The link has no parameters and is `noreferrer`, so the survey page does not learn the
  deployment's address.
- **A dashboard card, not a pop-up.** It covers nothing and waits a week from the first time an
  administrator opens the dashboard. Age is the only condition: someone who never got an agent running
  is worth hearing from too.
- **One answer per deployment.** Opening or declining the survey ends it for every administrator;
  "Later" waits 30 days. The date and the answer share one key, and no user name is stored with it. The
  audit ledger records the request, like any administrative change.
- **Card and link are absent on a white-labelled deployment**, without an override, and with
  `EDDI_USER_SURVEY_ENABLED=false`. The server decides (`enabled` in the status).
- The address is ours, so the form tool behind it can change without breaking installed versions.
- **Platform Operator:** unchanged. The endpoint is not on its allow-list, since answering for the
  administrators is not its business; the setting is on the docs page it can read.

### Before this is merged

`https://eddi.technology/survey/` must be live (separate website repository), or the links lead
nowhere.
