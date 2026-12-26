## 🔒 fix(groups): whose identity and whose data a handed-over turn uses (2026-12-25)

**Repo:** EDDI (`fix/delegation-and-group-scope`)

Work that changes hands (an agent asking another agent, a sub-agent, a discussion started from a turn, a nested sub-group, a check-back an agent books for itself) now keeps the rules of the place it came from. Nothing here needs configuration; what an operator should know after upgrading is at the end.

### A turn that an approved call starts runs with no caller

- When somebody other than the conversation's owner approves a tool call, their identity covers that call. A conversation the call starts or continues (`converse_with_agent`, `create_sub_agent`) and a discussion it starts (`delegate_to_group`) now run with **no caller**, like the rest of the resumed turn already did: a `${caller:token}` or `${caller:userId}` reference in there fails closed, and the message says what to do instead (the owner asks that agent directly, or approves the call themselves). The approved call itself still carries the approver's token, and an owner approving their own call is unchanged.
- The header is no part of what an approval is pinned to (it is known only at the resume), so a non-owner's approval of a pinned HTTP call matches the request that was previewed; a configured header of that name is never sent.
- The same holds when the approved call is an HTTP or MCP call back into EDDI. While such an approval is in force every outbound request (`httpcalls`, `OutboundHttp`, A2A, MCP, the internal loopback) carries `X-Eddi-Started-Turns-Callerless`; an EDDI that receives it starts conversations, turns and discussions for that request with no caller. The header can only take the caller away.
- A decision such a call makes on another paused conversation or discussion (`/resume`, `/approve`, a tool approval, `/human-input`, and the MCP tools for them) stays a valid decision, but what it resumes runs with no caller and with no approver bound around its approved calls.
- One rule for it: `CallerIdentityContext.callerForStartedTurn()` / `startsTurnsCallerless()`.

### Discussions other people take part in

- A member agent's conversation belongs to the person who started the discussion. Once the discussion has a HUMAN member who is not that person (or its roster cannot be read), a member's turn no longer uses anything that is the starter's own: no personal document library tools, only `group` memories (loaded, recalled, written), no document library cards, no `PER_USER` connection, no check-back booking. Files in the discussion, group memory, `SERVICE` connections and team lessons work as before; a group whose only human is its starter and every 1:1 conversation are unchanged.
- The agent is told: a short "Shared discussion" paragraph in its system prompt (only when it has a library or memory tools) and a plain reason in every refused call, with the two things that work instead (share the file into the discussion, ask in a private chat). The Manager's group editor says it next to the HUMAN member settings, and the Platform Operator knows the answer to "why did the tools vanish".
- **It follows the work.** A conversation a member hands work to carries the engine-reserved context `originGroupConversationId` (clients cannot set it); a discussion started from another one (nested sub-group, `delegate_to_group`) stores `originGroupConversationId`. The roster of a discussion includes the human members and the starter of every discussion up that chain, so team documents and the rules above are judged the same at every depth. An unreadable discussion up the chain counts as shared.
- In a shared discussion `converse_with_agent` continues a conversation by id only when every turn stored in it was handed over from the discussion (or one it was started from). Any other conversation holds turns its user held in private; the message goes to a new conversation instead, and the answer says so and names it.
- A `PER_USER` credential asks the roster again at the moment it would be released, so a person who joined while the turn ran is seen there too. A revision of an answer and a reviewer's edit run under the same rule as the task's own run.
- The recall limit and the search page count the group's memories in a shared discussion: both stores apply the restriction in their query (`getGroupEntries`, `searchGroupEntries`), so `most_accessed` keeps its recency reservation over the group's entries, access counts are raised only for entries that were shown, and a search raises none. A newer personal entry does not take the place of a group one. Recalled `userInfo` keeps its stored visibility and is given up like any other personal memory when a conversation becomes shared; a resumed turn reads the roster again.
- The check on a continued conversation is made again on the history the turn actually runs on, under the conversation's turn order (`InputData.historyAudience`): a turn its user sends in between runs nothing there and the message goes to a new conversation. A `longTerm` property without a visibility of its own counts as the group's when the agent's `defaultVisibility` says so.
- A discussion that carries the link claims schema version 13, so a build that does not know the field refuses to resume it instead of re-saving it without the link. Every other discussion stays at its version. Old documents read as started from none.

### Human turns of people who left the group

- A person taken out of a group while a turn waits on them can no longer read the prompt or answer: `403` with a plain text, and the turn leaves their inbox. While the group's configuration cannot be read, the person is told that their membership could not be checked and to try again; the turn stays in their inbox. Each access decision reads the group once and admits the person only when that one answer is "member". The owner, administrators and approvers see `pendingMemberRemoved` on the pending entry and the approval status (shown in the Manager's inbox) and use the controls they have: cancel, the turn timeout, or an administrator answering for the member. Tie-break deciders and escalation addressees need not be members and are unaffected.

### Check-backs

- At most `agentOps.followUp.maxChainLength` (default 3, editable in the Manager's agent editor) check-backs follow one another without a message from the user. The refusal tells the agent that the user's next message starts afresh. The count rides on the engine-reserved context `followUpDepth` and on `metadata.followupDepth`, and survives REST edits, self-continuations and delegation, to another agent as well as to a group discussion (stored on the discussion as `followUpDepth` and carried by every member turn).
- A fired check-back's input is the agent's note under one fixed line that says it is the agent's own note, not a message from the user.

### Negotiation record

- Text a member writes (terms, concessions) is put on one line and between quotes in the rendered negotiation table, so it stays inside its author's entry. Stored proposals are unchanged.

### Design decisions

- **One mechanism for "who reads this"** (`DiscussionAudience`): a context key for 1:1 conversations and one stored field for discussions, read through `TeamLibraryEnvironment.audience` / `sharedWithOtherHumans`. The team-library rule and the personal-data rule use the same roster.
- **A parent link, not a copy of ids:** a person who joins the parent later counts at once.
- **The roster is read once per turn** (recorded on the step as `discussion:sharedWithOtherHumans`); tools that act on personal data ask again when they run.
- **The memory tool stays in a shared member turn**, limited to `group` entries, instead of disappearing: group memory keeps working and the refusal text explains itself.
- **The removed-member check is in the access guard**, where the administrator's break-glass is decided, and both entry points (REST, MCP) pass it.
- **File hand-offs into a team library are not judged by the roster:** they add to a library and disclose nothing to the discussion.

### After upgrading

- Agents with `enableMemoryTools` or a document library that are members of groups with a second HUMAN member see only group-visible memories and no personal library there. If such a team relied on the starter's personal memory, store the shared facts with visibility `group`.
- `PER_USER` connections are refused in those discussions; use a `SERVICE` connection where the whole team should act.
- Rules that match the input of a fired check-back see the new first line; match on the context `followUpDepth` instead.
- In a rolling upgrade, a node of the previous build refuses to resume a nested or delegated discussion created by a new node (schema 13) until it is upgraded.
- **Before rolling back to the previous build:** finish or cancel the open discussions that were started from another discussion or from a check-back (nested sub-groups, `delegate_to_group`). The previous build cannot resume them: an approval or a human answer on one is refused, because the document is newer than it understands. It can still cancel one, and a single-node restart may mark a running one as interrupted and cancel it; a discussion cancelled that way stays cancelled after returning to this build. A discussion that was only paused and left untouched resumes normally once this build runs again. Discussions started directly by a person are not affected.

**Files:** [`CallerIdentityContext.java`](../../src/main/java/ai/labs/eddi/engine/security/CallerIdentityContext.java), [`DiscussionAudience.java`](../../src/main/java/ai/labs/eddi/engine/memory/DiscussionAudience.java), [`TeamLibraryEnvironment.java`](../../src/main/java/ai/labs/eddi/engine/documents/library/team/TeamLibraryEnvironment.java), [`GroupHumanMembers.java`](../../src/main/java/ai/labs/eddi/engine/security/GroupHumanMembers.java), [`FollowUpTools.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/impl/FollowUpTools.java), [`NegotiationEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/NegotiationEngine.java), [`Conversation.java`](../../src/main/java/ai/labs/eddi/engine/runtime/internal/Conversation.java); docs: [`group-conversations.md`](../group-conversations.md#discussions-other-people-take-part-in), [`hitl.md`](../hitl.md), [`user-memory.md`](../user-memory.md), [`agent-ops-tools.md`](../agent-ops-tools.md), [`document-handover.md`](../document-handover.md).
