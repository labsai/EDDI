## 🌐 fix(health): reasons and hints on the Agent Health page are translatable (2026-12-28)

**Repo:** EDDI (`fix/health-reason-translations`)

### What changed and why

The server built the reasons for an agent's status, and the hints under its
measures, as finished English sentences, so every other language showed English
on the Manager's Agent Health page. The API now sends a stable `code` and raw
`params` with each reason, and `hintMessages` (a list of `{code, params}`) with
each hint. The English `text` and `hint` are unchanged, so API, MCP and operator
consumers see what they saw. The Manager translates by code, formats numbers,
percentages, money and days for the locale, and shows the English for a code it
does not know. Codes are listed in [Agent Health](../agent-health.md#codes-for-translation).

### Decisions

- A hint is a list, not one code: it can join up to three sentences (why a value
  is withheld, the outcome evaluation still running, an override).
- Owner report links strip `hintMessages` together with `hint`, since an override
  note is a parameter too.
- Thresholds, bands and status decisions are untouched.

### Not translated

Check names ("Golden conversations"), change-marker labels, business measure
names, preset names, the public owner report page and stored alert texts.

**Files:** [`HealthMessageCode.java`](../../src/main/java/ai/labs/eddi/engine/health/report/HealthMessageCode.java), [`messages.ts`](../../ui/manager/src/components/health/messages.ts)
