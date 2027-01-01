## 📝 docs(ui): documentation uses the Manager's new page names (2026-12-29)

**Repo:** EDDI (`docs/ui-information-architecture`)

### What changed

- The [tour of the Manager](../agent-manager-gui.md) follows the regrouped sidebar, the tabbed agent
  page and the grouped LLM editor.
- The [Workforce guide](../workforce-guide.md) and the other pages that name a Manager page use its
  current name and place, for example "Model prices" and "System → Branding".
- The `eddi-admin` skill of the Claude Code plugin names "Model prices" the same way.

### Design decisions

- Split from the UI change (`feat/ui-information-architecture`) only because that pull request passed
  the 300-file limit of the code review. It describes that change, so it merges after it.
