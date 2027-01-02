# Workspaces — per-user isolation and sharing

By default EDDI is a **single shared authoring workspace**: every holder of
`eddi-editor` sees, edits and deletes every agent, workflow, rule set and LLM
config in the deployment. That is the right shape for a single team and the
wrong shape for a deployment where several people or several teams build
independently.

Turning workspaces on scopes **configuration resources** to the user or team
that created them, and adds explicit sharing on top.

> Conversations, user memories, attachments, HITL approvals and OAuth grants
> were already per-user and are unaffected by this feature. See
> [Security](security.md).

---

## Enabling it

Two switches, and they mean different things.

| Property | Default | What it does |
| --- | --- | --- |
| `authorization.enabled` | tracks `quarkus.oidc.tenant-enabled` | Authentication and role checks. Ownership is **recorded** whenever this is on. |
| `eddi.workspaces.enabled` | `false` | Whether ownership is **enforced** — listings filtered, reads and writes checked. |
| `eddi.workspaces.groups-claim` | `groups` | JWT claim carrying Keycloak group membership, which becomes team spaces. |
| `eddi.workspaces.legacy-visibility` | `shared` | What happens to resources created before ownership was recorded: `shared` or `admin-only`. **Changeable at runtime** — see [Runtime settings](#runtime-settings). |
| `eddi.workspaces.default-space` | *(empty)* | Empty = new resources land in the creator's personal space. A group name gives a team-first deployment: that team's members create there by default, everyone else keeps their personal space. **Changeable at runtime.** |
| `eddi.workspaces.directory.enabled` | *(unset → follows `eddi.workspaces.enabled`)* | Record signed-in users so shares can name people — see [Finding people](#finding-people-the-user-directory). |
| `eddi.workspaces.directory.expose-email` | `true` | Whether share suggestions show email addresses. |
| `eddi.workspaces.directory.stale-after` | *(unset → never)* | How long after a person's last recorded sign-in the directory stops counting them as a team member — see [stale entries](#stale-entries-stale-after). |

**Recording and enforcing are deliberately separate.** Deploy the release,
let attribution accumulate, confirm in the Manager that agents show the owners
you expect, and only then set `eddi.workspaces.enabled=true`. Enforcing against
data that was never stamped is what would hide people's own work from them.

`eddi.workspaces.enabled=true` with `authorization.enabled=false` does nothing
and says so at boot: with no authenticated principal there is nothing to scope
resources to.

### Keycloak

Team spaces come from group membership, so the token has to carry it. The
shipped realm (`keycloak/eddi-realm.json`) already includes a
`oidc-group-membership-mapper` named `groups` on both clients, and a sample
`/engineering` group. For an existing realm, add the mapper by hand:

- **Clients → eddi-backend → Client scopes → dedicated → Add mapper → Group Membership**
- Token Claim Name `groups`, Full group path **on**, add to access token and ID token.

Without the mapper every user simply has a personal space and no teams. That is
a correct answer, not a failure.

Group nesting is literal: a member of `/engineering/backend` gets the
`team:engineering/backend` space, **not** `team:engineering` — Keycloak's
membership claim lists the groups a user is actually in, and EDDI does not
invent ancestry. Share with the parent team explicitly if that is what you mean.

Roles stay what they were — `eddi-admin`, `eddi-editor`, `eddi-user`,
`eddi-viewer`, `eddi-approver`. **Roles say what you may do; spaces say what you
may see.** Do not mint per-team roles: they do not compose, and they cannot
express a one-off share.

---

## The model

### Spaces

Every resource is filed in exactly one space:

- **Personal** — `user:<principal>`, one member.
- **Team** — `team:<group path>`, everyone in that Keycloak group.

A resource in a team space is visible and editable by the whole team. Deleting
and re-sharing stay with whoever created it.

### Visibility

| Value | Who reaches it before any explicit share |
| --- | --- |
| `private` | The owner, and explicit grants only. |
| `space` | Everyone whose spaces include the resource's space. **Default for new resources.** |
| `internal` | Everyone who is **signed in** may chat with it (`USE`). The configuration stays private, and anonymous callers are refused. The right setting for an agent meant for a whole organisation. |
| `published` | Everyone with access to the deployment, including anonymous callers on the public production chat endpoints. |

### Access levels

> Which of the agents a person may use are *offered* to them in Workforce is a separate, opt-in
> question: see the [End-User Catalog](catalog.md). `published` and `internal` resources are
> listed there automatically while workspaces are enforced.

| Level | Can | Cannot |
| --- | --- | --- |
| `USE` | Start conversations with the deployed agent; see its name and description. | Read the configuration, its workflows, tools or vault references. |
| `VIEW` | Read the resource and the config graph beneath it; export a copy. | Modify or deploy. |
| `EDIT` | Update and deploy. | Delete, or change who else has access. |
| `OWN` | Everything, including delete and re-share. | — |

`USE` and `VIEW` are separate because letting a colleague *talk to* an agent is
a different act from letting them *read how it was built* — and the first is by
far the more common request.

### Team membership inside a conversation

Team membership always comes from the **current token's** groups claim. A REST
request reads it directly. Inside a conversation turn — a tool runs on a worker
or virtual thread, where the token is no longer readable — the teams are a
snapshot taken when the request that started the turn arrived, carried with
the caller's identity to every thread the turn uses
(`CallerIdentityContext.current().teamSubjects()`). The snapshot is not
refreshed mid-turn and is never stored with the conversation, so a membership
change in Keycloak applies from the caller's next request.

It is empty — "no team", never "unknown" — whenever no token stands behind the
turn: scheduled runs, team cadences, and a turn resumed after somebody other
than its owner approved a paused tool call (the approver's own teams are never
added). Team features fail closed there. The user directory's recorded teams
(see [Finding people](#finding-people-the-user-directory)) are last-seen
memberships: they are never a fallback for an empty snapshot and never grant a
team membership (a schedule uses them only to *narrow* its creator's teams, as
does the team library of a standing team's cadence run).

For team document libraries this covers reading as well as adding. A turn that is
not the user's own — resumed after somebody else's approval, resumed without a
token (a channel button, a timeout), a schedule or a self-continuation — lists,
opens and adds no team document, even if the user was a member when the turn
started. The personal library is not affected. A standing team's cadence run is
the one token-less case that reads team documents, by the rule below: its
creator's recorded teams are consulted there, and only to refuse.

### Team document libraries

A team space can hold a **document library**: PDFs and other files a team
keeps beyond any one conversation. It exists only when workspaces are enforced
**and** `eddi.documents.team-library.enabled=true`; it is off by default. The
team is the space — EDDI keeps no membership list of its own.

| Action | Who |
| --- | --- |
| List, read, download | A verified member of the team; an administrator. Active documents only: a removed document is listed and read by its contributor and administrators alone, also with `includeRemoved=true` |
| Remove (soft), restore, move to another team | The member who contributed the document; an administrator |
| Read or change the team's settings | An administrator |
| Add | A verified member, **with their own confirmation**: in a conversation, a [mandatory approval](hitl.md#mandatory-approvals) the conversation's user gives signed in themselves, through an agent whose `library.teams` names the team — their membership is checked again when the approved call runs; in Workforce, over REST or [over MCP](mcp-server.md#document-library-tools-5), the member's own request — never one an agent's tool call made with the member's token (an httpcall to this deployment, or one carrying a released caller token): that answers `403 AGENT_ORIGINATED`, as do its removals, restores and moves of team documents. An administrator who is not a member does not add |

- **Membership** is the current token's groups claim — the same rule as
  everywhere in workspaces. Whoever leaves the team, contributors included, loses
  its documents with their next token. A self-asserted identity (authorization off, or a
  user id from a client header) never reaches a team library, whatever
  `eddi.documents.library.allow-self-asserted` says.
- **Not a member and not there look the same:** every refusal is the same 404.
- **Moving** a document to another team needs membership of that team too (an
  administrator may move into any team). The contributor stays recorded; the
  document then counts against the new team's quota.
- **Contributed by** is shown to members as a display name from the user
  directory, never as a user id, and not at all when the directory has no name.
- **A file already opened** stays readable in that conversation while its user is a
  member: opening a team document gives the conversation its own read grant. When
  the user has left the team, the grant is withdrawn the next time their own token
  reaches the conversation — before an LLM task of their next turn reads a file, and
  before the conversation serves a file for download. If that check itself fails, no file is read: the LLM
  task fails, and a download or structure request answers `503`. A turn that is not the user's own (an
  approver's, a schedule) withdraws nothing. A document moved to another team
  counts as that team's from then on. A removed document cannot be read while it is removed (restoring it restores the
  earlier grants), and a purge deletes it for good. Past the per-document grant
  cap (`eddi.documents.library.max-grants-per-document`, 1000) the oldest grant
  is dropped. A new open always checks the current membership and owner.
- **Per-team settings** (`maxDocuments`, `maxTotalBytes`, `retentionDays`,
  `allowExternalShare`, `maxConcurrentJobs`) only ever tighten the
  operator's values. An active document is deleted once nobody has opened it for
  the shorter of the operator's `eddi.documents.library.retention-days` and the
  team's `retentionDays`; its `expiresAt` says when. A removed one shows its purge
  date — see the [configuration reference](configuration-reference.md). A team's files leave the deployment
  only when the operator allows it and the team does.

- **Which conversations a team's documents reach.** A 1:1 conversation of a
  verified member; a group discussion only when its starter is a verified
  member and the group is filed in the team space; a run without a token only when
  it is a standing team's own [scheduled run](document-handover.md#a-standing-teams-scheduled-run)
  and its group is filed in the space, and then only to list and open; never a
  discussion with a HUMAN member who is not a verified member, and never a
  self-asserted user. An agent reads a team's documents only when its
  `library.teams` names the team or it is filed in the team space; it adds only
  when `library.teams` names it. See [Document Handover → Team libraries in a
  conversation](document-handover.md#team-libraries-in-a-conversation).
- **When a team is gone.** EDDI has no register of teams: a team exists while
  somebody in the [user directory](#finding-people-the-user-directory) is in it. When a
  working directory that knows other teams knows nobody in this one, the library
  is **orphaned**: every conversation loses its access, a standing team's cadence run
  reads nothing, and only administrators reach the documents, for example to move them to another team.
  After `eddi.documents.team-library.orphan-grace-days` (90) they are deleted. The team's `retentionDays`
  rests during that time: no document runs out while nobody can open it, and none shows an `expiresAt`. Once the team is back it applies
  again, counted from the last opening as before.
  The team coming back in that time ends the grace period, and a later loss
  starts a new one; so does putting another document into the library (an add or move that fails changes
  nothing). The purge deletes only what was in the library when the period started. An add or move does not
  reopen a closed library: once the team is back, the next hourly check does. A directory that is off, cannot be read or knows no team at
  all says nothing: no grace period starts, ends or completes. A person who
  never signs in again keeps their last teams in the directory until they are
  erased or removed there, so a team with only such members stays. The check is
  hourly.
- **When a contributor is erased** (GDPR), the operator's
  `eddi.documents.team-library.on-contributor-erasure` decides whether the documents they
  added stay with the team (`keep`, recommended, with a list to review) or are
  deleted (`delete`). It has no default, and EDDI does not start with the team
  library on and without it: see
  [GDPR → Documents added to a team's library](gdpr-compliance.md#documents-added-to-a-teams-library).
- **Discovery** is the team listing. Adding a document notifies nobody, and no
  team document gets a memory card, on upload or on open: cards are recalled into
  every later conversation of a user without a team check.
- **Audit.** Adds, opens, searches (never the query), downloads, removals,
  restores, moves, settings changes, deletions by the system and a team going or
  coming back are written to the [audit
  ledger](audit-ledger.md#team-library-records), each with who acted and
  the team, never a title or the document's reference. The record is best effort:
  see the ledger page.

> **What the approvals do not cover (I12).** `allowExternalShare` and the
> approvals on files that leave the deployment cover **file arguments**: a
> document handed to an A2A peer or an http call as a file. An agent that can read
> a team's documents and also holds outbound tools — http calls, A2A, MCP — can
> still send a document's **text** in an ordinary argument. The control for that
> is which tools you give such an agent, plus the ordinary tool approvals: give an
> agent with `library.teams` only the outbound tools it needs, and put those
> behind `requireApproval`.

People use a team library on **Workforce → Documents**, and administrators and
editors on **Manager → Shared documents**, where an administrator also changes the
team's settings — see [Document Handover → The library in Workforce and the
Manager](document-handover.md#the-library-in-workforce-and-the-manager).

REST: `GET /documentlibrary/documents?team=team:<path>` lists a team library;
`POST /documentlibrary/documents` with `"team": "team:<path>"` adds a file of
one of the caller's conversations;
`…/documents/{ref}?team=…` (read, `DELETE` to remove, `/restore`,
`/content`) acts on one document; `PUT …/documents/{ref}/space?team=…` with
`{"team": "<target>"}` moves it; `GET|PUT /documentlibrary/teams/{spaceId}/settings`
reads and changes the team's settings. See [Document Handover → The library
over REST](document-handover.md#the-library-over-rest).

---

## Sharing

One endpoint family covers every resource type, keyed by resource id.

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  "$EDDI/descriptorstore/descriptors/$AGENT_ID/shares?subject=alice&level=USE"
```

```bash
curl -X PUT -H "Authorization: Bearer $TOKEN" \
  "$EDDI/descriptorstore/descriptors/$AGENT_ID/shares/visibility?visibility=published"
```

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/descriptorstore/descriptors/{id}/shares` | Owner, space, visibility, grants, and the caller's effective level. |
| `POST` | `/descriptorstore/descriptors/{id}/shares` | Grant `subject` a `level` (default `VIEW`). The subject is a person (principal, username or verified email, with or without `user:`) or a team (`team:…`). |
| `DELETE` | `/descriptorstore/descriptors/{id}/shares` | Revoke the grant of `subject`. |
| `PUT` | `/descriptorstore/descriptors/{id}/shares/visibility` | Set `visibility` to `private` / `space` / `internal` / `published`. |
| `PUT` | `/descriptorstore/descriptors/{id}/shares/space` | File a resource you own under another of your spaces (`spaceId`) — personal work becoming team work. Ownership does not change. |
| `PUT` | `/descriptorstore/descriptors/{id}/shares/owner` | Transfer ownership to `ownerId`, optionally into `spaceId`. **Administrators only.** |
| `POST` | `/descriptorstore/descriptors/{id}/shares/requests` | Ask the owner for access (`level`, default `USE`; optional `message`, cut to 500 characters). See [Notifications](#notifications-and-access-requests). |

Every change except a request takes `dryRun=true`, which answers with the same
`updated` / `skipped` lists and changes nothing. The Manager uses it to show what
a cascading change will reach before it is applied — a share of a group quietly
reaching a dozen agents is the surprise it exists to prevent.

**Sharing cascades by default.** An agent is a thin document pointing at
workflows, which point at rule sets, LLM configs, output sets and api calls. A
share that stopped at the agent would hand the recipient a name and a list of
URIs they cannot resolve, so `cascade=true` (the default) walks the graph and
applies the same change to everything beneath it. Pass `cascade=false` to touch
exactly the one document.

Two things it deliberately will not do:

- **It will not pass on access you were lent.** A referenced resource you can
  read but do not own is left alone and returned in the response's `skipped`
  list — with its name only if you may view it. A group's `HUMAN` members are
  people, not configuration, and are never followed into the cascade.
- **It will not share more than 500 resources from one root.** A cyclic or
  generated config cannot turn one share into unbounded write amplification; the
  cut-off is logged.

**Sharing a lot at once is what team spaces are for.** Rather than sharing
twenty agents with the same five people, move them into a team space (or
create them there) — everyone in the Keycloak group then has edit access, and
people joining the group get it without anyone re-sharing.

### Finding people: the user directory

A grant is stored against a **principal** — the stable id the identity provider
puts in the token. People are not addressed that way, so EDDI records every
user who signs in (principal, display name, username, email, whether the
provider **verified** that email, and teams) and resolves a share against it:

1. an exact principal,
2. else a username, refused if two accounts share it,
3. else an email address — **verified ones only**.

A name that matches nobody is refused with a message saying the person has to
sign in once first, rather than storing a grant that reaches no one — which is
what sharing with an email address used to do. An unverified email is never a
way to find somebody: whoever can set their own address could otherwise collect
shares meant for someone else.

**An address is never guessed between two people.** A sign-in name is chosen by its
owner and can be spelled like somebody else's email address. So a bare address that
is one account's principal or username *and* another account's verified email is
refused, and the message names both as `user:<principal>`. Writing `user:<principal>`
means exactly that account, so picking one of the two from the message works.

`GET /workspaces/directory?q=&limit=` (default 10, at most 25) powers the share box's suggestions. The share
dialog labels each grant with the person's name, and flags grants that match no
recorded user (typically ones made before the directory existed) so an owner can
remove them. The directory is covered by GDPR erasure and export. Set
`eddi.workspaces.directory.enabled=false` to take shares exactly as typed.

The directory holds everybody who ever signed in, chat-only users included, so
its search is deliberately narrow:

- **It is off unless workspaces are enforced.** Left unset,
  `eddi.workspaces.directory.enabled` follows `eddi.workspaces.enabled`; set it
  to `true` explicitly to keep a directory without enforcement.
- **People are searched from three characters on.** Shorter queries offer only
  the caller's own teams.
- **A non-administrator is offered only their own teams and the people who share
  one of them.** Other people and teams are still reachable by typing their
  exact username, verified email or `team:<name>`; they are just not suggested.
  `eddi-admin` is offered every recorded person and team.
- **An email address is shown only to an administrator or to somebody who shares
  a team with that person** — in suggestions and in a resource's grant list.
  Anyone else sees the username. A username that is itself an address counts
  as one: it is never used as a person's label, and as the secondary line it
  follows the same rule as the email. (The principal is the id a grant is
  stored under, so where the identity provider uses the address as the
  principal, the grant's `subject` carries it regardless — see
  [the token must name the user](security.md#the-token-must-name-the-user) for
  the `principal-claim` setting that avoids this.)
- **Teams are what the token carried at the person's last recorded sign-in.**
  The directory is refreshed from the token about every ten minutes while
  someone is signed in; a person removed from a team keeps that membership in
  the directory — and stays suggested to their former teammates — until they
  next sign in, or until `eddi.workspaces.directory.stale-after` passes (below).
  GDPR erasure removes an entry outright.

#### Stale entries (`stale-after`)

EDDI has no signal from the identity provider when somebody leaves a team; it
only sees their next token. `eddi.workspaces.directory.stale-after` bounds how
long an old token's teams are believed. It takes a duration (`90d`, `P90D`,
`2160h`). **Unset — the default — means never**, which is the behaviour before
the property existed.

A person whose last recorded sign-in is older than the window counts as a member
of **no** team in the directory:

- they are no longer suggested to non-administrators in the share box — the team-scoped
  search applies the window in the database query
  (`IUserDirectoryStore.searchWithinTeams`), so a page of results is never
  filled with people who are then dropped;
- their email address is no longer shown to former teammates, in suggestions or
  in a resource's grant list — those see the username, like anybody outside the
  team.

The boundary is inclusive: somebody seen exactly `stale-after` ago still counts.

**The entry is hidden, not deleted.** Their next sign-in re-records it from the
token they then carry and refreshes `lastSeen`: they come back for the teams
that token still lists — not for one they have since left. Another EDDI
instance may keep showing its cached copy of the entry in grant lists for up to
two minutes. Meanwhile a share typed by
their exact username or verified email still resolves to them, their grants
still show their name, and a grant to them is not flagged as "matches no
recorded user".

**Grants are not affected.** Whether somebody can reach a resource is decided
against their *live* token on every request, never against the directory: a
person with a stale entry keeps every grant their token still qualifies for,
and a removed team member loses team access as soon as the token they present
no longer carries the team, whether or not a window is set.

**Administrators still see everybody.** `eddi-admin`'s search is not windowed
and shows a stale person exactly as before — with their email, unless
`expose-email` is off — since the directory is theirs to manage. Stale entries
are not marked as such in the suggestions.

The window is honoured from one hour up: `lastSeen` is refreshed only about
every ten minutes while somebody is active, so a shorter value would hide
people who are signed in right now. A shorter positive value is raised to an
hour, one longer than a century is lowered to a century (the cutoff would
otherwise fall outside what the database can store), and a zero or negative one
is read as "never" — each with a warning in the log.

Not covered by the window: the team-member lists used to fan out
[notifications](#notifications-and-access-requests) and to warn that a shared-with team has no
recorded members, and the team names an administrator is offered — these still
read every recorded entry. Re-validating membership against the identity
provider itself (SCIM, or a back-channel query) would remove the need for a
window altogether; it is future work.

### Where new resources land

A new resource is filed in the first of:

1. the space named by the request's `X-EDDI-Space` header — the Manager sends
   the workspace currently in view, and says so in the workspace switcher
   ("New items are created in …");
2. the deployment's default team ([runtime setting](#runtime-settings)) — for
   members of that team only;
3. the creator's personal space.

A default team never files somebody's work in a team they are not in: their
work would otherwise be readable and editable by people they never chose to
share it with.

A header naming none of the caller's spaces is refused with 403 before
anything is created. The value must be one of the ids `GET /workspaces` lists,
exactly: it is compared case-sensitively (group names are case-sensitive) and
only surrounding whitespace is ignored, so `TEAM:engineering` or
`team:engineering/` is refused as well. The refusal quotes the value received.

### Notifications and access requests

A share tells the recipient: it lands in their notifications (the bell in the
Manager), with a link straight to the resource — or to its chat, when the share
is `USE`. Following a link to something you cannot open shows a **Request
access** panel instead of an error; the request reaches the owner's
notifications, and they grant it in one click.

The request endpoint never reveals whether the resource exists or who owns it:
an id matching nothing, an id that names something other than configuration (a
conversation), and a repeat of a request still waiting for the owner, are all
answered exactly like a delivered request (`SENT`). The only other
answer, `ALREADY_HAS_ACCESS`, is given only to someone who can already open the
resource. A person may make 20 requests a day, whether or not they reach
anybody, so probing ids is bounded too.

A recipient's inbox is trimmed to their newest 200 notifications, and to the
last 90 days, whenever a new one arrives for them. An erasure request removes
every notification that names the person, at any age.

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/workspaces/notifications?unreadOnly=&limit=` | The caller's notifications, newest first (`limit` default 50, at most 200). |
| `GET` | `/workspaces/notifications/count` | `{"unread": n}` — cheap enough to poll. |
| `POST` | `/workspaces/notifications/read` | Mark `{"ids": [...]}` read, or all of them with `{}`. |

---

## Asking what applies to you

A client cannot work out whether workspaces are enforced by looking at the data.
Ownership is recorded whenever authentication is on — deliberately, so
attribution accumulates before you flip enforcement — and a deployment with the
feature *off* returns descriptors that look exactly like one where everything
predates ownership. So the server says.

```bash
curl -H "Authorization: Bearer $TOKEN" "$EDDI/workspaces"
```

```json
{
  "enabled": true,
  "principal": "alice@example.com",
  "defaultSpace": "user:alice@example.com",
  "spaces": [
    { "id": "user:alice@example.com", "kind": "personal", "label": "alice@example.com" },
    { "id": "team:engineering", "kind": "team", "label": "engineering" }
  ],
  "seesEverything": false
}
```

`principal` is the value stamped as `ownerId` — compare against it, not against
a display name from the token; the two need not match. Space `id`s are opaque:
they carry escaping a client must not re-derive, and one built differently
selects a workspace matching nothing rather than failing. `label` is the decoded
form, for display only.

It answers only for the caller, and takes no principal parameter, so it cannot
be used to enumerate somebody else's group membership.

Listings accept the ids it returns:

```bash
curl -H "Authorization: Bearer $TOKEN"   "$EDDI/agentstore/agents/descriptors?space=team:engineering"
```

`space` is a **narrowing only** — asking for a space you cannot reach returns
nothing rather than granting it, and it narrows an administrator's view too. It
is a query parameter rather than a client-side filter because page 2 of
"everything" is not page 2 of "this space".

`ownership=mine` narrows to what the caller owns, and `ownership=shared` to what
somebody else owns and the caller can reach — the Manager's **Shared with me**.
Both combine with `space`. Descriptors carry a read-only `ownerName`, the
owner's display name from the directory, so a row can say who shared it.

### What a listing tells a client it may do

Every descriptor a listing returns carries `callerLevel` — `USE`, `VIEW`,
`EDIT` or `OWN` — describing what **the caller who asked** may do with that
resource.

```json
{ "name": "Support Agent", "ownerId": "alice@example.com",
  "spaceId": "team:engineering", "visibility": "space", "callerLevel": "USE" }
```

It is per-request, not per-resource: the same document serialises differently
for two people. A client needs it because nothing else in the payload answers
the question — the grant list is disclosed to the owner only, so a recipient
otherwise cannot tell an agent they may edit from one they may only talk to, and
the alternative is offering every action and letting the server refuse.

Three properties are worth knowing:

- **Absent when enforcement is off.** Everyone may do everything then, so a
  level would be true and useless. Omitting it keeps a listing byte-identical to
  a deployment that has never heard of workspaces.
- **Never stored.** A value stamped for one caller would be wrong for every
  other, so the persistence mapper drops it — not by convention, but by a
  registered Jackson mix-in, because several paths read a descriptor and write
  it back.
- **Never accepted.** It is read-only on the wire, so nothing a client sends can
  assert its own access level.

---

## What changes for users when you enable it

- **Listings** show only what the caller owns, shares a space with, has been
  granted, or that is published. Filtering happens in the query, so paging stays
  correct.
- **Reading, editing and deleting** a resource by id is checked even when the id
  is guessed or pasted.
- **Deploy and undeploy** require `EDIT`. Previously any editor could take down
  any colleague's live agent.
- **Starting a conversation** requires `USE`. An anonymous caller on the public
  production endpoints therefore reaches **published agents only**.
- **Every turn of an existing conversation** re-checks `USE` on its agent — `say`,
  its streaming twin, a rerun, MCP `talk_to_agent` and `chat_with_agent` on an
  existing conversation. Revoking a share or making an agent private stops the
  owner's *next message*, not only their next conversation. (Up to 6.5 only the
  start was checked.) A HITL resume runs the rest of a turn, so an owner who
  decides their own pause (REST `resume`, MCP `resume_conversation`) passes the
  same check; admins and `eddi-approver`s decide by their role.
- **Schedules and group membership** are checked when they are *authored*:
  creating or re-pointing one at an agent requires `USE` on that agent — for a
  group, on every member, the moderator and the facilitator, and again when a
  group is duplicated. A facilitator's `RECRUIT` move is checked against the
  discussion owner the way the `recruit_agent` tool is. The fire (or the group's
  member turn) runs system-initiated and is deliberately not re-checked — the vet
  happens where the human is.
- **Workflow references** are checked when a workflow is created, updated or
  duplicated: every configuration a step names (`config.uri`, and each
  extension's — a parser's dictionaries, for instance) requires `VIEW`, and an
  agent or group a step names requires `USE`. An update need not re-justify a
  reference the stored version already had. Without this, a workflow could point
  at another space's private LLM or RAG configuration by id and read it back
  through an export of the caller's own agent.
- **Agent triggers** (managed-agent intents) require `EDIT` on every agent the
  trigger routes to — the agents it routes to now *and*, for an update, the ones
  it routed to before — to create, re-point or delete one. A trigger has no owner
  of its own, and re-pointing an intent hands every conversation it routes to a
  different agent: that is a change to how those agents are reached, not a use
  of them. (Up to 6.5 the bar was `USE`, so anybody an agent had been shared with
  for chatting could aim another team's intent at their own agent.) A `PUT` must
  name the intent it addresses, or none; renaming is a create plus a delete.
- **Deployment and capability listings** (`GET /deploymentstore/deployments`,
  `GET /capabilities`, `GET /administration/{env}/deploymentstatus/{agentId}`)
  answer only for agents the caller may `USE`, like the deployment-status
  listing always did.
- **User memories recalled for a group** (`…/visible?groupId=`, MCP
  `get_visible_memories`) require `USE` on each group named. With workspaces
  off they require that the caller takes part in the group — started a
  discussion of it or is one of its `HUMAN` members — because a group id also
  admits the team-owned `group:<id>` lessons a RETRO writes.
- **The OpenAI-compatible `/v1` API** serves **published agents only** under
  enforcement, and lists only those. It authenticates with one shared key and
  takes the user id from a header, so there is no verified principal to scope
  to — honouring that self-asserted id would let a single leaked key reach any
  user's private agents.

- **Exporting** an agent requires `VIEW` on it. Export reads the agent *and*
  every configuration it references, so leaving it ungated would have been a
  complete read of any agent by id.
- **Duplicating** a resource produces a copy owned by whoever duplicated it, in
  their space, at `space` visibility — never a copy filed under the original
  owner's name.
- **Importing** a ZIP files everything under the importing user. A ZIP's
  descriptors are treated as untrusted for ownership: an archive cannot decide
  who owns a resource on your deployment, publish it, or grant access to
  somebody. Exported ZIPs likewise carry no owner, space, visibility or grants,
  so they do not disclose your principal and team names to whoever receives them.

That "starting a conversation" line is the change most likely to surprise: an
agent created after enforcement is on is not public until somebody publishes it.
Agents that predate ownership stay reachable under `legacy-visibility=shared`, so
switching the feature on does not silently take an existing public bot offline.

### The Platform Operator

The Operator works with workspaces, but two things must be true.

**1. It must authenticate as the chatting user.** Set its auth mode to
`caller-identity`, so its tools send `Bearer ${caller:token}`. Then every action
it takes runs with the real user's permissions: it lists what they can see,
edits what they may edit, and anything it creates is owned by them. In `none`
mode its tool calls carry no credentials and get 401 as soon as OIDC is on —
before workspaces enter the picture at all.

**2. The Operator agent itself must be reachable by everyone who uses it.** It
is provisioned by whoever activates it, so under enforcement it would land in
*that person's* space and every other user would get 403 when they opened the
drawer. Activation therefore sets it to `internal`: everyone signed in may chat
with it, nobody else may read its configuration, and anonymous callers are
refused. If that fails (an older server, say), activation still succeeds and the
share dialog on the agent does the same by hand.

To limit it to one team instead, set it back to `space` and share it at `USE`:
`POST .../shares?subject=team:staff&level=USE&cascade=true`.

The same applies to any agent meant to serve a whole deployment rather than one
person — `internal` is usually the right visibility, `published` only when
anonymous visitors must reach it too.

### Secrets and variables that belong to a space

The vault and the global variables are deployment-wide, so under enforcement
**writing a global variable is administrator-only** (reading stays open to
editors), and an editor could never store their own LLM key at all. Each space
now has a tenant of its own in both, managed by its members without an
administrator — in the Manager's **Workspaces** page, or:

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/spacestore/tenant?space=` | The tenant id to use in references. |
| `GET` / `PUT` / `DELETE` | `/spacestore/secrets[/{key}]?space=` | A space's secrets. Values are write-only. A create under `enforce` carries `allowedAgents` and `allowedHosts` (`["*"]` for "any"), as on [the tenant vault](secrets-vault.md#required-on-a-create). |
| `GET` / `PUT` / `DELETE` | `/spacestore/variables[/{key}]?space=` | A space's variables. |

Space ids are opaque and may contain `%` — a group `a|b` is `team:a%7Cb` — so
`space` is sent URL-encoded, exactly as `GET /workspaces` lists it
(`encodeURIComponent(id)`, here `team%3Aa%257Cb`). Sent raw, the id is decoded
once on the way in, arrives as `team:a|b`, and is refused with 403: it matches
none of the caller's spaces.

Agents reference them explicitly: `${vault:<tenant>/openai-key}` and
`${vars:<tenant>/model}`, where every response names the tenant. Membership is
what authorizes, and it is checked where a human acts: **deploying an agent that
references a space's tenant requires the deployer to be a member of that
space**, so somebody lent edit access to your agent cannot point it at your
team's key and deploy it.

The same holds for the two kinds of configuration the server runs later without
an agent and without a caller to ask:

- **A knowledge base** — creating, updating or duplicating one that names a
  space's secret or variable needs membership of that space. A stored one that a
  non-member deletes is deleted without its vector store being opened; the answer
  says what is left there ([rag.md](rag.md#configuration-management)).
- **A channel integration** — creating, updating or duplicating one whose
  `platformConfig` names a space's secret (a Slack `botToken` or `signingSecret`,
  a webhook's signing secret) needs membership of that space. The document is
  judged as it is sent, so a non-member cannot save an unrelated edit to an
  integration that holds such a reference either. `platformConfig.connection` is
  not judged this way: a shared connection is governed by use access.

Each refusal is a `403` that names every space concerned and who can help: a
member of the space, or an administrator, who is exempt. Integrations and
knowledge bases stored before this rule are not re-checked; review them for
`${vault:<tenant>/…}` references to spaces their owners do not belong to.

**Connections.** Deploying an agent also needs use access to every connection its
configuration names, see
[connections.md](connections.md#naming-a-connection-is-using-it).

**A reference is never assembled from pieces.** Variables resolve before
vault, connection and caller references, and a variable can be edited after an
agent is deployed. So a variable that holds a reference must hold all of it —
`${vault:<tenant>/key}` as its entire value — and a reference that only appears
once variables are joined (`"${vau"` + `"lt:t.finance…/key}"`, or `${` in the
configuration followed by a variable) is refused wherever it is resolved, and
refused at deploy. Separately, only an administrator may store a variable whose
value is a vault or connection reference at all, in a space or deployment-wide.

**Sub-agents and team keys.** An agent that creates a sub-agent for the person
chatting (`create_sub_agent`) makes that person its owner. A sub-agent that
inherits the parent's `${vault:<team tenant>/…}` key can therefore only be
deployed when that person is a member of the team — otherwise they could
repoint the sub-agent they own and read the team's key. Give such agents a key
of their own, or keep sub-agent creation to team members.

**GDPR.** An erasure removes the secrets and variables in the person's own
space, and an export lists them — secrets by name and date, never by value. A
team's secrets and variables belong to the team and are left alone.

Tenant ids read as `u.<name>.<hash>` or `t.<team>.<hash>`, where the hash is 64
bits of the exact space id: the readable part can coincide for two spaces, the
hash in practice cannot.

### Conversation review

Conversations stay private to the person chatting — the agent's owner cannot
read them. The exceptions:

- **An administrator.** `eddi-admin` passes the same owner-or-admin check as the
  owner, on every conversation, whether or not the agent opted in to review, and
  is not limited to the dialogue as a reviewer is.
- **Conversation review**, when the agent opts in — described below.
- **[Sampled audit](hitl-oversight.md#sampled-audit)**, when the agent's
  `hitlConfig.oversight.sampledAudit` has a rule. It opens no conversation, but
  a sample shows one tool call of it: the tool, the secret-redacted arguments,
  the conversation id and, with `includeResult`, what the tool returned. What a
  person typed is often in there. Samples are read by administrators, by the
  people who may edit the agent, and by every `eddi-approver` — for all agents,
  whatever the workspaces say. `conversationReview` is not needed for it.
- **Single values the agent's maintainers asked for.** An
  [`OUTPUT_MATCH` alert](alerts.md) with `includeValue` holds the value it
  matched, and the Agent Health [sessions export](agent-health.md) the business
  references (`externalRefs`) of a session. Both follow conversation review: a
  value from a turn's output or actions needs that turn to be reviewable, and a
  conversation property — which does not say which turn set it — needs **every**
  turn of the conversation to be. That does not cover long-term memory: a
  long-term property saved in an earlier conversation, also one on a version
  without review, is loaded when a new conversation starts. If every turn of the
  new one is reviewable, an alert or the export can show the saved value.
- **A rating's comment**, which the person writes
  [to the team running the agent](conversation-ratings.md).

The chat notice below names conversation review and sampled audit, each when the
deployed version has it. It speaks for the agent the person is talking to only:
when that agent [delegates](group-conversations.md) to another one,
review and sampling configured on the other agent apply to the delegated
conversation, and nothing announces them. Say so in the first agent's `notice` or
greeting.

An agent can opt in to review:

```json
"conversationReview": { "enabled": true, "notice": "The support team may read this conversation to improve the agent." }
```

Then the people who maintain the agent may read its conversations: they hold an
authoring role (`eddi-admin` or `eddi-editor`) and, with workspaces enforced,
`EDIT` on the agent as well. Membership of the agent's team space alone is not
enough — a team space grants `EDIT` to every member whatever their role, and a
chat-only `eddi-user`, viewer or approver in it does not review. They may
**only read** them — and only the dialogue: the simple log
(`/conversationstore/conversations/simple/{id}`), without the detailed view and
without the conversation's properties, which carry the person's long-term
memory from other conversations. The raw memory document stays owner-only.
Each review read is logged naming the reader.

The opt-in is per version, and it is applied **turn by turn**: a version that did
not opt in grants nothing, whatever later versions say. A conversation can
[follow its agent to a newer version](deployment-management-of-agents.md), so one
conversation may hold both kinds of turn. A reviewer then sees only the turns
that ran on a version with review enabled:

- Every step records the version that ran it. A step that records none (older
  than 6.5), or whose version's configuration can no longer be read, is withheld.
  So is a step that was run again on a reviewing version after it was written to
  one without review (or to one nobody recorded), and the message a conversation
  moved on: the person wrote it while still talking to the older version.
- A conversation is listed, and can be opened from a rating, only when it has at
  least one reviewable turn. When others are withheld, its row has no title — the
  title is written from the conversation — and counts only the turns the reviewer
  can open.
- Withheld turns leave nothing behind in the read: no undone turns, no pending
  approval, no share of the cost. The response says how many there were
  (`withheldStepCount`) and where the shown ones stood (`reviewedStepIndexes`).
  What a reviewable answer itself says is shown
  as it was given, even where it refers to an earlier turn.

Every chat window — the Manager and the Chat UI — shows the notice before the
first message (without a custom `notice`, a default sentence), from
`GET /agents/{agentId}/profile`, which anybody who may chat with the agent can
read.

**What the server cannot know** is when somebody has seen the notice. After the
message a conversation moved on, its turns are reviewable, even if they were
typed in a chat window that has been open since before and has not read the
profile again. That includes a message undone and typed again after the move, or
edited in the chat window: it is a later turn. Slack, Teams, `/v1` and MCP never show the notice at all. Before
switching review on for an agent in use, tell its users another way, or save the
version as not compatible: open conversations then stay on the old one. For the
channels without a notice, say it in the agent's greeting.

`GET /agents/{agentId}/usage` (`VIEW` on the agent) answers how many
conversations an agent has had, how many are active and how many distinct
people started them — without reading any of them.

### Runtime settings

`default-space` and `legacy-visibility` can be changed without a restart by an
administrator, in the Manager's **Workspaces** page or with
`GET` / `PUT /workspaces/settings`. Every setting reports where its value comes
from:

- **`PINNED`** — the property is set in the configuration, and the API refuses
  to change it. Unset the property to hand it over to runtime control.
- **`STORED`** — changed at runtime; kept in the database.
- **`DEFAULT`** — neither.

Changes reach every node within seconds. A stored `legacy-visibility` other than
`shared` or `admin-only` — the API refuses one, so only a direct database edit
can store it — is ignored: the default applies, the setting reports `DEFAULT`,
and a single `WARN` names the value.

### Resources that predate ownership

A resource created before ownership was recorded has a descriptor with no owner
and no space. Under `legacy-visibility=shared` every user may **read, use, edit
and deploy** it, so an upgrade hides nothing and stops no one's work. Nobody but
an administrator **owns** it: deleting it, sharing it or revoking a share,
changing its visibility (publishing it) and moving it to another space all need
`OWN`, so a non-admin is refused them and the Manager does not offer them. Its
grant list is shown only to an administrator or a user granted `OWN`: anyone else reading its
sharing state gets an answer with an empty grant list. An absent owner is not a grant of ownership; otherwise any
user could publish a colleague's pre-upgrade agent to anonymous callers, or move
it into their own space and so take it from everyone else.

An explicit share still counts in full: a user granted `OWN` on a legacy
resource holds it. To hand a resource over for good, assign an owner with
`PUT /descriptorstore/descriptors/{id}/shares/owner`.

### Resources with no descriptor at all

A few creation paths produce no descriptor — most notably the setup API, which
reaches the stores over an internal loopback call with no credentials. Those
resources have no recorded owner, and EDDI cannot invent one.

They stay **readable and usable** under `legacy-visibility=shared`, so nothing
breaks. They are **not** editable, deletable, deployable or shareable by
non-admins: an absent record must not grant authority. Each refusal is logged at
`WARN` naming the resource, so the gap is findable. Assign an owner with the
ownership-transfer endpoint to close it.

**MCP inherits it where it shares the beans.** Tools that hold an injected
`IRest*Store` — the agent store in `McpConversationTools`, the group store in
`McpGroupTools`, agent administration in `McpAdminTools` — call the same objects
in-process and are checked identically. Tools that resolve a store through
`IRestInterfaceFactory` make a **loopback HTTP call** instead, so the endpoint's
own checks apply to a request that carries no credentials. That is a
pre-existing limitation of EDDI's internal loopback calls (they already fail
under `authorization.enabled=true`), not something workspaces introduce.

**The engine deliberately does not inherit it.** A conversation turn runs under
the chatting user's identity, and requiring them to own the agent's
configuration would break every shared agent.

---

## Upgrading an existing deployment

1. Deploy the release. `WorkspaceAccessIndexMigration` runs once at startup and
   stamps every existing descriptor as legacy. It **does not invent owners** —
   attribution cannot be reconstructed after the fact, and a confident wrong
   answer is worse than an honest "unowned".
2. Leave `eddi.workspaces.enabled=false`. New resources are attributed to their
   creators from this point on.
3. Check the owners look right.
4. Set `eddi.workspaces.enabled=true`. Pre-existing resources stay readable and
   editable by everyone, but deleting, sharing, publishing or moving one is
   admin-only until it has an owner — see
   [Resources that predate ownership](#resources-that-predate-ownership).
5. Assign owners to the pre-existing resources with the ownership-transfer
   endpoint, then optionally move to `legacy-visibility=admin-only`.

Rolling back is setting the flag to `false`. The recorded ownership is inert
while enforcement is off, with one exception: **sharing writes** (grant, revoke,
publish, move to a space) stay the owner's or an administrator's in both states.
The sharing state written while enforcement is off is recorded and becomes
authoritative the moment it is switched on. Decided by the off-state "everyone
may do everything", any editor could otherwise grant themselves ownership of
somebody else's resource before the switch and keep it afterwards. A resource
without an owner stays the administrator's to share, as under enforcement.

Releases before 6.8 did not apply that rule while enforcement was off, and
grants written then are kept as they are. Before switching enforcement on in a
deployment that ran one, read the grant list of the resources that matter
(`GET /descriptorstore/descriptors/{id}/shares`). `grantedBy` tells you which
grants to look at, not which to revoke. A grant made by the resource's owner or
by an administrator stands. A grant made by anybody else is not wrong for that
alone: a user who was explicitly granted `OWN` may share, so what they granted
while they held it is valid. For each such grant, establish whether its grantor
held `OWN` on the resource when the grant was made (an `OWN` grant to them in
the same list, with an earlier `grantedOn`), and revoke it only if they did
not. Where the list cannot show that any more, because the grantor's own grant
was revoked since, ask the owner before removing anything. Check the visibility
and the space of those resources too.
