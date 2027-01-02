# EDDI Manager — AI Agent Instructions

> **This directory is part of [labsai/EDDI](https://github.com/labsai/EDDI).** It was the separate `labsai/EDDI-Manager` repository until 2026-09-15; its full history was imported here (`git log -- ui/manager`). Issues and pull requests go to `labsai/EDDI`. The UI is built into the EDDI jar by Maven from the repository root — see the root `AGENTS.md` (Build & Test Commands).

> **This file is automatically loaded by AI coding assistants. Follow ALL rules below.** The [root `AGENTS.md`](../../AGENTS.md) applies here too — branching, push approval, commit attribution and the changelog rule are defined there once and not repeated below.

## 1. Project Context

**EDDI Manager** is the admin dashboard for the [EDDI](https://github.com/labsai/EDDI) conversational AI platform. It is a **React/TypeScript SPA** served from the EDDI backend at `/manage`.

### Ecosystem

The Manager, Workforce, the Chat UI and the backend are one repository, `labsai/EDDI`:

| Location | Tech | Purpose |
| --- | --- | --- |
| **repo root** | Java 25, Quarkus, MongoDB or PostgreSQL | Backend engine, REST API, lifecycle pipeline, integration tests (`src/test/java/**/*IT.java`) |
| **`ui/manager`** (this) | React 19, Vite, Tailwind | Admin dashboard — agents, workflows, extensions, chat |
| **[`ui/workforce`](../workforce/AGENTS.md)** | React 19, Vite, Tailwind | The end-user app (chats and agent teams), its own app beside this one |
| **`ui/chat`** | React, TypeScript | Standalone chat widget |
| **eddi-website** | Astro | Marketing site at eddi.technology |

### Tech Stack

| Layer | Technology |
| --- | --- |
| **Build** | Vite 8 |
| **UI** | React 19 + TypeScript 5 (strict) |
| **Styling** | Tailwind CSS v4 + CSS variables (black/gold); the tokens are `@eddi/ui/theme.css` |
| **State (server)** | TanStack Query v5 |
| **State (UI)** | Zustand for cross-component UI state (chat, debug events, drawers, command palette, onboarding, navigation guard — `src/hooks/`), `useState` / `useCallback` elsewhere |
| **Routing** | React Router v7 (`react-router-dom` 7.x, a data router — `createBrowserRouter` in `src/app-router.tsx`, rendered by `RouterProvider`) |
| **i18n** | react-i18next (11 locales: en, de, fr, es, ar, zh, th, ja, ko, pt, hi) |
| **Test (unit)** | Vitest + React Testing Library + MSW |
| **Test (e2e)** | Playwright |
| **Editor** | Monaco (@monaco-editor/react) |
| **DnD** | @dnd-kit (workflow pipeline builder) |

---

## 2. Workflow

### Before Starting Any Work

1. **Check state**: `git status`, `git log -5 --oneline`, `git branch --show-current`
2. **Recent context**: the top entries of the root [`docs/changelog.md`](../../docs/changelog.md) and anything pending in [`docs/changelog.d/`](../../docs/changelog.d/README.md) — that is where Manager work is recorded (root rule 8)
3. **Backend context**: the [root `AGENTS.md`](../../AGENTS.md) when touching API contracts
4. **[`HANDOFF.md`](HANDOFF.md)** is the Manager's running log from before the monorepo move — about 180 KB. **Do not read it end to end.** Search it for the screen or feature you are touching; its deep dives (the operator, secrets grants, the Workforce decisions) are worth finding when you need them

### During Work

- **Branch** per root rule 3 — never commit to `main`, branch from `origin/main`, name it `feat/…`/`fix/…` (never a tool-generated `claude/…` name).
- **Commit often** with conventional commits scoped to the area: `feat(manager): …`, `fix(manager): …`, or a feature scope such as `fix(operator): …`. Use `(ui)` only for a change that spans more than one UI.
- **Record the change** in a new `docs/changelog.d/YYYY-MM-DD-<slug>.md` fragment at the repository root (root rule 8), in the same commit as the work. Do not add entries to `HANDOFF.md` — every PR editing the same file is the merge conflict the fragments exist to avoid.

### Dependencies: one npm workspace, one lockfile

`ui/` is an **npm workspaces root** (`ui/package.json`): the Manager, Workforce, the Chat UI and the
shared packages under `ui/packages/` install from **one `ui/package-lock.json`** into
`ui/node_modules`. There is no `ui/manager/package-lock.json` any more.

- **Install at `ui/`**: `cd ui && npm ci`. Scripts still run from this directory
  (`npm run dev`, `test`, `build`, `lint`, ...), and `npx` finds the hoisted binaries.
- **Change a dependency from `ui/` with `-w manager`**: `npm install <pkg> -w manager`
  updates `package.json` here and the root lock.
  A version more than one app uses should stay the same in each `package.json`, so it is
  installed once (`lucide-react`, `react`, the lint and test toolchain).
- **`overrides` live in `ui/package.json`.** npm ignores them in a workspace's own
  `package.json`.

### ⚠️ Dependency changes on Windows break CI's `npm ci`

`@tailwindcss/oxide-wasm32-wasi` is an optional package that Windows skips, so npm
on Windows never resolves its children and **prunes them from
`ui/package-lock.json`** on any `npm install` / `npm uninstall`. The Linux CI runner
then fails before it runs anything:

```
npm error `npm ci` can only install packages when your package.json and
npm error package-lock.json are in sync.
npm error Missing: @emnapi/core@1.11.3 from lock file
```

Neither `npm install --package-lock-only` nor `--os=linux --cpu=x64` re-adds them.
After changing any dependency on Windows, check the lock at `ui/`:

```bash
npm run lockfile:check   # in ui/; CI's UI Manager Checks runs the same script
```

It (`ui/scripts/check-lockfile-platforms.mjs`) expects `@emnapi/core`,
`@emnapi/runtime`, `@emnapi/wasi-threads` and `@napi-rs/wasm-runtime` resolvable from
`node_modules/@tailwindcss/oxide-wasm32-wasi`, and every other locked dependency
resolvable too. If it fails, restore `ui/package-lock.json` from the last version CI
accepted rather than regenerating, or make the dependency change on Linux (WSL or a
`node:26` container with `ui/` copied in, then copy the lock back). Dependabot resolves
on Linux, so its lockfile PRs are not affected.

### Quality Gates

There is no pre-commit hook (the husky + lint-staged hook did not survive the move into the
EDDI monorepo). CI runs these on every PR into `main` that touches `ui/` (`ci.yml` runs on no other base
branch) — the first four in `UI Manager Checks`, the tests in three `UI Manager Unit (n/3)`
shards whose coverage `UI Manager Unit Tests` merges and grades. Run them yourself before
pushing:

```bash
npm run audit:prod   # no known-vulnerable production dependency
npm run lint         # ESLint over src/ and e2e/, --max-warnings 0
npm run i18n:check   # no locale/code drift (see i18n below)
npm run typecheck    # tsc -b — the full project, including tsconfig.e2e.json
npm run test         # Vitest (CI shards it and grades coverage on the merge)
```

`npm run build` (which includes `tsc -b`) should also pass. `UI Manager E2E (MSW)` runs the
Playwright suite against the mock backend.

> ⚠️ **`npx tsc --noEmit` checks nothing in this repo.** `tsconfig.json` is a
> solution file — `"files": []` plus project references (`tsconfig.app.json`,
> `tsconfig.node.json`, `tsconfig.e2e.json`, `tsconfig.design-sync.json`) — so `--noEmit` resolves zero input files and exits 0.
> Always use `npm run typecheck` (what CI runs). The old pre-commit hook ran the
> no-op form until it let a syntax error through to CI.

One gate is deliberately **not** in that list: mutation testing (Stryker). It asks the
question the others cannot — whether the suite would have *complained* — but a
full run is 20-odd minutes, and it is **not in CI**: the Stryker workflow did not survive
the move into labsai/EDDI, and porting it into the root `ci.yml` is a follow-up. So if you
change a file in its scope, run it locally and read its survivors — a survivor is a line
that was broken while every test still passed. See CONTRIBUTING.md.

The scope is `src/lib/operator/**`, `src/lib/api/updates.ts` and
`src/lib/hitl-tool-approvals.ts`. Two exclusions are argued in
`stryker.config.json`, each with the measurement behind it: `api-client.ts` (75
importers when measured, about 150 now, so each of its mutants replays most of the suite) and static mutants
— module-level constants, which cost a full runner restart each. A constant you
need guarded needs a unit test asserting its contents; this gate will not do it.
(Tests themselves are excluded too, for the obvious reason.)

### i18n — MANDATORY

> **⚠️ Every time you add or modify keys in `en.json`, you MUST propagate those changes to ALL 10 other locale files in the same commit.**

The project has **11 locales**: `en`, `de`, `fr`, `es`, `ar`, `zh`, `th`, `ja`, `ko`, `pt`, `hi`.

1. Every user-visible string goes through `t("namespace.key", "English fallback")`. Each editor has its own namespace: `llmEditor.*`, `apiCallsEditor.*`, `rulesEditor.*`, etc.
2. Add new keys to `src/i18n/locales/en.json` first
3. **Immediately** propagate translated versions to all other 10 locale files
4. Verify with `npm run i18n:check` — it fails on a key the code uses that `en.json` lacks, a key `en.json` has that a locale lacks, a leftover key in a locale, and a key called with two different English defaults. Plural categories and a translation-debt baseline are checked only by the full Vitest run, so run that too
5. Do NOT leave this as a follow-up step — it must be done in the **same commit**

> An inline fallback (`t("key", "Fallback")`) keeps the UI readable while you
> work, but it is **not** a translation: it renders the same English in all
> eleven locales and looks identical to a real translation when you read the
> code. 349 keys accumulated that way before the gate existed — the whole
> Workforce namespace and the Analytics screen shipped in English everywhere.

---

## 3. Architecture & Patterns

### Where things live

```
src/
├── app.tsx                   # Routes (pages load through lazyPage — Key Patterns 5)
├── components/
│   ├── ui/                   # Low-level primitives (badge, dialog, …); Button is @eddi/ui's
│   ├── shared/               # App-level shared components (empty/error state, pickers, …)
│   ├── layout/               # AppLayout, Sidebar, TopBar, AppToaster (ThemeProvider is @eddi/ui's)
│   ├── editors/              # Extension editors + shared editor chrome
│   │   ├── config-editor-layout.tsx   # Tabs (Form|JSON), version picker, save
│   │   └── editor-registry.tsx        # EDITOR_MAP (single source of truth)
│   ├── studio/               # Agent Studio workspace
│   ├── operator/             # Platform Operator (activation, chat, status)
│   └── …                     # one directory per feature area — agents, hitl, secrets,
│                             # connections, groups, workflows, …
├── hooks/                    # TanStack Query hooks, one file per domain
├── lib/
│   ├── api/                  # API modules only the Manager calls (backup.ts, cluster
│   │                         # ops, …); the shared ones are @eddi/app-kit's
│   ├── operator/             # Operator tool allow-list + system prompt
│   └── …
├── i18n/                     # config.ts (setupAppI18n from @eddi/app-kit) + locales/ (11 files)
├── pages/                    # Route pages
└── test/
    └── setup.ts              # The Manager's Vitest setup (its i18n); the shared setup,
                              # test-utils and the MSW mock API are @eddi/app-kit's
```

Tests sit next to what they test, in `__tests__/` directories throughout `src/`. List
`src/components/` rather than trusting any enumeration here — it grows with every feature.

**Workforce is not here.** It is its own app, [`ui/workforce`](../workforce/AGENTS.md), with
its own shell, router and bundle (phase 5 of the frontend unification plan). What the two
apps share — the API client and its hooks (`lib/api-client.ts`, `lib/api/*`, `hooks/*`),
the Keycloak session, the UI primitives (`components/ui/*`), the group, chat and editor
components Workforce also renders, the base stylesheet and the mock API — lives in
[`@eddi/app-kit`](../packages/app-kit/README.md) and is imported as
`@eddi/app-kit/<path>` (the same paths it had under `src/`). Two rules hold it together:

- **The Manager never imports Workforce code** — ESLint (`appBoundary`) and
  `src/__tests__/app-boundary.test.ts` fail on it. Code both need moves to a package.
- **A link to Workforce is a page load.** `<Link to="/workforce/…">` matches nothing in this
  router; use `AppLink`, `AppNavigate` or `useAppNavigate` from `@eddi/app-kit`, which use the
  router within the app and a full navigation across. `src/__tests__/route-integrity.test.ts`
  fails on a router link into the other app. Theme (`eddi-theme`), language (`i18nextLng`),
  pins and the Keycloak session carry over through same-origin storage.

### Shared packages: `@eddi/core`, `@eddi/ui`, `@eddi/conversation`, `@eddi/app-kit`

The fourth, [`@eddi/app-kit`](../packages/app-kit/README.md), is the layer above the other three that this app shares with Workforce (see "Workforce is not here" above). It may use the router, call the backend and read `window.__EDDI_*__`; it never imports an app, and the three packages below it never import it.

Two packages under [`ui/packages`](../packages/README.md) are compiled into this app as source. `@eddi/core` is the conversation contract (below, API Communication). `@eddi/ui` holds the design tokens (`index.css` imports `@eddi/ui/theme.css`), `ThemeProvider` / `useTheme`, the i18next setup and per-locale fonts, `Button`, `Badge`, `ThemedToaster` and the small display helpers (`cn`, `hashColor`, `getInitials`, `formatUsd`, `formatDuration`; `@eddi/app-kit/lib/utils` re-exports them) — import them from `@eddi/ui`. A change to a token or to `Button` reaches the Chat UI too once it uses them; it stays a pure move unless the change is meant to be visual. Tailwind scans the package (`@source` in `theme.css`), so its classes are generated. `npm run i18n:check` scans `ui/packages/*/src` with this app's locale files, and counts every `i18n/locales` directory of a package (`src/i18n/locales`, and `@eddi/conversation`'s `src/team/i18n/locales`) as this app's.

A third, [`@eddi/conversation`](../packages/conversation/README.md), holds the agent kind of conversation: the `AgentConversation` controller, the shared components and **the one markdown renderer** (`MarkdownContent`). `components/chat/chat-message.tsx` renders replies through it (`ConversationMarkdown` from `@eddi/conversation/i18next`, which also hands the shared components this app's `t`); its `conversation.*` strings are merged into this app's bundles in `i18n/config.ts` (`withConversationLocales`) and live in the package, in all eleven locales. Every markdown surface uses `ConversationMarkdown` (options pass through: `escapeRawHtml` for third-party text such as release notes); a test in the package (`markdown/one-renderer.test.ts`) fails on any other `react-markdown` import in the UIs. **`ChatPanel` runs on the controller**: `use-chat.ts` builds `chatConversation` with the package's host hooks (README → Host hooks) — the controller reads and writes `useChatStore` through `chatConversationStore`, follows its `conversationEpoch`, and leaves the Manager's copy (toasts, error bubbles, the pause banner) to `presentChatFailure` and the debug drawer to `recordDebugEvent`. A turn rule (how a turn is sent, refused, streamed, reconciled) is fixed in `agent-conversation.ts`, not here; what stays Manager code is start, load/resume with its secret masking, following an executing turn, undo/redo/rerun and end. The Workforce member thread (`workforce-thread.tsx`) runs an `AgentConversation` of its own per advisor (internal store; its error banner, Retry and pause notice through `presentFailure` / `onTurnSnapshot`). The Operator still runs its own loop (`use-operator-chat.ts`): moving it onto the controller is the remaining step of phase 6, and until then nothing under `lib/operator` or in the approval UI changes.

**Group discussions are the package's team kind** (`@eddi/conversation/team`). The turn rules of a live discussion — start, approve-and-resume, continue, Stop, the reducer every SSE event goes through — are the `GroupDiscussion` controller (`controller/group-discussion.ts`); `@eddi/app-kit`'s `use-group-discussion-stream.ts` binds it to this app's client and keeps every group's state in `useGroupStreamStore`, so the hook's API is unchanged. A stream fix goes into the controller with a case in `group-discussion.test.ts`. The team components — `TaskBoard`, `DecisionRecordCard`, `StructuredTurnCard`, `HumanTurnBanner`, `DiscussionInsights`, the overview (`PhaseRail`, `MemberRoster`, …) and the entry readers (`group-utils`, `group-entry-body`, `group-payloads`) — are imported from `@eddi/conversation/team`, router-free; their strings are nested `groups.*` keys in the package's `team/i18n/locales`, in all eleven locales. The discussion contract (`TranscriptEntry`, `GroupConversation`, the SSE events) is `@eddi/core/groups`, re-exported by `@eddi/app-kit/lib/api/groups`. This app's own group transcript (`components/groups/discussion-transcript.tsx`, with the approval card and editor tools) has not moved onto the shared one yet.

### `ChatPanel` in both apps

`ChatPanel` (`@eddi/app-kit/components/chat/chat-panel`) is the Manager's chat and Workforce's.
**`urlSync`** (Workforce only) keeps `?agentId=…&conversationId=…` in the address bar so a
reload or a second tab returns to the conversation (T1.15); without it the Manager's chat
clears the parameters once read, as before. **`conversationControls`** (B4) are read from the
profile by `useAgentReviewProfile` and honoured in both apps: undo, redo, attachments, ratings
and quick replies disappear when the agent switched them off, and `streaming: false` sends
without streaming (`agentStreaming` in the chat store). Raw HTML in a reply is rendered
(sanitised) only for an agent whose `conversationControls.rawHtml` is true (`ChatPanel` passes it
to `ChatMessage`) and shown as text otherwise, the default; the shared `MarkdownContent` defaults
`enableRawHtml` to off. Workforce's sidebar, Home and its use of the chat are described in
[`ui/workforce/AGENTS.md`](../workforce/AGENTS.md).

Phase 7 (Tier 1) added, in both apps: **Stop** in place of Send while a turn runs, and **Esc**
(`chatConversation.stop()`; the controller re-reads afterwards and writes a notice when the turn
ran on — `chat-notice`); a **Reconnecting** line while a dropped stream's turn is followed
(`reconnecting` in the chat store); **Edit** on the last message (undo, then its text back in the
composer; **↑** in an empty composer) and **Regenerate** on the last reply (rerun), only when
`conversationControls` allow undo (and redo); the **`ReplyAnnouncer`** (the transcript `log`
is `aria-live="off"`; completed replies are announced once); attachment chips with per-file
progress (files from 256 KB, XMLHttpRequest) and **Try again**; `ChatMessage` gained an
`actions` slot and renders `kind: "notice"` as a system line.

**Tool cards and the tool notice (T1.9, T1.6).** `chatConversation` feeds the stream's
`tool_result` events (`@eddi/core/tool-events`) into **`chatToolActivity`**, a
`ToolActivityLog` from `@eddi/conversation/tool-activity` keyed by conversation and step
(`beginTurn` in `onTurnStarting`, `clearStep` after a rerun, which has no stream). `ChatPanel`
draws `ToolActivityCards` under each turn's question (collapsed; the summary is a text child,
never markdown) and, by default, a `ToolTurnNotice` beside Edit and Regenerate of a turn that ran
tools, tied to the button with `aria-describedby`; **`renderTurnNotice`** overrides it. Live only:
the stored trace is not redacted for clients, so nothing is restored from a snapshot.

**Turn notes, @mention and markers (T2.7, T2.2).** `chatConversation` also feeds
`cascade_escalation` and `llm_retry` into **`chatTurnNotes`** (a `TurnNotesLog`), and `ChatPanel`
draws `TurnNotes` under each turn's last message; `ChatMessage`'s guardrail lines use
`GuardrailNote` (plain words, the guardrail's type in brackets). `ChatPanel` takes two optional
props the Manager does not pass: **`mention`** (the composer becomes a combobox over the host's
candidates; a hand-off calls `onHandOff` instead of sending — the logic is
`lib/chat-mention.ts`) and **`transcriptMarkers`** (host lines after a step's last message).
Workforce sets both.

### Key Patterns

#### 1. Editor Registry (Single Source of Truth)

All extension editors are registered in `src/components/editors/editor-registry.tsx`:

```tsx
export const EDITOR_MAP: Record<string, EditorRenderFn> = {
  rules:    (p, o, r) => <RulesEditor data={p} onChange={o} readOnly={r} />,
  llm:      (p, o, r) => <LlmEditor data={p} onChange={o} readOnly={r} />,
  apicalls: (p, o, r) => <ApiCallsEditor data={p} onChange={o} readOnly={r} />,
  // ... output, propertysetter, dictionary, mcpcalls, rag, snippets, parser, testsuite
};
```

**To add a new editor**: create the component → add to `EDITOR_MAP` → add MSW handler → add i18n keys → add test file.

#### 2. Resource Type Config

The resource types are defined in `src/lib/api/resources.ts` as `RESOURCE_TYPES` (the table lists the main ones; `testsuite` / `testsuitestore` / `testsuites` is the agent-test store):

| Slug | Store | Plural |
| --- | --- | --- |
| `rules` | `rulestore` | `rulesets` |
| `apicalls` | `apicallstore` | `apicalls` |
| `output` | `outputstore` | `outputsets` |
| `dictionary` | `dictionarystore` | `dictionaries` |
| `llm` | `llmstore` | `llms` |
| `propertysetter` | `propertysetterstore` | `propertysetters` |
| `mcpcalls` | `mcpcallsstore` | `mcpcalls` |
| `rag` | `ragstore` | `rags` |
| `snippets` | `snippetstore` | `snippets` |
| `parser` | `parserstore` | `parsers` |

> **⚠️ Parser vs Dictionary — separate stores!**
>
> | Store | Path | Extension | Purpose |
> | --- | --- | --- | --- |
> | **DictionaryStore** | `dictionarystore/dictionaries` | `ai.labs.dictionary` | Word→expression mappings, phrases, regex |
> | **ParserStore** | `parserstore/parsers` | `ai.labs.parser` | Parser pipeline config that *references* dicts |
>
> - Workflows reference a **parser** → parsers reference **dictionaries**
> - The Manager's `dictionary` slug maps to `dictionarystore` (what users edit)
> - `parserstore` **does** map to the `parser` slug (`STORE_TO_SLUG` in `src/lib/workflow-step-links.ts`, which `pipeline-builder.tsx` uses), and `parser` is registered in `EDITOR_MAP`. A parser step with an embedded config is edited inline; one with a `config.uri` is edited as an ordinary resource

#### 3. MSW Mock Handlers

- All handlers are in `ui/packages/app-kit/src/test/mocks/handlers.ts` (`@eddi/app-kit/test/mocks/handlers`): the Manager and Workforce run against the same mock API, in Vitest and under `npm run dev`. The OpenAPI contract test that grades them stays here (`src/test/mocks/__tests__/openapi-contract.test.ts`, with `openapi-operations.json`)
- Specific GET handlers go **before** the generic `createResourceHandlers` block
- Include realistic mock data matching the backend Java model — a fixture written to match the page rather than the server hides the very bugs the test exists for

#### 4. Platform Operator

An opt-in, admin-activated agent that inspects this EDDI deployment and explains
what it finds. Off by default. Worth knowing before touching it:

- **It is a real EDDI agent**, provisioned through `setup-api` from EDDI's own
  OpenAPI spec. It shows up in the Agents list with an "Operator" badge; editing
  or deleting it there breaks the operator screen.
- **Its capability boundary is the allow-list** in `src/lib/operator/tool-scopes.ts`
  — an allow-list, never a deny-list, because a deny-list silently grants any
  endpoint the backend adds later. Read the constant rather than any count
  quoted here, and read its doc comment before adding to it: what is excluded
  (every `DELETE`, and the full agent and group document PUTs, each because that
  document carries an approval gate of its own) is as deliberate as what is
  included. `llmstore` writes ARE granted — that document can carry a gate
  (`Task.toolApprovals`, which replaces the agent's under
  `eddi.hitl.tool.task-approvals.mode=replace`), so the grant is valid only
  alongside `gate-guard.ts`, which refuses any llmstore write carrying that
  field. Do not separate the two. `gate-guard.ts` and `self-guard.ts` run in the
  Manager's approval UI only — defence in depth: a pause approved over REST, MCP
  or a Slack approval channel never reaches them, and the server's own check of
  the approved call is the enforcement on those paths.
  **Edits go through `PATCH`, not `PUT`.** LLM, apicall and mcpcall documents hold
  `${vault:…}` references, and a full `PUT` of a document the model read back is
  refused by the backend's `ConfigReferenceGuard` — correctly, and an echo that
  got past it would be resolved to the plaintext key before it was stored. So
  `PATCH /{store}/{id}` (RFC 6902, `application/json-patch+json`) is granted for
  those three stores (`PATCHABLE_EXTENSION_STORES`), the prompt tells the operator
  to send only what changes, and `gate-guard.ts` reads patch operations: a path
  or value naming `toolApprovals` is refused, and so are `copy` and `move` (they
  can carry a stored override or reference somewhere new). The approval card
  lists a patch operation by operation (`request-preview.tsx`). `PUT` stays
  granted for documents without references. Never loosen the guard's `PATCH`
  rules without reading its "Patches" section; a new patchable store needs the
  same three things: the endpoint in `tool-scopes.ts`, a backend `PATCH`, and a
  line in `openapi-operations.json`.
  `read_write` is the DEFAULT scope and freely selectable on first activation
  (read-only is the explicit opt-down); the safety lives in activation itself:
  the gate is read back from the just-provisioned document
  (`verifyGateInstalled`), and granting `read_write` runs a write canary
  (`write-canary.ts`) that provokes a real gated write and rolls the whole
  activation back on anything but a clean pause.
  **Backend floor: operator activation requires EDDI 6.2.0+** — the allow-list
  includes `GET /administration/docs{,/{name}}` (`@since 6.2.0`), and
  `findMissingEndpoints` refuses activation when the spec lacks an entry.
  **A path in the spec is not a usable tool.** The generator
  (`McpApiToolBuilder`) maps only `application/json`, `application/json-patch+json` and `text/plain`
  request bodies; an operation that *requires* any other body, or a required header
  parameter, is skipped and reported (`resources.unusableEndpoints` on the
  `setup-api` response). `findUnusableEndpoints` runs the same test against the
  fetched spec before anything is created, and activation also rolls back on the
  backend's report, so an allow-listed endpoint can never ship as a tool that
  can only fail after the admin approved it (`updateResourceUri`'s `text/plain`
  body was exactly that). **Before adding an endpoint to the allow-list, check
  its body media type**; the two lists (`SUPPORTED_BODY_MEDIA_TYPES` in
  `operator.ts`, `isSupportedBodyType` in the builder) must stay in step. An
  older backend that does not report the field is covered by the pre-flight.
- **Multi-step changes cost two approvals, not one per step.** Two levers, both
  stated to the operator by `buildBatchingSection` in `system-prompt.ts` (a
  clearly delimited block — keep it that way): (1) it lists the WHOLE plan before
  the first gated call — after a look/check/verify request the plan is a
  *proposal* and it waits for agreement (the "check/look/verify is read-only"
  rule); for a change asked for outright it states the plan and makes the first
  call in the same turn, because the approval pause is the confirmation — then
  issues independent writes as **parallel tool calls in one turn** — the backend
  gate classifies a whole model message as one batch and pauses it once
  (`docs/hitl.md` → "Batching"), and `approval-banner.tsx` already decides it call
  by call (`requireExplicitPerCall`); (2) it lands an edit with ONE
  `POST /agentstore/agents/{id}/cascade` (`cascadeAgentChanges`) instead of
  separate workflow-repoint, agent-repoint and deploy calls. A call whose
  arguments need an earlier call's *result* (a version number) cannot be batched
  with it — approval binds to the exact resolved request ("request pinning"). The
  cascade is in `WRITE_ENDPOINTS` because its body is URI pairs only, so it cannot
  carry `hitlConfig`; aimed at the operator's own agent it is the same
  self-ungating hinge as `updateResourceUri`, and `self-guard.ts` covers it for
  the same reason (the agent id is a path segment). `cascade-preview.ts` /
  `cascade-summary.tsx` render a gated cascade as `llm <id> v1 → v2` plus
  "will redeploy to <env>"; the raw body stays below it. Knowledge-base binding:
  batch 1 = the LLM config edit as a credential-safe PATCH plus the workflow write that
  adds the RAG step as `PUT /workflowstore/workflows/{id}` (the workflow store has no
  PATCH and a workflow holds no credential references), issued in parallel; batch 2 = one
  cascade carrying both new versions plus the redeploy. The batching block names no write
  method; it defers to the editing rules, so it stays right whichever method they teach.
- **The prompt has a cost budget, not just a size cap.** It is resent on every
  round of the tool loop next to ~100 generated tool definitions, so every
  paragraph is paid for many times per turn. `operator-prompt-size.test.ts`
  holds it to `COST_BUDGET_CHARS`, well below the setup-api cap. What goes in
  the prompt: what the operator cannot or must not do and where to send the
  admin, the symptoms it should recognise with their usual cause, and which docs
  page to read. What goes on a docs page with a one-line pointer: field lists,
  limits, defaults, metrics and mechanism. Point at a **small dedicated page**
  (the operator reads a page whole, and `langchain`, `hitl`, `security`, `rag`
  and `group-conversations` are 100–260 KB); if none exists, write one. Raise
  the budget only on purpose, with the reason in the commit. Activation also
  asks setup-api for `promptCaching` (applied on `anthropic`; the OpenAI family
  caches by itself).
- **The prompt text is not in the first load.** Only the lazily loaded operator page
  may import `system-prompt.ts`, `prompt-lineage.ts` or `operator-instructions.ts`
  statically; what the drawer and the shared hooks reach uses `await import()`.
  `operator-prompt-on-demand.test.ts` names the import chain that breaks this.
- **Config is one atomic JSON blob** in the `platform.operator` global variable.
  Activation writes several values that must land together and the variable
  store has no transaction.
- **`apiBaseUrl` is the address EDDI can reach ITSELF at, never this browser's
  origin.** The generated tools call it from inside the server. It is resolved by
  `resolveOperatorApiBaseUrl`: an explicit value on the config first, then EDDI's
  own `GET /administration/operator/self-url` (`eddi.self.base-url`, else loopback
  on `quarkus.http.port`), and only on a backend that 404s that endpoint the
  browser's origin — with a `console.warn`. A backend that *answers*
  `source: "unresolved"` (random port, no override) is not a 404: the Manager
  throws and asks for the base URL explicitly rather than falling back to the
  browser's origin. `provisionOperator` throws on a blank
  one rather than guessing. The two coincide on a single-host deployment with
  nothing in between, which is exactly why `window.location.origin` survived to
  production: on a tunnelled staging instance it provisioned all 22 resources with
  an address meaningless inside the container, and the operator reported itself
  deployed and gate-verified while every tool call failed on connect. Do not
  reintroduce a fallback that cannot be seen.
- **Reconfigure REPLACES the agent.** `setup-api` only creates, so a reconfigure
  gets a new agent id and the predecessor must be retired — with
  `endAllActiveConversations`, because the admin's own operator chat is almost
  always open and the backend answers 409 otherwise. A failed retirement is
  reported through `ActivationOutcome.supersededWarning`, never swallowed: two
  `READY` operators with nothing on screen saying which one the UI addresses once
  sent an engineer to repair the abandoned one.
- **What activation provisions is a snapshot — upgrades are how it moves.**
  The prompt, allow-list and gate are baked into the agent at activation and
  never change by themselves. The provisioning revision is `baseRevision` in
  `src/lib/operator/operator-revision.json` plus the number of notes in
  `src/lib/operator/revisions/`; activation stamps it (plus the granted endpoints,
  whether the instructions were the untouched default, and the model-server
  address) into the config, and `assessOperatorUpgrade` compares. An older
  operator gets an Upgrade banner on the operator page, a hint in the drawer and
  on the dashboard, a browser-console warning, and a backend startup WARN
  (`OperatorRevisionCheck`, which Maven feeds the same JSON and the note list). The
  upgrade is a Reconfigure with every setting carried over — a replacement, not
  an in-place edit — and keeps edited instructions unless the admin picks the
  new default. **Changing the prompt, the allow-list or the gate means adding a
  revision note** — one new file in `src/lib/operator/revisions/` (its README has
  the format); never edit `operator-revision.json`. CI's `Operator revision note`
  step (`scripts/check-operator-revision.mjs`) renders the provisioning source at the
  PR's base and head and fails when it changed without a note, so concurrent
  operator PRs no longer conflict on a shared number. The same check runs on every
  merge-queue entry and every push to `main` over the range that landed
  (`--integrated`). It asks only that provisioning changing somewhere in the range comes
  with a note somewhere in the range, so it catches a change that reaches `main` with
  no note at all, not an unnoted change next to a separately noted one (the PR check
  covers that). A release tag runs it again from the previous published release tag, so an RC
  followed by a later release without a note of its own fails the release build. A changed default prompt also adds its own lines, as one file in
  `src/lib/operator/prompt-lineage/` **named after that change's revision note**
  (`UPDATE_OPERATOR_LINEAGE=<note name> npx vitest run …`, which rewrites the file
  rather than appending): the name is the fragment's provenance, the test and the
  check require it, and on a PR the check also rejects a line that is in no default
  the PR leaves, so abandoned wording cannot stay on the list. `prompt-lineage.test.ts`
  fails until the fragment exists and prints the command. A wrong entry of a merged
  fragment is withdrawn by a newer fragment's `# retracts: <hash> …` header, never by
  editing the old one.
  **The prompt is a Qute template on the server**, and most of it is documentation
  that looks like expressions (`metric_total{reason}`, `/agents/{agentId}`,
  `{input}`). `buildOperatorSystemPrompt` escapes every brace (`qute-literal.ts`),
  so write the text naturally and do not reword or hand-wrap braces; the only live
  syntax is the per-turn context: the block in `context-block.ts`, matched as that exact text, and the exact `{context.<key>}` / `{#if context.<key>}…{/if}` expressions any shipped block read, kept wherever a customized body has them (an allow-list in `qute-literal.ts`; add a key there when the block gains one). `qute-literal.test.ts` fails on anything
  else, and its rule is held to the real engine by the Java
  `OperatorPromptQuteCorpusTest` through `qute-literal-corpus.json`. Add a case
  there before changing the rule.
- **`authMode: "caller-identity"`** makes tool calls run as the signed-in user
  via the backend's `${caller:token}` resolver (EDDI 6.2.0+). `"none"` is
  blocked at activation when OIDC is on, because every tool call would 401.
- **An operator without the marker is not trusted, but one from before the marker may
  be upgraded.** `operator-trust.ts` needs the descriptor marker and a verified gate
  before the page chats with, redeploys or deletes the registered agent. Operators
  from EDDI 6.5 and earlier never got the marker; `isPreMarkerOperator`
  (`operator-discovery.ts`) recognises them and the page then offers the upgrade
  and nothing else. Do not widen it: `platform.operator` can name any agent, and
  its own `apiBaseUrl` must not vouch for the agent it names.
- **An agent on the "unregistered" list is not trusted either.** The marker is text an
  editor can write, so adopting goes through a dialog that lists every value it would
  store (`reviewOperatorAdoption` / `adoptOperatorAgent` in `operator-discovery.ts`),
  and with sign-in on an agent whose `callerTokenAuthor` mark is `false` cannot be
  adopted. Settings that came from an agent carry `adopted: true`; the form then does
  not preselect caller-identity. Wherever the operator's settings are shown or carried
  over, show the model endpoint (`OperatorSettingsList`).
- **Activation runs a canary** — one probe read counting tool calls — because a
  READY deployment badge says nothing about whether the tools can authenticate.
- **Activation is tested against a real backend, not MSW.** Every unit and
  component test of the operator runs on mocks, which is how 6.7.0 shipped with
  `setup-api` refusing the real prompt. `e2e/operator/` (CI: `Operator Activation
  E2E`, part of `E2E Gate`) activates it through the shipped bundle against the
  image under test with `llm-stub.mjs` as the model. A change to activation, the
  canaries, the tool generator or a tool's argument shape can break the stub's
  assumptions too: it calls `readAgentDescriptors` for "list the agents" and the
  tool the write canary names, filling arguments from the tool's own schema.
  Three more tiers use the same stub. `operator-upgrade` (`*.upgrade.spec.ts`, same
  CI job) activates the operator on the **previous release's** image through that
  release's own Manager, swaps in the image under test on the same MongoDB volume
  and upgrades it; the release it starts from is pinned in
  `e2e/operator/previous-release.json` and bumped after each GA release
  (`docs/release-versioning.md`). It repeats that once from each release in
  `older-releases.json`, which is fixed: each stands for a kind of operator still
  deployed (no marker, trimmed instructions). `operator-oidc-upgrade`
  (`*.oidc-upgrade.spec.ts`, `Auth E2E (Keycloak)`) is the same upgrade
  with login on. `operator-oidc` (`*.oidc.spec.ts`, in the `Auth E2E (Keycloak)`
  job) activates it with `caller-identity` under Keycloak
  and checks the admin-action audit records an approved write under the signed-in
  user. The stub reads a tool result from inside the engine's
  `[tool result — …]` envelope; reading the raw text once let every refused call
  pass as `OPERATOR_E2E_TOOL_OK`.

#### 4b. Router, navigation guard and route labels

- **The app runs under a data router.** `src/main.tsx` renders
  `RouterProvider` with `createAppRouter()` (`src/app-router.tsx`): one catch-all
  route whose element is the provider stack plus `<App />`, which still declares
  the real table with `<Routes>`. It is a data router because only that kind has
  `useBlocker`.
- **`useUnsavedChangesGuard(isDirty)` blocks in-app navigation**, not just
  `beforeunload`: a path change while dirty is parked and `NavigationGuardDialog`
  (mounted once in `app.tsx`) asks Stay / Discard. A page only calls the hook. A
  programmatic `navigate()` whose edits are already resolved (after a delete, or
  after a discard the page confirmed in its own dialog) must call
  `allowNextNavigation()` right before it, or the user is asked twice. Isolated
  component tests that mount a bare `MemoryRouter` have no data router, so the
  blocker half is simply absent there; test it with `createMemoryRouter` +
  `RouterProvider` (see `use-unsaved-changes-guard.router.test.tsx`).
- **Route labels live in one place**, `src/lib/route-registry.ts`: the sidebar
  sections, the command palette's page list, the breadcrumb and the document title
  all read it. Add a page there once; do not add a fourth label table.
- **Errors are caught twice.** `SuspendedOutlet` (inside both layouts) has its own
  `ErrorBoundary` keyed on the location, so a crashing page keeps the sidebar and
  top bar and any navigation recovers; the one in `app.tsx` is for routes outside a
  layout.

#### 5. Route-level code splitting

Route pages in `app.tsx` load through `lazyPage()` (`@eddi/app-kit/lib/lazy-page`) —
with three deliberate exceptions that stay eager: the layout, the landing
page (where `/` redirects, so it is on the critical path) and the command palette
(it binds a global hotkey and must exist before the user presses it).
Consequences worth knowing:

- **Add a route → use `lazyPage`.** A static page import puts that page back in
  the entry chunk, which is how it reached 8.5 MB before the split.
- **Monaco is not in the entry chunk.** It is imported by
  `lib/monaco-setup.ts` in @eddi/app-kit, which the four editor components import for
  its side effect. That file must stay a side-effect import — `@monaco-editor/react`
  falls back to the jsDelivr CDN if `loader.config()` has not run before `<Editor>`
  mounts, and tests mock it out via `vi.mock("@eddi/app-kit/lib/monaco-setup")` in
  the shared setup (`ui/packages/app-kit/src/test/setup-common.ts`).
- **The mock API is not in the production bundle.** `main.tsx` passes `startApp`
  its loader as `import.meta.env.DEV ? () => import(…) : undefined`; written as a
  plain arrow, the bundler keeps the dynamic import and ships ~600 KB of mock data
  as an unloaded chunk.
- **Locales are code-split too.** Only `en.json` is bundled (it is `fallbackLng`,
  so it must resolve synchronously); the other ten load through the lazy backend
  `setupI18n` installs (`@eddi/ui`, [`ui/packages/ui`](../packages/ui/README.md)),
  from `LOCALE_LOADERS` in `src/i18n/config.ts`. Add a locale by adding it to
  `SUPPORTED_LANGUAGES` in `@eddi/ui` **and** to every loader map (this one,
  Workforce's, @eddi/app-kit's `i18n/app-i18n.ts` and the Chat UI's
  `src/i18n/index.ts`) — the types make a missed entry a compile error.
  Script fonts load per locale through `installLocaleFonts` (`@eddi/ui/fonts`). `startApp` (from `main.tsx`) awaits `i18nReady` before the first render so a
  non-English user never sees a flash of English, and `i18n.changeLanguage()` is
  now genuinely async: await it, and handle rejection (a chunk can 404 across a
  deploy).

Chunks are content-hashed, and the Maven build copies a fresh `dist/` into the jar on every
`./mvnw clean package`, so a stale hashed asset cannot ship; `lazyPage` reloads once if a chunk 404s
(a tab held open across a deploy).

#### 6. Tests

- Vitest + RTL in `__tests__/` directories beside the code — page tests in `src/pages/__tests__/` (naming: `resource-detail-{type}.test.tsx`), component and lib tests beside their sources
- Render pages through `renderPage(path, element, routePattern?, client?)` from `@eddi/app-kit/test/test-utils` (`MemoryRouter` + `QueryClient` + `ThemeProvider`; `renderAs(roles, path, routes)` for a role-aware screen). Some older files still define a local `renderPage` of their own — don't copy that pattern into new files
- **Assert on `data-testid` attributes**, never on translated copy — every row, button, input and state a test checks gets one
- E2E tests via Playwright in `e2e/`, including `rtl.spec.ts` and `theme.spec.ts`

### API Communication

- Base URL: `window.location.origin` (never hardcode)
- Vite proxy forwards all store paths to EDDI backend in dev mode
- **Default to `src/lib/api-client.ts`** (`ApiClient` class) for API calls — it injects the Keycloak auth token automatically
- **The agent conversation protocol lives in `@eddi/core`** ([`ui/packages/core`](../packages/core/README.md), shared with the Chat UI): the SSE frame parser and reader (agent and group streams), the conversation endpoints, HITL status, attachment context, rating steps, the stream payload helpers (`UNCONSUMED_STREAM_ERROR_CODES`, `parseErrorEvent`) and the contract list, each rule with its test. `lib/api/chat.ts` is the Manager's binding of it: it keeps the signatures and message types the hooks are written against, and builds its `HttpClient` on `api.authorizedFetch` with `apiErrorFromResponse`, so a conversation call refreshes the token, retries a 401 once and fails with an `ApiClientError` like any `api.post`. The group reader in `groups.ts` is `readSseStream`. A contract change goes into the package with a test there; what the Manager *says* about it stays here
- Some call sites use raw `fetch` because they need something `ApiClient` does not do: SSE streams (`bearer-event-source.ts`; the conversation stream goes through `api.authorizedFetch`, above), binary bodies and blob downloads (`backup.ts`, `attachments.ts`), and `text/plain` payloads (`rag-editor.tsx`). **Every raw `fetch` must spread `api.getAuthHeader()` itself** — forgetting it is a 401 that only appears once OIDC is switched on
- `updates.ts` holds the only raw `fetch` that must **not** carry the auth header: it calls `api.github.com` for the latest EDDI release, and attaching this deployment's Keycloak token would hand it to a third party. It is also the only call that is not same-origin, so `ApiClient` could not express it anyway. **`api.github.com` is the only host the Manager contacts off-origin on its own initiative, and it stays that way** — the Docker image shown beside the release is *derived* from the release version, never looked up, because EDDI's CI pushes the image before it cuts the release. Do not add a relay (shields.io or similar) to "verify" the tag: every first-party Docker endpoint is CORS-blocked from a browser, so anything that appears to work is a third party in the path. A test in `update-check-card.test.tsx` fails if a second host appears **for the update card** — note that it guards those two components, not the whole app. The one other off-origin request is `agent-wizard.tsx`'s OpenAPI-spec fetch, which goes to a URL the *user* types; it is hardened the same way (`credentials: "omit"`, `referrerPolicy: "no-referrer"`, an http/https check, a timeout and a size cap) precisely because it leaves the origin
- **In `@eddi/app-kit` there is no bare `fetch`.** Attachments, secrets, ratings, branding and the group streams go through `api.authorizedFetch` (token renewed before the request, one retry with a fresh token after a 401, then the "session expired" state): a bare `fetch` with `api.getAuthHeader()` sent a stale token after an idle tab and the user's action failed with a raw 401. `src/__tests__/app-kit-raw-fetch.test.ts` fails on a new `fetch(` there outside an allow-list in `@eddi/app-kit/test/no-raw-fetch` (the client, the reconnecting `BearerEventSource`, the boot probe); an XMLHttpRequest upload calls `api.ensureFreshToken()` first. Error handling for the vault runs through one `throwVaultError` helper raising a `SecretsError`
- `lib/owner-report.ts` holds the other raw `fetch` that must **not** carry the auth header: the Agent Health owner report page (`/manage/health-report#<token>`) reads `GET /health/reports/{token}` for a reader with no account, whom the token alone authorizes. It sends no credentials and no referrer, and an admin's Keycloak bearer in the same tab must not ride along (`owner-report.test.tsx` pins it). The page's route is declared in `app-router.tsx` beside the catch-all, **outside `AppProviders`**, because the `AuthProvider` there starts a `login-required` sign-in; nothing it renders may call an authenticated endpoint
- For a new ordinary JSON call, use `ApiClient`
- Server state via TanStack Query hooks in `src/hooks/`, with keys from `src/lib/query-keys.ts`

---

## 4. Handoff Protocol

**Ending a session:** commit all working code (`wip:` prefix if incomplete), write the
changelog fragment (root rule 8) with what was done, the test count you actually observed
and what is next, and suggest a new conversation if the context is long.

---

## 5. Constraints

- Do NOT use MUI, Redux, recompose, or legacy patterns
- Do NOT use `moment.js` — use native `Intl` (`date-fns` is not a dependency either)
- Do NOT hardcode the API URL, and do NOT add raw `fetch` for ordinary JSON — use `ApiClient` (the justified exceptions are listed under API Communication)
- Do NOT use physical-direction utilities — `pl-*` / `pr-*` / `ml-*` / `mr-*` / `left-*` / `right-*` / `text-left` / `text-right`. Use the logical ones (`ps-*` / `pe-*` / `ms-*` / `me-*` / `start-*` / `end-*` / `text-start` / `text-end`): the app ships Arabic, and `e2e/rtl.spec.ts` checks it
- Do NOT mix component exports with utility function exports in the same file (`react-refresh/only-export-components`)
