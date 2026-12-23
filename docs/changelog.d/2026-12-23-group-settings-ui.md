## Manager and Workforce: forms for the team settings that had none (2026-12-23)

**Repo / branch:** EDDI, `feat/group-settings-ui` (based on the document-split panel branch)

**What changed**

- **Teams members may start** (`dynamicAgents.allowedGroupTargets`, the `delegate_to_group` tool): a picker that lists real teams by name, in the Workforce team settings (Dynamic Agents) and in the Manager's collaboration settings. The team itself is not offered, because the backend refuses it. The text says that an empty list means nobody, unlike the agent allow-list beside it. The group summary shows the names. New: `components/groups/group-target-picker.tsx`, `hooks/use-group-options.ts` and `lib/group-targets.ts` in `@eddi/app-kit`.
