## ✨ feat(manager): Agent Health design pass, and Agent Health on the dashboard (2026-12-19)

**Repo:** EDDI (`feat/manager-agent-health-polish`)

### What changed and why

The owner found the Agent Health screens "a bit weird at places", and the main
dashboard had no Agent Health presence at all. A live pass on the pre-release
image (MongoDB and PostgreSQL, agents in every status, a HEALTH alert rule
firing) turned up these, all fixed here:

- **Profile, Report links and Export were hidden from every real deployment.**
  `laterHealthPhasesAvailable()` offered them only while the mock API ran, from a
  time the backend did not serve them; it serves all three now (checked live:
  profile, presets, reports, CSV export answer on both databases). The flag is
  gone and the controls show for every backend.
- **Floating-point noise printed as a figure.** The Wilson bound of 0 of n comes
  back as `2.7755575615628914E-17`, which read "0.0%" beside every other "0%".
  Values within 1e-9 of zero now print as zero.
- **Apdex label without its name.** An agent with no timed turns gets the bare
  label "Apdex" from the backend, so its row read "Apdex" beside "Response time
  (Apdex, T = 4 s)". It now reads "Response time (Apdex)".
- **Repetition.** "Changes in this period" was listed under every section (five
  identical lists), and every measure of a young agent said "Not enough days with
  data for a trend". The changes are listed once under the status, as chips; a
  section with no drawable trend says so once.
- **Layout.** Section cards stretched to their neighbour's height (Business
  outcomes as a tall empty box); key-measure tiles on the overview were three
  columns at any width, which at ~820 px truncated every label to "Vom …" and
  wrapped the band badges onto two lines. Cards now keep their own height, tiles
  follow the content area (`@container/main`), badges stay on one line.
- **States.** The overview and the panel showed a failed load as a bare red line
  and an empty list as a bare sentence; they use `ErrorState` (with Retry) and
  `EmptyState` now, and loading skeletons shaped like the content.
- **Consistency.** The overview's period was a `<select>` and the panel's a
  segmented control; both use the new `PeriodToggle`. The overview header follows
  the page skeleton (title, subtitle). The status pills became status tiles with
  agent counts that also filter (a notice instead while no status is calculated,
  rather than four zeros); each row carries its status as a coloured start
  edge. The origins filter lost the browser's ▶ marker for a chevron.
- **Dialogs.** The five health dialogs (profile, report links, compare, sessions,
  outcome mapping) rendered their content flush against the dialog edges; they
  are padded now. Compare drew an empty table header under "v1 has no turns"
  when the backend answers `deltas: []`; it draws no table then.
- **Review follow-ups.** The overview's status tiles count an agent once even when pagination repeats it,
  the dashboard card says so when an alert query failed (the total is then a lower bound, not zero), and the
  compare dialog's loaded windows line carries a `data-testid` for the tests to wait on. The dashboard card no longer says "No agent needs attention" when the portfolio is capped (a next page or `agentsTruncated`): it says none of the agents assessed so far needs attention and that more were not assessed.
- **Dev proxy.** `npm run dev` did not proxy `/health` or `/alerts`, so the
  overview showed "Unexpected non-JSON response" in dev mode.

**Dashboard.** A new *Agent health* card (`AgentHealthCard`): agents per status
over the last 7 days (a lower bound "+" while the portfolio has more pages), up to
three agents that need a look (NEEDS_ATTENTION, then WATCH) linked to their
Health panel, and the open `HEALTH` alerts linked to the inbox filtered to them.
Loading, error, empty and "statuses not calculated" states (no count tiles then:
four zeros would read as "nothing wrong"). Shown to the roles
that may open `/manage/health`; the alert line only to those that may open
`/manage/alerts`. Only an administrator may list alerts without naming an agent (anyone
else gets 400 `AGENT_ID_REQUIRED`), so an administrator sees the count over every agent and
an editor the count over the agents the card lists, one request per agent. It reads the overview's own first-page query, so no extra
request when the overview is opened next. No backend change.

**Alerts.** `AlertSource` gains `HEALTH` (with `healthTriggers` /
`healthStatuses` on the condition type) and the inbox's source filter an *Agent
health* option, which the dashboard link uses. **The rule editor authors HEALTH
rules now.** A stored HEALTH rule used to open on the failed-turn editor: the
source select had no HEALTH option, the condition showed error-kind checkboxes,
Save was blocked for "no error kinds", and ticking one mixed `errorKinds` into
the condition, which the backend refuses. The editor offers "An agent's health
gets worse" with the three triggers and, for a status change, the statuses to
report (none chosen: both); saving an untouched rule sends its condition back
unchanged (checked live on MongoDB). The rule list labels it *Agent health*.

**Owner report logo.** The report page drew `/branding/logo` as a plain image:
the unbranded EDDI wordmark is a white glyph and vanished on the light page. It
uses the sidebar's `BrandWordmark` now (dark in light mode, white in dark mode;
a brand's own light and dark logos, or its name as text).

### Design decisions

- No new dependency and no new primitive: `Card`, `Badge`, `ErrorState`,
  `EmptyState`, `Skeleton` and the existing status colours (emerald, `warning`,
  `destructive`).
- The marker list is fed by the series call the first readable section already
  makes (same measures, same query), so moving it costs no request.

### Open

- Reasons, hints and measure labels are English texts from the backend, so a
  German or Arabic screen mixes languages in those lines.

**Files:** [`agent-health-card.tsx`](../../ui/manager/src/components/health/agent-health-card.tsx),
[`health-overview.tsx`](../../ui/manager/src/pages/health-overview.tsx),
[`agent-health-panel.tsx`](../../ui/manager/src/components/health/agent-health-panel.tsx),
[`section-card.tsx`](../../ui/manager/src/components/health/section-card.tsx),
[`format.ts`](../../ui/manager/src/components/health/format.ts),
[`health.ts`](../../ui/packages/app-kit/src/lib/api/health.ts),
[`agent-health.md`](../agent-health.md)
