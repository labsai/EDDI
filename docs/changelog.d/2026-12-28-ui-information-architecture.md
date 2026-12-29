## ♻️ refactor(ui): Manager and Workforce regrouped, renamed and calmed down (2026-12-28)

**Repo:** EDDI (`feat/ui-information-architecture`)

### Why

The Manager's sidebar listed 34 entries under four headings that did not say what was in them,
the same thing had up to four names (group, team, task force, board), the agent page was one
long scroll of unrelated settings, and the LLM editor showed 129 inputs at once. Workforce showed
end users building shortcuts that only an author can use.

### What changed

**Manager sidebar and names**

- Six sections by task: Home, Build, Connect, Monitor, Access & data, System (System starts
  collapsed). Sibling pages share one entry and appear as tabs above the page: Agents and
  Capabilities, Workflows and Resources ("Building blocks"), Conversations and Active conversations,
  Approvals and Oversight, User data and Privacy, Quotas and Model prices.
- One name per page, used by the sidebar, heading, breadcrumb, browser title and command palette:
  Agent teams (Groups), Test chat (Chat), Intent routing (Triggers), Shared documents (Team
  libraries), Unused resources (Orphans), Sync agents (Sync), Cluster (Coordinator), Backlog &
  schedule (a team's workspace). The command palette still finds the old names.
- Breadcrumbs show the name of a team, workflow, resource, channel or connection, not its id.
  Choosing another version of a workflow now changes the address too, so the name follows it. Saving
  does the same, so a reload opens the version just saved.
- The OpenAPI explorer and the documentation moved from the sidebar into the Help menu.

**Agent page**: seven tabs (Overview, Behavior, Memory, Safety & approvals, Publishing, Quality,
Advanced), each with its own address. Overview shows the prompt, model and tools with a direct link
to edit them. The control for session forking, which has no effect yet, is gone; a stored value is kept.
Channels can no longer be added or edited there: they are set up on the Channels page. Entries an agent
still holds in the old format are shown and can be removed. The page says that such an entry may still be
in use, because Slack is answered through it as long as no channel covers its channel ID.

**LLM editor**: model, key, temperature, prompt and trigger come first; everything else sits in
seven named groups that are closed until opened, name what is set, and open by themselves when a value is invalid.
"Find a setting" searches all of them.

**Workforce**: "New chat" and Home on top, conversations limited to the eight latest with "Show all",
building shortcuts in a folded "Build and manage" section for authors only, one word (team) for
teams, and plainer wording. On a phone, the "Threads" tab is now "Team" and appears while a team is open.

**Platform Operator**: names the pages as they are called now (revision note
`2026-12-28-manager-page-names`). Documentation updated, above all the
[tour of the Manager](../agent-manager-gui.md).

### Design decisions

- Addresses, API paths, JSON fields and existing translation keys are unchanged, so bookmarks, deep
  links, exported agents and scripts keep working.
- "Task Force" and "Advisory Board" stay as names of discussion templates only.
- A saved choice of collapsed sidebar sections is carried over.

```decision-log
| 2026-12-28 | Agent page panels stay mounted and are only hidden | Sections hold typed text and validity of their own, which unmounting on a tab change would lose | Mounting one tab at a time |
```
