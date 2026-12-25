## 🔒 fix(ui): what replies may load, what a browser keeps per person, and what a price list may leave out (2026-12-25)

**Repo:** EDDI (`fix/ui-content-and-session-scope`)

### What changed and why

- **Diagrams load nothing.** A `mermaid` block in a reply is drawn as before, but a diagram that asks for content from another address (a picture node, a participant icon, a style with a web address) is no longer drawn. Its source stays readable, with a line saying why. This is the rule pictures in replies already followed. Mermaid's label cleaning is stricter too, and a diagram's own configuration can no longer change it. ([`mermaid-guard.ts`](../../ui/packages/conversation/src/markdown/mermaid-guard.ts), [`rich-mermaid.ts`](../../ui/packages/conversation/src/markdown/rich-mermaid.ts))
- **Exported transcripts follow the same rule.** In a Markdown file saved or copied from a discussion (Workforce) or a conversation (Manager), pictures are links and HTML is text; a picture inside a link becomes a second link after it. Headings, lists, tables, code and links are unchanged. ([`export-markdown.ts`](../../ui/packages/conversation/src/markdown/export-markdown.ts))
- **A link's tooltip shows where it goes first**, then the title the text gave it.
- **Browser storage is kept per signed-in person.** Recently opened pages and agents, saved discussion templates, pinned teams and the chosen workspace are stored under the person's id. Signing out removes the recent lists and the tab's pointers; templates, pinned teams and the workspace stay and are there at the person's next sign-in. ([`personal-storage.ts`](../../ui/packages/app-kit/src/lib/personal-storage.ts))
- **The operator's approval card explains secret access in an agent creation**: that the new agent is granted the stored keys it names, and whether a key may be sent to any host or to the listed ones. ([`escalation-flags.ts`](../../ui/manager/src/lib/operator/escalation-flags.ts))
- **Importing a model price list shows a looser policy before saving.** When the file would allow models without a price that are refused today, the page says so and offers to keep the current policy with one click. A file with an unknown policy is refused with the reason.
- **`PUT /administration/model-prices` needs `unpricedPolicy` and `entries`.** Without the policy it was silently reset to the default, and without entries the list was emptied. Both now answer `400` and name the missing field. ([`RestModelPriceCatalog.java`](../../src/main/java/ai/labs/eddi/engine/pricing/rest/RestModelPriceCatalog.java))
- Comments and [the Manager guide](../agent-manager-gui.md) now say that only `eddi-admin` writes `platform.*` variables, and what the operator check does not cover.

### After upgrading

- A script that sends a price list with `PUT /administration/model-prices` must send both fields. Read the list, change it and send it back whole.
- With sign-in enabled, nothing says whose the discussion templates and pinned teams are that an older version stored in a browser. Workforce keeps them unused and asks, showing only how many there are; the person adds them to their own or removes them, and may leave the question open. Old recent lists and the old workspace choice are dropped. With authentication off everything is kept without a question, and what a tab still running the older version saves later is merged in. Going back to an older version does not delete them, but that version does not show them; they are there again after the next upgrade. ([`saved-work.ts`](../../ui/workforce/src/lib/saved-work.ts), [`older-work-notice.tsx`](../../ui/workforce/src/components/workforce/older-work-notice.tsx))

### Decisions

- Mermaid's parsed diagram is checked for pictures instead of its text, since YAML and JSON can write one key in many ways; the finished drawing is checked again before it is shown.
- Templates, pinned teams and the workspace survive sign-out because they are the person's own work and preferences; only traces of use are removed.
- Saved work without an owner is asked about, neither deleted nor given to whoever signs in first. The question shows no names or contents, since the items may be somebody else's. An answer applies to the counted items only; if they changed meanwhile, the question is asked again.
- A change to templates or pins is applied to the list as stored, not as the tab last saw it, so tabs do not undo each other. Where an item exists twice, the copy under the person's own name wins.
- A diagram is also refused when `url(…)` stands only in a label: which text becomes a style differs between Mermaid's diagram kinds. The line under it says that it *may* ask for other content.
