import { describe, it, expect } from "vitest";
import {
  READ_ENDPOINTS,
  WRITE_ENDPOINTS,
  endpointsForScope,
  buildEndpointFilter,
  buildToolApprovals,
  parseEndpoint,
  isWriteScopeAvailable,
  grantsWriteCapability,
  grantsAgentCreation,
  grantsAgentModification,
  grantsAgentCascade,
  grantsKnowledgeBaseReads,
  grantsIngestionStatusReads,
  grantsIngestionRunReads,
  grantsIngestionFileReads,
  grantsVectorSpaceReads,
  grantsReembed,
  grantsKnowledgeBaseAuthoring,
  grantsKnowledgeBaseBinding,
  grantsRatingReads,
  grantsAlertReads,
  grantsModelPriceReads,
  grantsTeamHandoffReads,
  grantsTeamBudgetReads,
  grantsOversightReads,
  grantedPatchEndpoints,
  grantsCredentialSafeEdits,
} from "../tool-scopes";

describe("tool-scopes", () => {
  describe("the allow-list itself", () => {
    it("only contains GET endpoints", () => {
      const nonRead = READ_ENDPOINTS.filter((e) => !e.startsWith("GET "));
      expect(nonRead).toEqual([]);
    });

    it("contains only well-formed 'METHOD /path' entries", () => {
      for (const entry of READ_ENDPOINTS) {
        expect(parseEndpoint(entry), `malformed: ${entry}`).not.toBeNull();
      }
    });

    it("has no duplicates", () => {
      expect(new Set(READ_ENDPOINTS).size).toBe(READ_ENDPOINTS.length);
    });

    it("keeps OpenAPI path templates intact", () => {
      // The backend matches the filter against spec path templates verbatim, so
      // a substituted value (e.g. /agents/123) would silently bind no tool.
      expect(READ_ENDPOINTS).toContain("GET /agentstore/agents/{id}");

      // No entry may carry a concrete id where the spec has a placeholder.
      const looksSubstituted = READ_ENDPOINTS.filter((e) =>
        /\/(\d+|[0-9a-f]{18,})(\/|$)/.test(e),
      );
      expect(looksSubstituted).toEqual([]);
    });

    it("includes the by-id and status reads its starter prompts need", () => {
      // Descriptors alone cannot diagnose a failing deployment.
      expect(READ_ENDPOINTS).toContain(
        "GET /administration/{environment}/deploymentstatus/{agentId}",
      );
      expect(READ_ENDPOINTS).toContain("GET /administration/logs");
    });

    it("can look up which EDDI build is running", () => {
      expect(READ_ENDPOINTS).toContain("GET /administration/version");
    });

    it("never reaches the branding API, in either scope (white-label plan R9)", () => {
      // A brand change is seen by every user at once and is one click on the
      // Admin → Branding page; the prompt sends the admin there instead. This
      // covers the reads too — the theme ZIP included — and the public assets.
      for (const scope of ["read_only", "read_write"] as const) {
        const granted = endpointsForScope(scope).filter((e) => /\/branding(\/|$)/.test(e));
        expect(granted, scope).toEqual([]);
      }
    });

    it("can see the schedule it might later be asked to disable", () => {
      // WRITE_ENDPOINTS can bind /disable without this — but an operator that
      // cannot list schedules would recommend disabling one it cannot name.
      expect(READ_ENDPOINTS).toContain("GET /schedulestore/schedules");
    });

    it("can read a workflow's step list — the only way to learn an extension's id and version", () => {
      // Every workflow-extension URI (e.g. eddi://ai.labs.llm/llmstore/llms/{id}?version=N)
      // is only ever discovered by reading the workflow that references it; every
      // by-id read below requires a version, so without this no authoring read
      // or write is reachable at all.
      expect(READ_ENDPOINTS).toContain("GET /workflowstore/workflows/{id}");
    });

    it("can read a specific group in detail, not just its descriptor", () => {
      expect(READ_ENDPOINTS).toContain("GET /groupstore/groups/{id}");
    });

    it("can inspect a knowledge base by name, by id, and check an ingestion run", () => {
      // The descriptor listing is the only path from a name ("the FinanzDash
      // Manual KB") to the id the by-id read needs; the ingestion status is how
      // "are the documents actually in there?" gets answered without a write.
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/descriptors");
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/{id}");
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/{id}/ingestion/{ingestionId}/status");
    });

    it("can read a source's run history and files — what actually answers 'did it land?'", () => {
      // The status read above needs an id only a direct ingest call returns;
      // configured sources are answered by their runs and (uploads) their files.
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/{id}/sources/{sourceId}/runs");
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/{id}/sources/{sourceId}/files");
      expect(grantsIngestionRunReads(READ_ENDPOINTS)).toBe(true);
      expect(grantsIngestionFileReads(READ_ENDPOINTS)).toBe(true);
      expect(grantsIngestionRunReads(["GET /ragstore/rags/{id}"])).toBe(false);
      expect(grantsIngestionFileReads(["GET /ragstore/rags/{id}"])).toBe(false);
    });

    it("can compare a knowledge base's stored and configured embedding space, in both scopes", () => {
      expect(READ_ENDPOINTS).toContain("GET /ragstore/rags/{id}/vector-space");
      expect(grantsVectorSpaceReads(endpointsForScope("read_only"))).toBe(true);
      expect(grantsVectorSpaceReads(endpointsForScope("read_write"))).toBe(true);
      expect(grantsReembed(endpointsForScope("read_write"))).toBe(false);
      expect(grantsVectorSpaceReads(["GET /ragstore/rags/{id}"])).toBe(false);
      expect(grantsKnowledgeBaseAuthoring(["POST /ragstore/rags/{id}/reembed"])).toBe(true);
    });

    it("never grants a source's run, preview, upload, file delete, purge or a re-embed", () => {
      // Each of those rewrites what every agent using the knowledge base
      // retrieves (or spends embedding money) — ingestion stays reads only.
      const all = endpointsForScope("read_write");
      for (const verb of [
        "POST /ragstore/rags/{id}/sources/{sourceId}/run",
        "POST /ragstore/rags/{id}/sources/{sourceId}/preview",
        "POST /ragstore/rags/{id}/sources/{sourceId}/files",
        "DELETE /ragstore/rags/{id}/sources/{sourceId}/files/{fileId}",
        "DELETE /ragstore/rags/{id}/sources/{sourceId}/documents",
        "POST /ragstore/rags/{id}/reembed",
      ]) {
        expect(all, verb).not.toContain(verb);
      }
    });

    it("can connect an existing knowledge base only with the reads and BOTH authoring writes", () => {
      expect(grantsKnowledgeBaseBinding(endpointsForScope("read_write"))).toBe(true);
      expect(grantsKnowledgeBaseBinding(endpointsForScope("read_only"))).toBe(false);
      const withoutLlmPut = endpointsForScope("read_write").filter((e) => e !== "PUT /llmstore/llms/{id}");
      expect(grantsKnowledgeBaseBinding(withoutLlmPut)).toBe(false);
      const withoutReads = endpointsForScope("read_write").filter((e) => e !== "GET /ragstore/rags/descriptors");
      expect(grantsKnowledgeBaseBinding(withoutReads)).toBe(false);
    });

    it("cannot change a knowledge base or ingest into one", () => {
      // `planning/operator-write-scope-plan.md` §5 excludes the ingest verb by
      // name; create/update are excluded for the same reason as every other
      // store that was never argued through.
      const ragWrites = WRITE_ENDPOINTS.filter((e) => e.includes("/ragstore/"));
      expect(ragWrites).toEqual([]);
      expect(grantsKnowledgeBaseAuthoring(endpointsForScope("read_write"))).toBe(false);
    });

    it("reports knowledge-base reads only when BOTH halves are granted", () => {
      expect(grantsKnowledgeBaseReads(endpointsForScope("read_only"))).toBe(true);
      expect(grantsKnowledgeBaseReads(["GET /ragstore/rags/{id}"])).toBe(false);
      expect(grantsKnowledgeBaseReads(["GET /ragstore/rags/descriptors"])).toBe(false);
    });

    it("counts every RAG authoring route, duplicate included", () => {
      // `POST /ragstore/rags/{id}` is duplicateRag — a copy is a new knowledge
      // base. Missing it would make the prompt tell an operator that CAN create
      // one that it cannot.
      for (const write of [
        "PUT /ragstore/rags/{id}",
        "POST /ragstore/rags",
        "POST /ragstore/rags/{id}",
        "POST /ragstore/rags/{id}/ingest",
      ]) {
        expect(grantsKnowledgeBaseAuthoring([...READ_ENDPOINTS, write]), write).toBe(true);
      }
      expect(grantsKnowledgeBaseAuthoring(READ_ENDPOINTS)).toBe(false);
    });

    it("tracks the ingestion-status read on its own endpoint", () => {
      // Deliberately NOT folded into grantsKnowledgeBaseReads: the two config
      // reads are a complete capability without it, so requiring all three
      // would drop the whole section on a deployment missing just this one.
      // One predicate per claim is what keeps the prompt honest either way.
      expect(grantsIngestionStatusReads(endpointsForScope("read_only"))).toBe(true);
      expect(
        grantsIngestionStatusReads(["GET /ragstore/rags/descriptors", "GET /ragstore/rags/{id}"]),
      ).toBe(false);
    });

    it("has a by-id read for every workflow-extension store it can also write", () => {
      // A PUT requires the resource's current version; a POST that duplicates
      // or extends one requires reading it first. Write access without a
      // matching read would be unusable, not just incomplete.
      // Whole-document PUTs only. A sub-resource action like
      // `PUT /agentstore/agents/{id}/updateResourceUri` is not a store and has
      // no by-id read of its own — its prerequisite read is the agent document,
      // which is asserted separately above.
      const writeStores = WRITE_ENDPOINTS.filter((e) => /^PUT \/\S+\/\{id\}$/.test(e)).map((e) =>
        e.replace(/^PUT \//, "").replace(/\/\{id\}$/, ""),
      );
      for (const store of writeStores) {
        expect(READ_ENDPOINTS, `missing a by-id read for ${store}`).toContain(`GET /${store}/{id}`);
      }
    });
  });

  describe("write scope", () => {
    it("is exactly the curated entries — narrow verbs, not a resource-level grant", () => {
      // Pinned deliberately, not just "non-empty": each entry is chosen so an
      // approved-but-wrong call is small and reversible, or (the authoring
      // entries) cannot touch the document that gates it (see the doc comment
      // on WRITE_ENDPOINTS for why each one, and why not PUT /agentstore/agents,
      // PUT /groupstore/groups/{id}, schedule creation, or any DELETE). A silent
      // addition here is exactly as dangerous as a silent removal from an
      // allow-list — this test catches either direction.
      expect(WRITE_ENDPOINTS).toEqual([
        // Test-drive. Writes by METHOD only — they create a conversation and a
        // message, never a configuration change. Here rather than in
        // READ_ENDPOINTS because grantsWriteCapability keys off the method, and
        // a POST among the reads flipped read_only into the write branch of the
        // safety preamble. `/resume`, `/state`, `/cancel` and `/endConversation`
        // are excluded on purpose — see TEST_DRIVE_WRITES.
        "POST /agents/{agentId}/start",
        "POST /agents/{conversationId}",
        "POST /groups/{groupId}/conversations",
        "PATCH /descriptorstore/descriptors/{id}",
        "POST /administration/{environment}/deploy/{agentId}",
        "POST /administration/{environment}/undeploy/{agentId}",
        "POST /agenttests/runs",
        "POST /agenttests/runs/{runId}/cancel",
        "POST /schedulestore/schedules/{scheduleId}/disable",
        "POST /groupstore/groups",
        "POST /administration/agents/setup",
        "POST /administration/agents/setup-api",
        "PUT /workflowstore/workflows/{id}",
        "POST /workflowstore/workflows",
        "PUT /agentstore/agents/{id}/updateResourceUri",
        "POST /agentstore/agents/{id}/cascade",
        "PUT /llmstore/llms/{id}",
        "POST /llmstore/llms",
        "PUT /rulestore/rulesets/{id}",
        "POST /rulestore/rulesets",
        "PUT /outputstore/outputsets/{id}",
        "POST /outputstore/outputsets",
        "PUT /propertysetterstore/propertysetters/{id}",
        "POST /propertysetterstore/propertysetters",
        "PUT /dictionarystore/dictionaries/{id}",
        "POST /dictionarystore/dictionaries",
        "PUT /apicallstore/apicalls/{id}",
        "POST /apicallstore/apicalls",
        "PUT /mcpcallsstore/mcpcalls/{id}",
        "POST /mcpcallsstore/mcpcalls",
        // Credential-safe partial edits (RFC 6902): the stores whose documents hold
        // ${vault:…} references, which a full PUT cannot round-trip.
        "PATCH /llmstore/llms/{id}",
        "PATCH /apicallstore/apicalls/{id}",
        "PATCH /mcpcallsstore/mcpcalls/{id}",
        // Agent Health profile (H4): a re-banding, undone by putting back the
        // profile read before. Never its DELETE, never a report-link write.
        "PUT /agents/{agentId}/health/profile",
        // The one channelstore write: an email integration's sender lists, with
        // expectedVersion, confirmOpen and an audit entry (email plan v3 §5.4).
        "POST /channelstore/channels/{id}/email-senders",
      ]);
    });

    it("writes an email integration's sender lists, and nothing else of any channel integration", () => {
      const channelWrites = WRITE_ENDPOINTS.filter((e) => e.includes("/channelstore/"));
      expect(channelWrites).toEqual(["POST /channelstore/channels/{id}/email-senders"]);
      expect(READ_ENDPOINTS).toContain("GET /channelstore/channels/{id}/email-senders");
      // Sender roles are readable; their PUT is not a write the operator holds.
      expect(READ_ENDPOINTS).toContain("GET /channelstore/channels/{id}/email-roles");
      expect(WRITE_ENDPOINTS).not.toContain("PUT /channelstore/channels/{id}/email-roles");
      // So are the send-out settings: their PUT can widen who an agent may mail.
      expect(READ_ENDPOINTS).toContain("GET /channelstore/channels/{id}/email-send-out");
      expect(WRITE_ENDPOINTS).not.toContain("PUT /channelstore/channels/{id}/email-send-out");
      // The whole document, read by an admin, holds any plaintext credential as stored.
      expect(READ_ENDPOINTS).not.toContain("GET /channelstore/channels/{id}");
      // Source watch and evidence sheets: reads only.
      expect(READ_ENDPOINTS).toContain("GET /channelstore/channels/{id}/watch/status");
      expect(READ_ENDPOINTS).toContain("GET /channelstore/channels/{id}/watch/items");
      expect(READ_ENDPOINTS).toContain("GET /groupstore/groups/{groupId}/evidence");
      expect(READ_ENDPOINTS).toContain("GET /groupstore/groups/{groupId}/evidence/{sheetId}");
      const granted = [...READ_ENDPOINTS, ...WRITE_ENDPOINTS];
      expect(granted.filter((e) => /watch\/(preview|poll)|redeliver/.test(e))).toEqual([]);
      expect(granted.filter((e) => e.includes("/evidence") && !e.startsWith("GET "))).toEqual([]);
    });

    it("never creates or revokes an owner report link, and never deletes a health profile", () => {
      expect(WRITE_ENDPOINTS).not.toContain("POST /agents/{agentId}/health/reports");
      expect(WRITE_ENDPOINTS).not.toContain("DELETE /agents/{agentId}/health/reports/{id}");
      expect(WRITE_ENDPOINTS).not.toContain("DELETE /agents/{agentId}/health/profile");
      expect(READ_ENDPOINTS).toContain("GET /agents/{agentId}/health/reports");
      expect(READ_ENDPOINTS).not.toContain("GET /health/reports/{token}");
    });

    it("can create a group but never update, duplicate or delete one", () => {
      // Create is the only group verb where the generated tool's whole-document
      // body is reviewable: there is no prior version, so the approver reads the
      // document rather than diffing one they cannot see.
      expect(WRITE_ENDPOINTS).toContain("POST /groupstore/groups");
      expect(WRITE_ENDPOINTS).not.toContain("PUT /groupstore/groups/{id}");
      expect(WRITE_ENDPOINTS).not.toContain("POST /groupstore/groups/{id}");
      expect(WRITE_ENDPOINTS).not.toContain("DELETE /groupstore/groups/{id}");
    });

    it("grants the repoint hop, without which every other authoring write is a silent no-op", () => {
      // EDDI never mutates in place: editing a rule set makes rules K+1, and the
      // deployed agent still references workflow M -> rules K. Without this the
      // change is real, dormant, and reads back as success.
      expect(WRITE_ENDPOINTS).toContain("PUT /agentstore/agents/{id}/updateResourceUri");
    });

    it("grants the repoint hop but NOT a full agent-document write", () => {
      // The distinction the whole exclusion rests on: updateResourceUri consumes
      // text/plain and its body is one bare URI, so it structurally cannot carry
      // a hitlConfig. A full PUT can, and stays out.
      expect(WRITE_ENDPOINTS).not.toContain("PUT /agentstore/agents/{id}");
      expect(WRITE_ENDPOINTS).not.toContain("POST /agentstore/agents");
      // Both agent-store writes are pointer changes: a bare URI, or a list of
      // {oldUri, newUri} pairs. Neither has a field that could carry a document.
      const agentWrites = WRITE_ENDPOINTS.filter((e) => e.includes("/agentstore/"));
      expect(agentWrites).toEqual([
        "PUT /agentstore/agents/{id}/updateResourceUri",
        "POST /agentstore/agents/{id}/cascade",
      ]);
    });

    it("grants the one-pass cascade as a gated write, and the predicate that lets the prompt name it follows the grant", () => {
      expect(WRITE_ENDPOINTS).toContain("POST /agentstore/agents/{id}/cascade");
      // POST, so `buildToolApprovals`' `http.post:*` gates it the moment it is
      // allow-listed — there is no separate list to forget to update.
      expect(buildToolApprovals().requireApproval).toContain("http.post:*");
      expect(buildToolApprovals().exempt).not.toContain("http.post:*");
      expect(grantsAgentCascade(endpointsForScope("read_write"))).toBe(true);
      // Not a read, and not in a read-only operator.
      expect(READ_ENDPOINTS).not.toContain("POST /agentstore/agents/{id}/cascade");
      expect(grantsAgentCascade(endpointsForScope("read_only"))).toBe(false);
      expect(grantsAgentCascade(["PUT /agentstore/agents/{id}/updateResourceUri"])).toBe(false);
    });

    it("can create a whole new agent (both shapes), but never touch an existing agent's own document", () => {
      // setup and setup-api build a new AgentConfiguration from nothing, so
      // "does this body carry a real gate" needs no prior version to compare
      // against — escalation-flags.ts's agentCreatedWithoutGate answers it. A
      // PUT to an existing agent has no such answer available (see the doc
      // comment on WRITE_ENDPOINTS), so that stays out categorically.
      expect(WRITE_ENDPOINTS).toContain("POST /administration/agents/setup");
      expect(WRITE_ENDPOINTS).toContain("POST /administration/agents/setup-api");
      // The only agent-store writes are the pointer changes, asserted above.
      const fullDocumentWrites = WRITE_ENDPOINTS.filter(
        (e) => e.includes("/agentstore/") && !e.endsWith("/updateResourceUri") && !e.endsWith("/cascade"),
      );
      expect(fullDocumentWrites).toEqual([]);
    });

    it("authors every workflow-extension store that cannot carry a gate", () => {
      // "Modify an agent" in practice: behavior rules, outputs, slot-filling,
      // dictionaries, HTTP and MCP tool wiring, and the pipeline that runs
      // them. Every one of these documents was checked field-by-field against
      // the backend model — none carries a hitlConfig or any other gate field.
      for (const store of [
        "rulestore/rulesets",
        "outputstore/outputsets",
        "propertysetterstore/propertysetters",
        "dictionarystore/dictionaries",
        "apicallstore/apicalls",
        "mcpcallsstore/mcpcalls",
        "workflowstore/workflows",
      ]) {
        expect(WRITE_ENDPOINTS).toContain(`PUT /${store}/{id}`);
        expect(WRITE_ENDPOINTS).toContain(`POST /${store}`);
      }
    });

    it("grants the llmstore WRITE only in the create/update shapes the gate guard covers", () => {
      // LlmConfiguration.Task.toolApprovals fully REPLACES the agent-level
      // hitlConfig.toolApprovals (LlmTask.java: task.getToolApprovals() != null
      // ? task.getToolApprovals() : <agent>), so this is the ONE writable store
      // whose document can carry a gate. It is bound only because gate-guard.ts
      // hard-refuses any llmstore write carrying that field — the two must
      // change together, which is what this test pins.
      expect(WRITE_ENDPOINTS).toContain("PUT /llmstore/llms/{id}");
      expect(WRITE_ENDPOINTS).toContain("POST /llmstore/llms");
      // Still no DELETE and no duplicate-by-id, same as every other store.
      expect(WRITE_ENDPOINTS.filter((e) => e.includes("/llmstore/")).sort()).toEqual([
        "PATCH /llmstore/llms/{id}",
        "POST /llmstore/llms",
        "PUT /llmstore/llms/{id}",
      ]);
    });

    it("still READS llmstore, which every write of it depends on", () => {
      // A whole-document PUT needs the current document first — the operator
      // has to read a prompt before it can change one word of it.
      expect(READ_ENDPOINTS).toContain("GET /llmstore/llms/{id}");
    });

    it("never contains a read verb", () => {
      // The gate classifies by HTTP method (GET exempt, everything else
      // required). A mutating GET in this list would sail through ungated.
      const looksLikeARead = WRITE_ENDPOINTS.filter((e) => e.startsWith("GET "));
      expect(looksLikeARead).toEqual([]);
    });

    it("never contains DELETE — no undo exists in any of these stores", () => {
      expect(WRITE_ENDPOINTS.filter((e) => e.startsWith("DELETE "))).toEqual([]);
    });

    it("deploy is paired with undeploy — no rollback would be worse than useless", () => {
      expect(WRITE_ENDPOINTS).toContain("POST /administration/{environment}/deploy/{agentId}");
      expect(WRITE_ENDPOINTS).toContain("POST /administration/{environment}/undeploy/{agentId}");
    });

    it.each([
      // The one pair of documents anywhere in this list that carry their own
      // gate — see the doc comment on WRITE_ENDPOINTS for why a create can be
      // checked (escalation-flags.ts) but a full-document update cannot.
      "PUT /agentstore/agents/{id}",
      "POST /agentstore/agents",
      "PUT /groupstore/groups/{id}",
      "POST /groupstore/groups/{id}",
      // Attacker persistence: a scheduled turn has no human present, so an
      // approval prompt covering these would never actually appear.
      "POST /schedulestore/schedules",
      "POST /schedulestore/schedules/{scheduleId}/enable",
      "POST /schedulestore/schedules/{scheduleId}/fire",
    ])("excludes %s — a full-document write or attacker persistence", (excluded) => {
      expect(WRITE_ENDPOINTS).not.toContain(excluded);
    });

    it("never grants setup-api sync — one call rewrites an existing agent's whole toolset", () => {
      // Re-sync regenerates an agent's tools from a spec the caller supplies; like
      // setup-api's dryRun (hidden from the OpenAPI schema the operator's tools are
      // generated from), it is an integrator's tool, not the operator's.
      const all = [...READ_ENDPOINTS, ...WRITE_ENDPOINTS];
      expect(all.filter((e) => e.includes("/setup-api/sync"))).toEqual([]);
      expect(all.filter((e) => e.includes("{agentId}/setup-api"))).toEqual([]);
    });

    it("is offered now that WRITE_ENDPOINTS is populated", () => {
      // The seam no longer gates on a previously verified gate or auth mode —
      // activation itself proves the gate about the agent it actually creates
      // (verifyGateInstalled read-back + the write canary's enforced rollback),
      // which is strictly stronger than a precondition remembered from a
      // predecessor. The only remaining fact is that there is something to
      // grant at all.
      expect(isWriteScopeAvailable()).toBe(true);
    });

    it("read_write grants exactly READ_ENDPOINTS plus WRITE_ENDPOINTS, in that order", () => {
      expect(endpointsForScope("read_write")).toEqual([...READ_ENDPOINTS, ...WRITE_ENDPOINTS]);
    });

    it("read_only grants no write endpoint, however isWriteScopeAvailable resolves", () => {
      // isWriteScopeAvailable gates OFFERING read_write; it must never leak into
      // what read_only itself is provisioned with.
      for (const write of WRITE_ENDPOINTS) {
        expect(endpointsForScope("read_only")).not.toContain(write);
      }
    });
  });

  describe("buildToolApprovals", () => {
    it("gates every write method and exempts reads", () => {
      const config = buildToolApprovals();
      expect(config.requireApproval).toEqual(
        expect.arrayContaining(["http.post:*", "http.put:*", "http.patch:*", "http.delete:*"]),
      );
      expect(config.exempt).toEqual(["http.get:*"]);
    });

    it("never allows AUTO_APPROVE", () => {
      expect(buildToolApprovals().timeoutPolicy).toBe("WAIT_INDEFINITELY");
    });

    it("is the same shape whatever the caller asks for — read_write reuses it unchanged", () => {
      // buildToolApprovals takes no scope parameter on purpose: the gate must not
      // need updating the day WRITE_ENDPOINTS stops being empty.
      expect(buildToolApprovals()).toEqual(buildToolApprovals());
    });
  });

  describe("buildEndpointFilter", () => {
    it("produces the comma-separated wire format the backend splits on", () => {
      const filter = buildEndpointFilter("read_only");
      expect(filter.split(", ")).toEqual([...READ_ENDPOINTS]);
    });

    it("names every allow-listed endpoint", () => {
      const filter = buildEndpointFilter("read_only");
      for (const entry of READ_ENDPOINTS) {
        expect(filter).toContain(entry);
      }
    });
  });

  describe("parseEndpoint", () => {
    it("splits method and path", () => {
      expect(parseEndpoint("GET /administration/logs")).toEqual({
        method: "GET",
        path: "/administration/logs",
      });
    });

    it("keeps parameter placeholders", () => {
      expect(parseEndpoint("GET /auditstore/agent/{agentId}")?.path).toBe(
        "/auditstore/agent/{agentId}",
      );
    });

    it("rejects malformed entries", () => {
      expect(parseEndpoint("/no-method")).toBeNull();
      expect(parseEndpoint("get /lowercase-method")).toBeNull();
      expect(parseEndpoint("GET no-leading-slash")).toBeNull();
    });
  });

  describe("grantsWriteCapability", () => {
    it("is false for a set of reads", () => {
      expect(grantsWriteCapability(READ_ENDPOINTS)).toBe(false);
    });

    it("is false for an empty set", () => {
      expect(grantsWriteCapability([])).toBe(false);
    });

    it.each(["POST", "PUT", "PATCH", "DELETE"])("is true for a single %s", (method) => {
      expect(grantsWriteCapability([...READ_ENDPOINTS, `${method} /agentstore/agents`])).toBe(true);
    });

    it("fails safe on an entry it cannot parse", () => {
      // An unparseable entry cannot be shown to be a read, so it counts as a
      // write. Being needlessly cautious is recoverable; describing an agent as
      // read-only while it holds a write tool is not.
      expect(grantsWriteCapability(["garbage"])).toBe(true);
      expect(grantsWriteCapability(["get /lowercase"])).toBe(true);
    });

    it("fails safe on a method nobody updated it for", () => {
      expect(grantsWriteCapability(["PURGE /somewhere"])).toBe(true);
    });

    it("agrees with the resolved read_write endpoint set now that it grants writes", () => {
      // Pairs with the prompt test of the same invariant: the scope is an
      // intent, the resolved endpoint set is the fact — and now that
      // WRITE_ENDPOINTS is populated, the fact for read_write is "yes".
      expect(grantsWriteCapability(endpointsForScope("read_write"))).toBe(true);
    });

    it("still reports no write capability for read_only", () => {
      expect(grantsWriteCapability(endpointsForScope("read_only"))).toBe(false);
    });
  });

  describe("grantsAgentCreation", () => {
    it("is true once either creation endpoint is granted", () => {
      expect(grantsAgentCreation(["POST /administration/agents/setup"])).toBe(true);
      expect(grantsAgentCreation(["POST /administration/agents/setup-api"])).toBe(true);
    });

    it("is false for an unrelated write, including a deploy", () => {
      expect(
        grantsAgentCreation(["POST /administration/production/deploy/{agentId}"]),
      ).toBe(false);
    });

    it("does not match on a substring of the administration path", () => {
      // /administration/ also holds deploy, undeploy, logs, and quotas.
      expect(grantsAgentCreation(["GET /administration/logs"])).toBe(false);
      expect(grantsAgentCreation(["GET /administration/quotas"])).toBe(false);
    });

    it("agrees with the real read_write endpoint set", () => {
      expect(grantsAgentCreation(endpointsForScope("read_write"))).toBe(true);
      expect(grantsAgentCreation(endpointsForScope("read_only"))).toBe(false);
    });
  });

  describe("credential-safe edits (PATCH)", () => {
    const PATCHES = [
      "PATCH /llmstore/llms/{id}",
      "PATCH /apicallstore/apicalls/{id}",
      "PATCH /mcpcallsstore/mcpcalls/{id}",
    ];

    it("grants a PATCH on exactly the stores whose documents hold credential references", () => {
      const granted = WRITE_ENDPOINTS.filter((e) => e.startsWith("PATCH /") && !e.includes("descriptorstore"));
      expect(granted).toEqual(PATCHES);
    });

    it("every patchable store is also writable and readable — a patch is applied to a document the operator can read", () => {
      for (const entry of PATCHES) {
        const store = entry.replace(/^PATCH \//, "").replace(/\/\{id\}$/, "");
        expect(WRITE_ENDPOINTS, store).toContain(`PUT /${store}/{id}`);
        expect(READ_ENDPOINTS, store).toContain(`GET /${store}/{id}`);
      }
    });

    it("keeps the full-document PUT — it still works for documents with no reference", () => {
      for (const entry of PATCHES) {
        expect(WRITE_ENDPOINTS).toContain(entry.replace("PATCH", "PUT"));
      }
    });

    it("never PATCHes a store that cannot carry a reference, or one that is not granted at all", () => {
      for (const store of ["rulestore/rulesets", "outputstore/outputsets", "propertysetterstore/propertysetters", "dictionarystore/dictionaries"]) {
        expect(WRITE_ENDPOINTS).not.toContain(`PATCH /${store}/{id}`);
      }
      expect(WRITE_ENDPOINTS.filter((e) => e.includes("/ragstore/"))).toEqual([]);
      expect(WRITE_ENDPOINTS).not.toContain("PATCH /agentstore/agents/{id}");
      expect(WRITE_ENDPOINTS).not.toContain("PATCH /groupstore/groups/{id}");
    });

    it("is gated like every other write — http.patch is among the patterns that require approval", () => {
      expect(buildToolApprovals().requireApproval).toContain("http.patch:*");
    });

    it("reports exactly the granted PATCH endpoints, in a stable order", () => {
      expect(grantedPatchEndpoints(endpointsForScope("read_write"))).toEqual(PATCHES);
      expect(grantedPatchEndpoints(endpointsForScope("read_only"))).toEqual([]);
      expect(grantedPatchEndpoints([...READ_ENDPOINTS, "PATCH /mcpcallsstore/mcpcalls/{id}"])).toEqual([
        "PATCH /mcpcallsstore/mcpcalls/{id}",
      ]);
      // The descriptor metadata PATCH is a different verb with a different body.
      expect(grantsCredentialSafeEdits(["PATCH /descriptorstore/descriptors/{id}"])).toBe(false);
      expect(grantsCredentialSafeEdits(endpointsForScope("read_write"))).toBe(true);
    });
  });

  describe("grantsAgentModification", () => {
    it("is true once any writable workflow-extension store's update verb is granted", () => {
      for (const entry of [
        "PUT /workflowstore/workflows/{id}",
        "PUT /rulestore/rulesets/{id}",
        "PUT /outputstore/outputsets/{id}",
        "PUT /propertysetterstore/propertysetters/{id}",
        "PUT /dictionarystore/dictionaries/{id}",
        "PUT /apicallstore/apicalls/{id}",
        "PUT /mcpcallsstore/mcpcalls/{id}",
      ]) {
        expect(grantsAgentModification([entry]), entry).toBe(true);
      }
    });

    it("is true for an llmstore write — editing a prompt or model IS modifying the agent", () => {
      // Reads the writable list, so this tracks WRITABLE_EXTENSION_STORES
      // rather than restating it. It flipped to true when llmstore became
      // writable behind gate-guard.ts.
      expect(grantsAgentModification(["PUT /llmstore/llms/{id}"])).toBe(true);
    });

    it("is false for the corresponding create verb alone — creating is not modifying", () => {
      expect(grantsAgentModification(["POST /rulestore/rulesets"])).toBe(false);
    });

    it("is false for an unrelated write, including a deploy", () => {
      expect(
        grantsAgentModification(["POST /administration/production/deploy/{agentId}"]),
      ).toBe(false);
    });

    it("agrees with the real read_write endpoint set", () => {
      expect(grantsAgentModification(endpointsForScope("read_write"))).toBe(true);
      expect(grantsAgentModification(endpointsForScope("read_only"))).toBe(false);
    });
  });
});

describe("conversation ratings", () => {
  it("grants the three rating reads in both scopes", () => {
    for (const scope of ["read_only", "read_write"] as const) {
      const endpoints = endpointsForScope(scope);
      expect(endpoints).toEqual(
        expect.arrayContaining(["GET /ratings", "GET /ratings/summary", "GET /ratings/attention-count"]),
      );
      expect(grantsRatingReads(endpoints)).toBe(true);
    }
  });

  it("grants no rating triage and no export — reviewing stays a human action", () => {
    const all = endpointsForScope("read_write");
    expect(all).not.toContain("PATCH /ratings/{ratingId}");
    expect(all).not.toContain("POST /ratings/review");
    expect(all).not.toContain("GET /ratings/export");
    expect(all.filter((e) => e.includes("/ratings") && !e.startsWith("GET "))).toEqual([]);
  });

  it("needs all three reads before the prompt may describe them", () => {
    expect(grantsRatingReads(["GET /ratings", "GET /ratings/summary"])).toBe(false);
    expect(grantsRatingReads(["GET /ratings/summary", "GET /ratings/attention-count"])).toBe(false);
    expect(grantsRatingReads(["GET /ratings", "GET /ratings/attention-count"])).toBe(false);
  });
});

describe("alerts", () => {
  const READS = ["GET /alerts/events", "GET /alerts/events/unacknowledged-count", "GET /alerts/rules", "GET /alerts/rules/{ruleId}"];

  it("grants the alert reads in both scopes", () => {
    for (const scope of ["read_only", "read_write"] as const) {
      const endpoints = endpointsForScope(scope);
      expect(endpoints).toEqual(expect.arrayContaining(READS));
      expect(grantsAlertReads(endpoints)).toBe(true);
    }
  });

  it("grants no acknowledgement, retry, test send or rule write — they act for a human or send real messages", () => {
    const all = endpointsForScope("read_write");
    expect(all.filter((e) => e.includes("/alerts") && !e.startsWith("GET "))).toEqual([]);
  });

  it("needs every read before the prompt may describe them", () => {
    for (const missing of READS) {
      expect(grantsAlertReads(READS.filter((e) => e !== missing))).toBe(false);
    }
  });
});

/**
 * The four 6.7 read surfaces: each is granted in both scopes, each keeps every
 * write (and the content-carrying reads) out, and each prompt predicate needs
 * every read its section names.
 */
describe.each([
  {
    area: "model prices",
    reads: ["GET /administration/model-prices", "GET /administration/model-prices/resolve", "GET /administration/model-prices/unpriced"],
    grants: grantsModelPriceReads,
    // a price is a budget lever; the reference list only serves an edit
    excluded: ["PUT /administration/model-prices", "GET /administration/model-prices/reference"],
    prefix: "/administration/model-prices",
  },
  {
    area: "team handoff intake",
    reads: ["GET /groupstore/groups/{groupId}/workspace/handoffs"],
    grants: grantsTeamHandoffReads,
    // an intake decision is a person's
    excluded: [
      "POST /groupstore/groups/{groupId}/workspace/handoffs/{handoffId}/accept",
      "POST /groupstore/groups/{groupId}/workspace/handoffs/{handoffId}/decline",
      "DELETE /groupstore/groups/{groupId}/workspace/backlog/{taskId}",
    ],
    prefix: "/groupstore/groups/{groupId}/workspace",
  },
  {
    area: "team budgets",
    reads: [
      "GET /groupstore/groups/{groupId}/budget",
      "GET /groupstore/groups/{groupId}/budget/history",
      "GET /administration/team-budgets",
    ],
    grants: grantsTeamBudgetReads,
    // money moves stay with the administrator
    excluded: ["PUT /groupstore/groups/{groupId}/budget/current-month", "POST /administration/team-budgets/transfers"],
    prefix: "/budget",
  },
  {
    area: "HITL oversight",
    reads: ["GET /hitl/analytics/summary", "GET /hitl/autonomy", "GET /hitl/autonomy/{agentId}/category", "GET /hitl/samples/pending-count"],
    grants: grantsOversightReads,
    // samples carry users' tool arguments; decision rows name conversations and
    // deciders; every write is evidence or ungating
    excluded: [
      "GET /hitl/samples",
      "GET /hitl/samples/{sampleId}",
      "GET /hitl/analytics/decisions",
      "PATCH /hitl/samples/{sampleId}",
      "POST /hitl/autonomy/{agentId}/apply",
      "POST /hitl/autonomy/{agentId}/dismiss",
      "POST /hitl/autonomy/{agentId}/suspend",
      "POST /hitl/autonomy/{agentId}/lift",
      "POST /hitl/analytics/rebuild",
    ],
    prefix: "/hitl/",
  },
])("$area", ({ reads, grants, excluded, prefix }) => {
  it("grants the reads in both scopes, as reads", () => {
    for (const scope of ["read_only", "read_write"] as const) {
      const endpoints = endpointsForScope(scope);
      expect(endpoints).toEqual(expect.arrayContaining(reads));
      expect(grants(endpoints)).toBe(true);
    }
    for (const read of reads) {
      expect(READ_ENDPOINTS).toContain(read);
      expect(WRITE_ENDPOINTS).not.toContain(read);
    }
  });

  it("grants none of the deliberately excluded endpoints, and no write under the area at all", () => {
    const all = endpointsForScope("read_write");
    for (const entry of excluded) {
      expect(all, entry).not.toContain(entry);
    }
    expect(all.filter((e) => e.includes(prefix) && !e.startsWith("GET "))).toEqual([]);
  });

  it("needs every read before the prompt may describe them", () => {
    for (const missing of reads) {
      expect(grants(reads.filter((e) => e !== missing))).toBe(false);
    }
  });
});

describe("document library", () => {
  it("grants the two listings in both scopes, and nothing else under the area", () => {
    for (const scope of ["read_only", "read_write"] as const) {
      expect(endpointsForScope(scope).filter((e) => e.includes("/documentlibrary"))).toEqual([
        "GET /documentlibrary/documents",
        "GET /documentlibrary/documents/{ref}",
      ]);
    }
  });
});
