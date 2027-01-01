## ✨ feat(ui): set a base URL and region when creating agents from the team wizards (2027-01-01)

**Repo:** EDDI (`feat/team-wizard-base-url`)

### What changed and why

The Manager's group wizard and the Workforce team builder had no base URL field. They hid
`openai-compatible`, offered `azure-openai` although it cannot work without an endpoint, and gave
no region choice for xai, moonshot, qwen, zhipu and minimax. Both now have the field and the region
picker (shared component `LlmEndpointFields`); only `gemini-vertex` stays hidden. The backend
already accepted `baseUrl`.

### Design decisions

- Endpoint fields appear only where they make sense: a URL field for Azure, self-hosted (both
  required) and Ollama (optional); a region picker for multi-region providers; a "Use a custom
  endpoint" button elsewhere; nothing for jlama, bedrock, oracle-genai and huggingface, for which
  setup writes no URL. A Workforce member following the team provider shows one line instead. A URL
  that would be sent is never hidden.
- Azure OpenAI now requires a base URL everywhere, so the agent wizard and the Platform Operator
  form ask for it too. Ollama's stays optional in the team wizards (the backend has a default).
- A self-hosted server blocks on a blank model or URL; its API key is optional and is now sent.
- A key does not follow to another endpoint: switching provider clears key and URL; picking another
  region or removing a custom endpoint clears the key. Typing a URL beside a key keeps it, since the
  user pairs the two (a proxy usually takes the vendor's key). A Workforce member
  inherits the team's model and URL only on the team's provider, and the key only on the team's
  endpoint. A change of the team default drops the member keys (and, for members following the
  default provider, model and URL) that it would take elsewhere.
- The new English strings took the Workforce first load to 280.1 KB against its 280 KB budget. The
  budget stays: 31 strings no code referenced were removed from every locale instead (279.6 KB).

**Files:** [`llm-endpoint-fields.tsx`](../../ui/packages/app-kit/src/components/shared/llm-endpoint-fields.tsx),
[`member-validation.ts`](../../ui/packages/app-kit/src/components/workforce/wizard/member-validation.ts),
[`team-builder.tsx`](../../ui/packages/app-kit/src/components/workforce/wizard/team-builder.tsx),
[`group-wizard.tsx`](../../ui/manager/src/pages/group-wizard.tsx)
