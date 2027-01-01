## 🔒 fix(ui): a crafted diagram or reply no longer freezes the reader's tab (2027-01-01)

**Repo:** EDDI (`fix/mermaid-guard-linear-time`)

### What changed and why

Security review finding L4 (A10-1). The check that stops a Mermaid diagram from loading outside
content took quadratic time on `url(` followed by many blanks. It runs on the page's main thread,
without a click and before Mermaid's own size limit, so a 50,000 character block in a reply or in a
team member's turn blocked the tab of everyone who opened the conversation for about 7 seconds.

- The pattern in `mermaid-guard.ts` is linear. What it refuses and allows is unchanged: a test
  compares it with the old pattern over every short argument.
- A diagram source longer than 20,000 characters is not drawn. It stays a code block, with a note
  of its own (`conversation.diagram.tooLong`, all eleven locales). The length is judged before any
  other check, as the defence against the next slow pattern.
- `speakable()` (what a screen reader hears of a reply) had the same problem in its link, heading
  and table patterns. All three are linear now, and at most 20,000 characters of a reply, its code
  blocks left out, are read for the 600 that are announced.
- Two more places that read untrusted text without a cap had it too: the lead sentence a team
  overview shows as a member's stance, and the removal of `<think>` blocks when a streamed reply is
  compared with its final text.

### Design decisions

- 20,000 characters is several hundred lines of Mermaid, more than a readable diagram has, and below
  Mermaid's own limit of 50,000.
- A diagram that is too long gets its own note. The existing one says that the diagram may ask for
  content from another website, which would be wrong here.

**Files:** [`mermaid-guard.ts`](../../ui/packages/conversation/src/markdown/mermaid-guard.ts),
[`rich-mermaid.ts`](../../ui/packages/conversation/src/markdown/rich-mermaid.ts),
[`MermaidDiagram.tsx`](../../ui/packages/conversation/src/markdown/MermaidDiagram.tsx),
[`ReplyAnnouncer.tsx`](../../ui/packages/conversation/src/components/ReplyAnnouncer.tsx),
[`comparable-text.ts`](../../ui/packages/conversation/src/controller/comparable-text.ts),
[`use-discussion-digest.ts`](../../ui/packages/conversation/src/team/use-discussion-digest.ts)
