/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup;

import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.SyncMapping;
import ai.labs.eddi.backup.model.SyncRequest;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.InputStream;
import java.util.List;

/**
 * @author ginccc
 */
@Path("backup/import")
@Tag(name = "Operations / Backup", description = "Import and export agents as zip files")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestImportService {

    /**
     * Text of the {@code compatible} parameter of every endpoint that writes a new
     * version over an existing agent.
     */
    String COMPATIBLE_DESCRIPTION = "Whether the agent version this writes is compatible with the one it replaces, exactly "
            + "as for a normal agent save. When true, conversations running on the previous version switch to the new "
            + "one on their next turn once it is deployed; when false (the default) the new version is a breaking change "
            + "and they stay on the version they started on. Tick it for a promotion only when the change cannot break "
            + "a conversation in progress. A target whose current version predates compatibility generations starts a "
            + "chain either way, so its running conversations stay. Has no effect when a new agent is created, or when "
            + "nothing is written.";

    /**
     * Text of the {@code allowIncomplete} parameter of the endpoints that create an
     * agent from an archive.
     */
    String ALLOW_INCOMPLETE_DESCRIPTION = "Create only. By default an archive whose workflow names a configuration the "
            + "archive does not contain (a missing LLM, behavior, output ... file) is refused with 422 and nothing is "
            + "written, because dropping the step would create an agent that deploys and then cannot answer. Set true "
            + "to import it anyway: the steps that cannot be resolved are dropped and listed in the 201 body, and the "
            + "result is an incomplete agent that must be completed before it is deployed. Has no effect on merge or upgrade.";

    @POST
    @Consumes("application/zip")
    @Operation(description = "Import an agent from a zip file. "
            + "strategy=create (default) always creates new resources. "
            + "strategy=merge looks up existing resources by origin ID and updates them. "
            + "strategy=upgrade syncs content into the targetAgentId by structural matching, and requires it. "
            + "An unknown strategy, or upgrade without targetAgentId, is a 400. "
            + "An archive containing no agent configuration file, or more than one, is a 400. "
            + "Agent files named <id>.agent.json (v6) and <id>.bot.json (v5) are both accepted, "
            + "as is a v5 <id>.package.json workflow whose step list is keyed packageExtensions. "
            + "Any schedules/ directory in the archive is recreated for the imported agent through the "
            + "ordinary schedule API, so the same rules apply as when creating a schedule by hand: one "
            + "marked as a HITL approval timeout is a 400 for everyone, the agent's USE gate is checked, "
            + "and its cron expression is validated. nextFire is recomputed and agentVersion reset to "
            + "latest. userId belongs to the source deployment and is kept only when it already names the "
            + "importing caller, so an imported schedule otherwise runs as the system scheduler until an "
            + "owner is assigned. With strategy=merge a schedule whose name matches one the target agent "
            + "already has is updated in place rather than duplicated — except the target's HITL approval "
            + "timers, which are never matched — keeping the owner the target had assigned, and the "
            + "overwritten original is written back if the import fails afterwards. Schedule names are not "
            + "unique, so a name carried by more than one schedule on either side is created rather than "
            + "matched — a visible duplicate beats overwriting an arbitrary one of them. "
            + "selectedResources deselects schedules by schedule id like any "
            + "other preview row: it is one flat list over every row, so naming extension ids only "
            + "leaves out every schedule in the archive. The answer then carries "
            + "X-Schedules-Skipped with that count rather than a bare 201. Omit selectedResources to "
            + "import everything. "
            + "The agent's identity (its signing keys) is never taken from the archive: a created agent gets "
            + "none, and a merged one keeps its own. security.signInterAgentMessages is therefore written on "
            + "only where that identity can sign; otherwise it is written off and the answer carries "
            + "X-Agent-Signing-Turned-Off with the reason (an upgrade lists it in the UpgradeResult's warnings). "
            + "An upgrade answers 201 when something was written, 200 when source and target were already "
            + "identical, and 207 Multi-Status when some resources failed — the body is an UpgradeResult "
            + "listing per-resource outcomes. All three are 2xx, so a client must branch on the status "
            + "code rather than on response.ok. "
            + "An upgrade answers 409 when the target agent changed after the check made before the archive's "
            + "connections are imported, and the upgrade sees it before its first write (its own preview, then a "
            + "re-read of the target's version right before that write); no agent, workflow or extension is written, and "
            + "those connections are removed again as far as the rollback can: one another import has meanwhile marked "
            + "as relied on stays. A change landing after that re-read and seen by the agent write's own final read "
            + "of the target version is caught there, and only when the upgrade adopts the source agent's settings: "
            + "the answer is 207 with an agent failure, the connections created stay, snippets created stay, and the "
            + "workflow and extension versions written stay in their stores without the agent referencing them, so a "
            + "retry starts from that partly changed target. When the agent row is SKIP and that final read sees the "
            + "newer version, no settings are written: the newer agent version keeps its own settings and references the "
            + "workflows that are still attached after that check, and no agent failure is recorded (201 unless another resource failed). "
            + "A save landing between that final read and the agent's versioned write — with the agent row SKIP too, "
            + "when attaching the workflows writes a new agent version — makes the write fail instead: the answer is "
            + "an error, not 207, and the connections this import created are rolled back as far as the rollback can: "
            + "workflows the upgrade had already written may reference them, so they and the reliances it recorded stay. "
            + "Any ZIP import answers 409 when a connection the archive carries exists but is being removed again by "
            + "the rollback of another import; a connection an import skipped is marked as relied on, and a rollback "
            + "keeps such a connection instead of removing it. "
            + "compatible (strategy=merge and strategy=upgrade; default false) declares the agent version written "
            + "compatible with the one it replaces, so running conversations follow it. "
            + "A create whose workflow names a configuration the archive does not carry is refused with 422 "
            + "listing every missing reference, and nothing is written; allowIncomplete=true imports it anyway, "
            + "dropping those steps, and the 201 body lists what was dropped. When the import succeeds with "
            + "findings (a dropped step, an LLM config naming an unknown provider or a vault secret this instance "
            + "does not have), the 201 carries X-Import-Warnings with their count and a JSON body with the "
            + "agent's resourceUri, the warnings and the dropped references.")
    Response importAgent(InputStream zippedAgentConfigFiles,
                         @QueryParam("strategy")
                         @DefaultValue("create") String strategy,
                         @QueryParam("selectedResources") String selectedOriginIds,
                         @QueryParam("targetAgentId") String targetAgentId,
                         @QueryParam("workflowOrder") String workflowOrder,
                         @Parameter(name = "compatible", description = COMPATIBLE_DESCRIPTION)
                         @QueryParam("compatible")
                         @DefaultValue("false") Boolean compatible,
                         @Parameter(name = "allowIncomplete", description = ALLOW_INCOMPLETE_DESCRIPTION)
                         @QueryParam("allowIncomplete")
                         @DefaultValue("false") Boolean allowIncomplete);

    /**
     * An import that refuses an incomplete archive: the form callers had before
     * {@code allowIncomplete}.
     */
    default Response importAgent(InputStream zippedAgentConfigFiles, String strategy, String selectedOriginIds, String targetAgentId,
                                 String workflowOrder, Boolean compatible) {
        return importAgent(zippedAgentConfigFiles, strategy, selectedOriginIds, targetAgentId, workflowOrder, compatible, false);
    }

    /**
     * A breaking import: the form callers had before {@code compatible} existed.
     */
    default Response importAgent(InputStream zippedAgentConfigFiles, String strategy, String selectedOriginIds, String targetAgentId,
                                 String workflowOrder) {
        return importAgent(zippedAgentConfigFiles, strategy, selectedOriginIds, targetAgentId, workflowOrder, false, false);
    }

    @POST
    @Path("/preview")
    @Consumes("application/zip")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Preview what an import would do. When targetAgentId is provided, "
            + "uses structural matching with content diffs (upgrade preview). "
            + "Otherwise uses originId matching (merge preview). The answer's conversationImpact says what the "
            + "import would do to the conversations running on the target agent, whether the version it writes is "
            + "declared compatible or not (see the compatible parameter of the import); it is null when the preview "
            + "names no existing agent, would write nothing, or the caller may not see conversation counts.")
    ImportPreview previewImport(InputStream zippedAgentConfigFiles,
                                @QueryParam("targetAgentId") String targetAgentId);

    // ==================== Live Sync Endpoints ====================

    @GET
    @Path("/sync/agents")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "List agents on a remote EDDI instance. "
            + "Used by the UI to populate the source agent picker.")
    List<DocumentDescriptor> listRemoteAgents(@QueryParam("sourceUrl") String sourceUrl,
                                              @HeaderParam("X-Source-Authorization") String sourceAuth);

    @POST
    @Path("/sync/preview")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Preview a single-agent sync from a remote EDDI instance to a local target agent. "
            + "Without targetAgentId, the agent an earlier sync promoted from this source (matched by originId) "
            + "is the target; a new one is created only when there is none, or when createNew=true. More than one "
            + "earlier promotion answers 409 naming them. The answer's conversationImpact says what the sync would do to "
            + "the conversations running on the target, whether the version it writes is declared compatible or not.")
    ImportPreview previewSync(@QueryParam("sourceUrl") String sourceUrl,
                              @QueryParam("sourceAgentId") String sourceAgentId,
                              @QueryParam("sourceAgentVersion") Integer sourceVersion,
                              @QueryParam("targetAgentId") String targetAgentId,
                              @HeaderParam("X-Source-Authorization") String sourceAuth,
                              @QueryParam("createNew") Boolean createNew);

    @POST
    @Path("/sync/preview/batch")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Preview a multi-agent sync from a remote EDDI instance. "
            + "Each mapping specifies a source→target agent pair.")
    List<ImportPreview> previewSyncBatch(@QueryParam("sourceUrl") String sourceUrl,
                                         List<SyncMapping> mappings,
                                         @HeaderParam("X-Source-Authorization") String sourceAuth);

    @POST
    @Path("/sync")
    @Operation(description = "Execute a single-agent sync from a remote EDDI instance to a local target agent. "
            + "Answers 201 when something was written, 200 when source and target were already identical "
            + "(no agent version is burned), and 207 Multi-Status when some resources failed; the body is "
            + "an UpgradeResult listing per-resource outcomes. All three are 2xx, so a client must branch "
            + "on the status code rather than on response.ok. Without targetAgentId the target is found as for "
            + "the preview. selectedResources, when present, must name at least one resource (400 otherwise); "
            + "leave it out to sync everything. A CONFLICT row is written only when named in selectedResources. "
            + "compatible (default false) declares the agent version written compatible with the one it replaces, "
            + "so running conversations follow it. A first promotion (no target on this instance) is a create: "
            + "an archive naming a configuration it does not contain is refused with 422 unless allowIncomplete=true.")
    Response executeSync(@QueryParam("sourceUrl") String sourceUrl,
                         @QueryParam("sourceAgentId") String sourceAgentId,
                         @QueryParam("sourceAgentVersion") Integer sourceVersion,
                         @QueryParam("targetAgentId") String targetAgentId,
                         @QueryParam("selectedResources") String selectedResources,
                         @QueryParam("workflowOrder") String workflowOrder,
                         @HeaderParam("X-Source-Authorization") String sourceAuth,
                         @QueryParam("createNew") Boolean createNew,
                         @Parameter(name = "compatible", description = COMPATIBLE_DESCRIPTION)
                         @QueryParam("compatible")
                         @DefaultValue("false") Boolean compatible,
                         @Parameter(name = "allowIncomplete", description = ALLOW_INCOMPLETE_DESCRIPTION)
                         @QueryParam("allowIncomplete")
                         @DefaultValue("false") Boolean allowIncomplete);

    /** A sync that refuses an incomplete first promotion. */
    default Response executeSync(String sourceUrl, String sourceAgentId, Integer sourceVersion, String targetAgentId,
                                 String selectedResources, String workflowOrder, String sourceAuth, Boolean createNew, Boolean compatible) {
        return executeSync(sourceUrl, sourceAgentId, sourceVersion, targetAgentId, selectedResources, workflowOrder, sourceAuth,
                createNew, compatible, false);
    }

    /** A breaking sync. */
    default Response executeSync(String sourceUrl, String sourceAgentId, Integer sourceVersion, String targetAgentId,
                                 String selectedResources, String workflowOrder, String sourceAuth, Boolean createNew) {
        return executeSync(sourceUrl, sourceAgentId, sourceVersion, targetAgentId, selectedResources, workflowOrder, sourceAuth,
                createNew, false);
    }

    @POST
    @Path("/sync/batch")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Execute a multi-agent sync from a remote EDDI instance. "
            + "Each request specifies a source→target agent pair with selected resources and workflow order. "
            + "The body is one result per request, in request order, each carrying either an UpgradeResult "
            + "or the error that stopped it: 200 when all succeeded, 207 Multi-Status when some failed, "
            + "500 when every one did.")
    Response executeSyncBatch(@QueryParam("sourceUrl") String sourceUrl,
                              List<SyncRequest> requests,
                              @HeaderParam("X-Source-Authorization") String sourceAuth);
}
