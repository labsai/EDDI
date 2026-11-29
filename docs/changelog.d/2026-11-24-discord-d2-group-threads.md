## Discord D2, part 1 — group discussions in a thread (2026-11-24)

**Repo:** EDDI · **Branch:** `feat/discord-d2` (from `feat/discord-integration`) · plan:
`planning/discord-teams-m365-integrations-plan.md` §9.2, the D2 row.

### What changed

- **`DiscordGroupThreads`** — a `GROUP` target now runs a group discussion in the conversation's
  thread instead of answering "not available". The first command starts it
  (`startAndDiscussAsync`, owner `discord:<userId>`); a later command by the same user in the same
  thread continues it (`continueDiscussion`, another round). Before every continue the stored
  discussion is read: another user's is refused (REST checks ownership before a continue, and a round
  runs the members as the owner); one still running, synthesizing or waiting for a person is not split;
  one that failed, was cancelled, rejected or closed, belongs to another group or no longer exists is
  replaced by a new one. The thread → discussion link is the new shared cache
  `CacheFactory.DISCORD_GROUP_THREADS` (its own bucket `DISCORD_GROUPS`, since a bucket's age is its
  first registrant's; seven days, ids only, `putIfAbsent` so the first of two racing starts wins).
  `run` returns when the run stops or `eddi.discord.group-completion-timeout-seconds` (900) passes —
  a continue, which the group service runs on the caller's thread, runs on the bean's executor so the
  timeout bounds it too — and a discussion holds its `max-concurrent-turns` slot for that time.
- **`DiscordGroupThreadListener`** — streams the run: a start line (style, member count), each phase
  name, each contribution under the member's name in bold (`Name → Peer` for a reply), members that
  timed out or were skipped, the synthesis; generic failure and cancellation notices (the error text
  goes to the log only; a failure the service reports twice is posted once). Agent output stays plain
  `content`; configured labels are flattened (one line, no mention, heading or emphasis syntax); the
  human-input notice names nobody, since an escalation carries a principal id as the display name. A
  failed post never aborts the discussion. The handler's `send` is now serialized per reply (a group
  posts from the service's thread) and shows the missing-thread-permissions note once, not on every
  streamed message.
- **`DiscordGroupPauseNotices`** — the seam for the second part of D2: what the thread says when a
  run pauses for approval or for a human member. Today `PLAIN` posts a notice pointing at the Manager,
  Workforce, REST and MCP. The approval cards will implement this interface on top of the
  channel-agnostic `ChatHitlNotices` the Teams T3 work extracts; the listener does not change.
- `eddi_discord_group_runs_total{outcome}` (`started`, `continued`, `busy`, `not_owner`, `failed`, `start_failed`,
  `timeout`), charted on the "Discord delivery" panel; `docs/discord.md` → Group discussions,
  `docs/metrics.md`, `docs/configuration-reference.md`; operator prompt updated, revision 83.

### Design decisions

- **Every message goes through the handler's `send`.** The group path inherits the thread,
  interaction-window, permission, archived-thread and chunking behaviour of agent answers instead of
  re-implementing it, and agent replies stay `content` messages, as the plan asks.
- **Continue, do not fork.** A thread is one discussion. A second `startAndDiscussAsync` while the
  first is paused would have left two discussions answering in one thread.
- **The link is a shared cache, not a store.** A lost link (seven days, a cache flush) only means the
  next command starts a new discussion; the discussions themselves are stored in full.
- **Pauses stop the stream.** A group resumed from the Manager or REST runs with that caller's
  listener, so the rest of the run is not posted back to Discord until the Discord approval path
  exists.

### Local review

A subagent review found ten issues; all are fixed above: failed/cancelled discussions locking the
thread as "still running", double failure notices, continuation by other users, the shared bucket's
TTL clash, the ignored `groupId`, the unbounded synchronous continue, unsynchronized `Reply` writes,
racing first starts, a principal id in a public notice, and the repeated permissions note.

### Verification

The Discord tests plus the repo-wide guards of `.claude/skills/ship-pr/SKILL.md`: 443 tests, 0 failures.
Mutation check of the new behaviour: 19 mutants (handler routing and the one-time permissions note,
the thread service's owner, group, terminal, running, failure, timeout, link and wait rules, the
listener's synthesis, generic and single failure notice, pause stop, label flattening and contained
post failures, the unnamed human-input notice), each applied alone and compiled over
`target/classes`: all caught — 18 by a failing test, the unbounded continue by its test hanging — and
a comment-only control survived.

### Next

- D2 part 2: approval buttons (message components) and the type-9 edit-before-approve modal (Label +
  TextInput carrying approve/reject and a reason), implementing `DiscordGroupPauseNotices` (and the
  1:1 pause) on `ChatHitlNotices` once the Teams session's commit lands.
