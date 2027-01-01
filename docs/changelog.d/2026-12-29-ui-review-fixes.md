## 🐛 fix(ui): problems found in the UI review (2026-12-29)

**Repo:** EDDI (`feat/ui-information-architecture`)

### Wording

- The "Intent routing" page no longer uses the old word "Trigger". It now talks about
  routes (New Route, Edit Route, Route deleted, and so on), in all 11 languages. The
  cluster "resync" text names intent routes too. Keys, addresses and API names are unchanged.
- "Unused resources" says "agent or workflow" instead of "agent or package".
- The error for an unavailable team library now says "Shared documents", the current name.
- Sidebar entry and page heading now use the same word in every language (agent health,
  secrets, capabilities, channels, variables, privacy, quotas, updates). Some short
  headings stay different on purpose, also in English: the "Health" panel inside an agent,
  and "Privacy" as a tab under "User data & privacy".

### Layout

- On phones, the dictionary editor, intent routing, the Insights cards and long team names fit the
  screen; delete buttons are reachable again.
- Opening a sidebar section near the bottom scrolls it into view.
- The secrets table shows who may use a secret without scrolling sideways. Dates have no time (the
  tooltip has it), and row actions are icons with tooltips and accessible names.
- `${vault:...}` and `${connection:...}` references stay readable in right-to-left languages.
- A team discussion's approval in Workforce names the team.
- The "Approved" mark of a knowledge base approval is green: it used a colour the theme does not have.
