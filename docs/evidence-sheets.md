# Evidence sheets

An **evidence sheet** is a list of claims a team stands behind, each with the
sources it came from. A sheet belongs to a group and stays after the discussion
that wrote it has ended. Other teams can be allowed to read it and to say which
claims they used. When a claim they used changes, they get a task.

## What is on a sheet

- A title, a status (`OPEN` or `CLOSED`) and a version that moves when a claim is
  added or changed.
- Claims. The engine numbers them (`c1`, `c2`, ...). Each has a text (up to 1000
  characters), a status (`UNVERIFIED`, `CONFIRMED`, `DISPUTED` or `RETRACTED`),
  an optional note and one to ten sources.
- Sources. Each has a web address (`http`/`https`) or a reference to a document,
  a publisher, a kind (`PRIMARY`, `SECONDARY` or `SIGNAL`), an optional
  publication date and an excerpt of up to 500 characters.
- Usage records: which group used which claims, and for what piece of work.

A sheet holds up to 200 claims, and a group up to 100 sheets. The sheet limit is
checked before creating, so two writers at the same moment can go one over.

## What the engine does not check

- It checks that a source is **named**, not that the source says what the claim
  says, or that the address exists. `CONFIRMED` means someone set it, nothing more.
- It does not know whether an agent actually opened a source. Each source carries
  `fetched` and `retrievedAt`, and both are always `null` (unknown) for now. No
  model and no API call can set them.
- Excerpts and claim texts are whatever the writer put there. Treat them like
  any other text from outside.

## Turning it on

Add `evidenceConfig` to the group. Without it, or with `allowEvidenceTools`
false, the members do not get the tools at all.

```json
{
  "name": "Research desk",
  "members": [{ "agentId": "<researcher-agent-id>", "displayName": "Researcher", "speakingOrder": 1 }],
  "moderatorAgentId": "<editor-agent-id>",
  "evidenceConfig": {
    "allowEvidenceTools": true,
    "sharedWith": ["<newsroom-group-id>"],
    "readFrom": []
  }
}
```

The member agent also needs `enableBuiltInTools: true` on its LLM task. If the
task has a `builtInToolsWhitelist`, it must contain `evidence`.

| Field | Meaning | Default |
| --- | --- | --- |
| `allowEvidenceTools` | Members get the tools during this group's discussions | `false` |
| `sharedWith` | Exact group ids that may read this team's sheets | none |
| `readFrom` | Group ids whose sheets this team wants to read | none |

Another team can read a sheet only when **both** sides agree: the owner lists the
reader in `sharedWith` and the reader lists the owner in `readFrom`. There are no
wildcards, and up to 20 ids per list. Removing either entry stops the access.

## Tools

| Tool | What it does |
| --- | --- |
| `createEvidenceSheet(title)` | Starts a sheet for this group |
| `listEvidenceSheets()` | This group's sheets and the ones shared with it |
| `readEvidenceSheet(sheetId, fromClaim)` | Claims and sources, 40 claims at a time |
| `addClaim(sheetId, text, sources, status, note)` | Owner only |
| `updateClaim(sheetId, claimId, expectedVersion, text, status, sources, note)` | Owner only; refused if the sheet moved on since `expectedVersion` |
| `useClaims(sheetId, claimIds, readVersion, reference)` | Records that a piece of work uses these claims, as read in `readVersion`; refused if one of them changed its text or status since |

The group a sheet belongs to comes from the running discussion, never from a tool
argument. One agent turn may make 30 writes and create 3 sheets.

## Corrections

When a claim somebody uses changes its text, or becomes `DISPUTED` or
`RETRACTED`, the engine files one task for each using group on its backlog, as a
[cross-team handoff](team-handoff.md) with trigger `CORRECTION` from the owning
group. The owning group gets none: instead, the reply to the change (and
`ownWorkToCheck` in the REST answer) names up to 10 pieces of its own work that
use the claim, for whoever made the change to act on.

Access is checked again when the correction is made. A group that may no longer
read the sheet is still told that a claim it used in that work changed, without
the sheet's title, the claim text or the note.

A discussion that works a handed-off task keeps the chain of teams it passed
through, so a correction is refused (and noted on the usage) rather than sent
back to a team already in the chain or past the handoff hop limit. A change a
person makes starts a new chain.

The receiving team decides whether it takes such tasks: its
`handoffConfig.accept.from` must list `group:<owner-group-id>`. If it does not,
or the task cannot be filed, the claim is still updated and the outcome is kept
on the usage record (`notices`). The receiving side's daily handoff limits apply.

A correction quotes claim text that an agent wrote. A person's status change has
no signing agent behind it, so where a member of the receiving team
[requires peer verification](agent-signing.md), its task goes to the intake
inbox for a person to accept, even under `intake: AUTO`.

If the server stops between saving the change and filing the task, that task is
not filed later.

## People

| Request | Access to the group |
| --- | --- |
| `GET /groupstore/groups/{groupId}/evidence` | view |
| `GET /groupstore/groups/{groupId}/evidence/{sheetId}` | view |
| `PUT /groupstore/groups/{groupId}/evidence/{sheetId}/claims/{claimId}/status` | edit |
| `DELETE /groupstore/groups/{groupId}/evidence/{sheetId}` | edit |

These requests also need the `eddi-admin` or `eddi-editor` role. The access to the
group is checked only with `eddi.workspaces.enabled=true`; it is off by default, and
then every editor can read, change and delete the sheets of every group (see
[Workspaces](workspaces.md)).

The tools act for the group, not for the person in the discussion. Anyone who may
start a discussion with the group can, through its members, have sheets read, written
or retracted, and can see what a member quotes from a sheet another group shares.
Turn on `allowEvidenceTools` only for groups whose users may do that.

The status request takes `{"status": "RETRACTED", "note": "...", "expectedVersion": 4}`;
`note` and `expectedVersion` are optional.

An [approval card](hitl-approval-context.md) can show the group's own newest
sheets as `group.evidence` (5 sheets, 50 claims each).

## Deleting and privacy

- Deleting a discussion keeps the sheets.
- Permanently deleting the owning group deletes them, right after the group
  itself, so a refused or failed delete keeps them. If the sheets cannot be
  removed, the request answers `500` although the group is gone: repeat the same
  permanent delete, with the same version number, to remove them. A discussion
  still running for a deleted group (permanently or not) cannot create or change a sheet.
- Each sheet records the user whose discussion created it. A
  [GDPR erasure](gdpr-compliance.md) of that user deletes those sheets **whole**,
  including claims other people's discussions added, and a data export lists them.
  A discussion that was running when the erasure started cannot create a sheet
  afterwards.

## Known limits

- The Platform Operator is not given the evidence
  endpoints, but it can read a team's handoff intake inbox, and a correction task
  waiting there quotes the sheet title, the claim before and after, and the note.

## Metrics

`eddi_evidence_tool_total{operation,outcome}` and
`eddi_evidence_correction_total{outcome}`; see [metrics](metrics.md).

## Not there yet

Nothing sets a sheet to `CLOSED` (a closed sheet refuses every write). The
Manager shows a team's sheets read-only on the team's workspace page; setting a
claim's status and deleting a sheet are done through the requests above.
