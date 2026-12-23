## Manager and Workforce: forms for the team settings that had none (2026-12-23)

**Repo / branch:** EDDI, `feat/group-settings-ui` (on top of the document-split panel, #1765)

**What changed**

- **Teams members may start** (`dynamicAgents.allowedGroupTargets`, the `delegate_to_group` tool): a picker that lists real teams by name, in the Workforce team settings (Dynamic Agents) and in the Manager's collaboration settings. The team itself is not offered, because the backend refuses it. The text says that an empty list means nobody, unlike the agent allow-list beside it. The group summary shows the names. The target of a cross-team handoff is now chosen by name as well, where it used to be a typed group id (still typed when the team list cannot be read), and has a line of its own, because a name did not fit beside the alias. New: `components/groups/group-target-picker.tsx`, `hooks/use-group-options.ts` and `lib/group-targets.ts` in `@eddi/app-kit`.
- **Negotiation limits** (`negotiationConfig`): three numbers in the Manager's collaboration settings, shown for a team that negotiates. The block is a default, not a switch, so the unticked form names the limits that apply (5 / 50 / 20). A number above its ceiling is refused, because the backend would lower it without saying so.
- **Scheduled runs of a standing team** (`hitlConfig.maxPausedCadenceRuns`, `hitlConfig.stoppedRunKeepsFinishedTasks`): a section of its own in the approval form. Both also apply to a team without an approval phase, so a `hitlConfig` that carries only these two no longer counts as "approval is on", and switching approval off keeps them. Before, switching it off removed them. The help text says which tasks a stopped run keeps: verified ones, and approved ones when "Approval counts as done for the backlog" is on. The Standing Team Workspace page lists the paused runs that were set aside, with a link to each discussion and the tasks it holds.
- **Retry a failed chapter on another member** (`documentSplit.retryOnOtherMember`): a checkbox in the document-split panel. On is the backend default, so only "off" is stored.
- **Discussion views** (Manager and Workforce, through `DiscussionInsights` in `@eddi/conversation`): they now show that a member of another team started the discussion, the tasks it handed to other teams with their outcome (one row per rank for a `topN` rule, refusals with the reason, live through the `team_handoff` event that the UI ignored before), the files members shared with the members who received them (the engine's own helper conversations, such as the dissent check, are left out), and how many concessions a full ledger did not record.

**Review follow-ups**

- A handoff refused as a duplicate is no longer shown like work the other team received: nothing was filed, the other item only has the same subject.
- Workforce shows a running discussion's live handoffs, retro and artifact updates only while that discussion is on screen.
- A team list cut off at its page cap (more than 2,000 teams) says so and takes a typed id too, for the handoff target and for the teams members may start.
- The claim time of a paused run follows the app's language.

**What the API does not return, so the views cannot show it:** which team started a delegated discussion, and the name of a file a member shared (files are numbered).
