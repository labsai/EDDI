## Manager and Workforce: forms for the team settings that had none (2026-12-23)

**Repo / branch:** EDDI, `feat/group-settings-ui` (based on the document-split panel branch)

**What changed**

- **Teams members may start** (`dynamicAgents.allowedGroupTargets`, the `delegate_to_group` tool): a picker that lists real teams by name, in the Workforce team settings (Dynamic Agents) and in the Manager's collaboration settings. The team itself is not offered, because the backend refuses it. The text says that an empty list means nobody, unlike the agent allow-list beside it. The group summary shows the names. New: `components/groups/group-target-picker.tsx`, `hooks/use-group-options.ts` and `lib/group-targets.ts` in `@eddi/app-kit`.
- **Negotiation limits** (`negotiationConfig`): three numbers in the Manager's collaboration settings, shown for a team that negotiates. The block is a default, not a switch, so the unticked form names the limits that apply (5 / 50 / 20). A number above its ceiling is refused, because the backend would lower it without saying so.
