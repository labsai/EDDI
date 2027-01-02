/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.annotation.security.RolesAllowed;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * JAX-RS interface for RAG document ingestion.
 */
@Path("/ragstore/rags")
@Tag(name = "Knowledge / RAG Ingestion", description = "RAG document ingestion and indexing")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestRagIngestion {

    @POST
    @Path("/{id}/ingest")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "202", description = "Ingestion started — returns ingestion ID for status polling.")
    @Operation(summary = "Ingest document", description = "Ingest a text document into a knowledge base. Runs async on a virtual thread.")
    Response ingestDocument(@PathParam("id") String ragConfigId,
                            @Parameter(name = "version", required = true, example = "1")
                            @QueryParam("version") Integer version,
                            @Parameter(name = "kbId", deprecated = true,
                                       description = "Deprecated, and never selects a store: documents always go to the knowledge "
                                               + "base in the path. Accepted only when it names that knowledge base (its id or its "
                                               + "name); any other value is refused with 400")
                            @QueryParam("kbId") String kbId,
                            @Parameter(name = "documentName",
                                       description = "Display name for the document")
                            @QueryParam("documentName")
                            @DefaultValue("unnamed") String documentName,
                            @Parameter(name = "replace",
                                       description = "Supersede what was previously ingested under this documentName: the new "
                                               + "chunks are stored, then the old ones are removed. Requires an explicit "
                                               + "documentName. Off by default, so ingesting a name twice keeps both copies")
                            @QueryParam("replace")
                            @DefaultValue("false") Boolean replace,
                            String documentContent);

    @DELETE
    @Path("/{id}/documents")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The document's chunks were removed, or — with a 'warning' — the vector "
            + "store cannot delete by metadata and the text is still retrievable.")
    @APIResponse(responseCode = "400", description = "documentName is missing, blank or 'unnamed'.")
    @APIResponse(responseCode = "409", description = "An ingestion source of this knowledge base holds a document by this name "
            + "(remove it through the source), or a replacement of this document is still in flight.")
    @APIResponse(responseCode = "503", description = "The vector store failed; nothing may have been removed. Retry.")
    @Operation(summary = "Delete an ingested document",
               description = "Removes everything ingested through /ingest under this documentName in this knowledge base — the "
                       + "same chunks replace=true supersedes. Waits for a replacement of the same name in flight.")
    Response deleteDocument(@PathParam("id") String ragConfigId,
                            @Parameter(name = "version", required = true, example = "1")
                            @QueryParam("version") Integer version,
                            @Parameter(name = "documentName", required = true,
                                       description = "The name the document was ingested under")
                            @QueryParam("documentName") String documentName);

    @GET
    @Path("/{id}/ingestion/{ingestionId}/status")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200",
                 description = "Ingestion status: pending, processing, completed, or failed.")
    @Operation(summary = "Get ingestion status", description = "Poll the status of an async ingestion operation.")
    Response getIngestionStatus(@PathParam("id") String ragConfigId, @PathParam("ingestionId") String ingestionId);

    // --- Ingestion sources ---

    @POST
    @Path("/{id}/sources/{sourceId}/run")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "202", description = "Run started; poll the runs endpoint for progress.")
    @APIResponse(responseCode = "409", description = "A run is already in flight for this source.")
    @Operation(summary = "Run an ingestion source",
               description = "Crawls the source and updates the knowledge base. Runs async on a virtual thread.")
    Response runSource(@PathParam("id") String ragConfigId,
                       @PathParam("sourceId") String sourceId,
                       @Parameter(name = "version", required = true, example = "1")
                       @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/sources/{sourceId}/preview")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "What a run would change, having embedded nothing.")
    @Operation(summary = "Preview an ingestion source",
               description = "Crawls the source and reports what would change without embedding or recording "
                       + "anything. Blocks for the length of the crawl, so keep the source's limits small.")
    Response previewSource(@PathParam("id") String ragConfigId,
                           @PathParam("sourceId") String sourceId,
                           @Parameter(name = "version", required = true, example = "1")
                           @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/sources/{sourceId}/reset-cursor")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The source's change cursors were forgotten; its next run "
            + "lists it in full.")
    @APIResponse(responseCode = "409", description = "A run is in flight for this source; reset once it ends.")
    @Operation(summary = "Reset an ingestion source's change cursors",
               description = "Forgets where the source's change feed resumes, for every partition, so the next run "
                       + "lists the whole source and reconciles deletions. For a feed suspected of having missed "
                       + "changes. Embeds nothing by itself; documents that did not change are not embedded again.")
    Response resetSourceCursor(@PathParam("id") String ragConfigId,
                               @PathParam("sourceId") String sourceId,
                               @Parameter(name = "version", required = true, example = "1")
                               @QueryParam("version") Integer version);

    @GET
    @Path("/{id}/sources/{sourceId}/drive/folders")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "One level of folders: {folders: [{id, name}], nextPageToken}.")
    @APIResponse(responseCode = "400", description = "Not a Google Drive source, a malformed parentId or pageToken, "
            + "or a folder of another drive.")
    @APIResponse(responseCode = "404", description = "No such knowledge base, source or folder.")
    @APIResponse(responseCode = "422", description = "The source's connection cannot read the drive or folder.")
    @Operation(summary = "List one level of a Google Drive source's folders",
               description = "Read-only, for the folder picker: the subfolders of one folder of the source's Shared "
                       + "Drive (parentId=root for the top level), at most 200 per page, through the saved source's "
                       + "own connection. Folders only — never a file or any file's content. Needs EDIT on the "
                       + "knowledge base, like running the source.")
    Response listDriveFolders(@PathParam("id") String ragConfigId,
                              @PathParam("sourceId") String sourceId,
                              @Parameter(name = "version", required = true, example = "1")
                              @QueryParam("version") Integer version,
                              @QueryParam("parentId") String parentId,
                              @QueryParam("pageToken") String pageToken);

    @GET
    @Path("/{id}/sources/{sourceId}/runs")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Run history, newest first.")
    @Operation(summary = "Ingestion run history",
               description = "Past runs of this source with their counters, cost and any error.")
    Response readSourceRuns(@PathParam("id") String ragConfigId,
                            @PathParam("sourceId") String sourceId,
                            @Parameter(name = "version", required = true, example = "1")
                            @QueryParam("version") Integer version,
                            @QueryParam("limit")
                            @DefaultValue("20") Integer limit);

    @GET
    @Path("/{id}/sources/{sourceId}/work")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Counts of the source's work table by state.")
    @Operation(summary = "Ingestion work queue progress",
               description = "What the source's work table holds now: documents queued to be fetched and embedded, "
                       + "deferred (waiting for a throttle, a backoff or a budget), in flight, done and failed for "
                       + "good, and when the next deferred document is due.")
    Response readSourceWork(@PathParam("id") String ragConfigId,
                            @PathParam("sourceId") String sourceId,
                            @Parameter(name = "version", required = true, example = "1")
                            @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/sources/{sourceId}/retry-failed")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "How many failed documents were queued again.")
    @Operation(summary = "Retry failed documents",
               description = "Queues every document of this source that failed too often to be retried "
                       + "automatically, and wakes the source's drain.")
    Response retryFailedDocuments(@PathParam("id") String ragConfigId,
                                  @PathParam("sourceId") String sourceId,
                                  @Parameter(name = "version", required = true, example = "1")
                                  @QueryParam("version") Integer version);

    // --- Uploaded files (sources of type "upload") ---

    @POST
    @Path("/{id}/sources/{sourceId}/files")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "What was stored and what was refused, per file.")
    @APIResponse(responseCode = "400", description = "Nothing in the request could be stored.")
    @APIResponse(responseCode = "409", description = "This source does not take uploaded files.")
    @APIResponse(responseCode = "429", description = "The server had no room to check the files now; send them again after Retry-After seconds.")
    @Operation(summary = "Upload files to an ingestion source",
               description = "Stores one or more files on a source of type 'upload'. A file replaces any file of "
                       + "the same name. Files are not embedded here — run the source afterwards. Each file is "
                       + "accepted or refused on its own, so one bad file does not lose the rest of the batch.")
    Response uploadSourceFiles(@PathParam("id") String ragConfigId,
                               @PathParam("sourceId") String sourceId,
                               @Parameter(name = "version", required = true, example = "1")
                               @QueryParam("version") Integer version,
                               @RestForm("files") List<FileUpload> files);

    @GET
    @Path("/{id}/sources/{sourceId}/files")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The files this source holds, oldest upload first.")
    @Operation(summary = "List a source's uploaded files",
               description = "Names, types, sizes and content hashes of the files stored on an upload source.")
    Response readSourceFiles(@PathParam("id") String ragConfigId,
                             @PathParam("sourceId") String sourceId,
                             @Parameter(name = "version", required = true, example = "1")
                             @QueryParam("version") Integer version);

    @DELETE
    @Path("/{id}/sources/{sourceId}/files/{fileId}")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The file and the chunks it produced were removed.")
    @APIResponse(responseCode = "404", description = "No such file on this source.")
    @Operation(summary = "Delete an uploaded file",
               description = "Removes the file and, at once rather than at the next run, the vectors it produced.")
    Response deleteSourceFile(@PathParam("id") String ragConfigId,
                              @PathParam("sourceId") String sourceId,
                              @PathParam("fileId") String fileId,
                              @Parameter(name = "version", required = true, example = "1")
                              @QueryParam("version") Integer version);

    // --- Schedules ---

    @GET
    @Path("/{id}/sources/{sourceId}/schedule")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The source's schedule and its recent fires.")
    @Operation(summary = "Read an ingestion source's schedule",
               description = "Whether the source's cron is armed, when it fires next, when it last fired, and the "
                       + "outcome of its recent fires. 'scheduled' is false when the source has no cron, is "
                       + "disabled, or its cron was refused.")
    Response readSourceSchedule(@PathParam("id") String ragConfigId,
                                @PathParam("sourceId") String sourceId,
                                @Parameter(name = "version", required = true, example = "1")
                                @QueryParam("version") Integer version);

    @GET
    @Path("/cron/preview")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Whether the cron would be accepted, and its next fire times.")
    @Operation(summary = "Preview an ingestion cron",
               description = "Applies the checks saving a knowledge base applies to a source's cron — parseable, "
                       + "able to match a date, and no more frequent than this deployment allows — and returns "
                       + "its next fire times in UTC, the zone ingestion schedules run in.")
    Response previewCron(@QueryParam("cron") String cron,
                         @QueryParam("count")
                         @DefaultValue("3") Integer count);

    // --- Inspecting what a knowledge base holds ---

    @GET
    @Path("/{id}/sources/{sourceId}/documents")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "A page of the source's documents, most recently ingested first.")
    @Operation(summary = "List a source's ingested documents",
               description = "Every document this source has ingested, as its ingestion state records it: when it "
                       + "was first and last embedded, and whether it has since been removed from the source. "
                       + "'q' narrows to documents whose URL, file name or id contains it.")
    Response readSourceDocuments(@PathParam("id") String ragConfigId,
                                 @PathParam("sourceId") String sourceId,
                                 @Parameter(name = "version", required = true, example = "1")
                                 @QueryParam("version") Integer version,
                                 @QueryParam("q") String query,
                                 @QueryParam("offset")
                                 @DefaultValue("0") Integer offset,
                                 @QueryParam("limit")
                                 @DefaultValue("50") Integer limit);

    @GET
    @Path("/{id}/sources/{sourceId}/chunks")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The document's chunks, in document order.")
    @APIResponse(responseCode = "501", description = "The vector store cannot filter by metadata.")
    @Operation(summary = "Read the chunks of one ingested document",
               description = "The text chunks one document was split into and stored as, with their metadata. "
                       + "Costs one embedding call: the vector stores offer no listing, so the chunks are found "
                       + "by a search filtered to the document.")
    Response readDocumentChunks(@PathParam("id") String ragConfigId,
                                @PathParam("sourceId") String sourceId,
                                @Parameter(name = "version", required = true, example = "1")
                                @QueryParam("version") Integer version,
                                @Parameter(name = "documentId", required = true,
                                           description = "The document's id, as the documents listing returns it")
                                @QueryParam("documentId") String documentId,
                                @QueryParam("limit")
                                @DefaultValue("100") Integer limit);

    @POST
    @Path("/{id}/search")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The chunks the query retrieves, best match first.")
    @Operation(summary = "Test retrieval against a knowledge base",
               description = "Embeds the query and searches the knowledge base exactly as an agent's retrieval "
                       + "does, returning each chunk with its score and metadata. Costs one embedding call.")
    Response searchKnowledgeBase(@PathParam("id") String ragConfigId,
                                 @Parameter(name = "version", required = true, example = "1")
                                 @QueryParam("version") Integer version,
                                 KnowledgeBaseSearch search);

    /**
     * A test retrieval.
     *
     * @param maxResults
     *            defaults to the knowledge base's own {@code maxResults}
     * @param minScore
     *            defaults to the knowledge base's own {@code minScore}
     * @param sourceId
     *            narrows the search to one source's chunks; absent searches all of
     *            them
     */
    record KnowledgeBaseSearch(String query, Integer maxResults, Double minScore, String sourceId) {
    }

    @POST
    @Path("/{id}/evaluate")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Per-query and aggregate retrieval scores, and the difference "
            + "from the baseline when one was sent.")
    @APIResponse(responseCode = "400", description = "No queries, too many queries, a query without text or "
            + "without expected documents, a k or minScore out of bounds, or duplicate query keys.")
    @Operation(summary = "Benchmark retrieval against golden queries",
               description = "Runs each golden query through the same retrieval as POST /{id}/search and scores the "
                       + "result against the documents it expects: rank of the first hit, hit@k and reciprocal "
                       + "rank per query, and hit rate, recall@k and MRR over all of them. With a baseline (a "
                       + "previous response, or its 'queries'), also returns per-query and aggregate deltas and "
                       + "flags regressions. Costs one embedding call per query.")
    Response evaluateRetrieval(@PathParam("id") String ragConfigId,
                               @Parameter(name = "version", required = true, example = "1")
                               @QueryParam("version") Integer version,
                               RetrievalEvaluation evaluation);

    /**
     * A retrieval benchmark.
     *
     * @param queries
     *            the golden queries; at most
     *            {@code eddi.rag.evaluation.max-queries}
     * @param k
     *            the cut-off for queries that set none; defaults to the knowledge
     *            base's own {@code maxResults}
     * @param minScore
     *            defaults to the knowledge base's own {@code minScore}
     * @param sourceId
     *            narrows every query to one source's chunks, as for search
     * @param matchKeys
     *            the chunk metadata keys whose values identify a document; defaults
     *            to {@code source} (the {@code documentName} of a direct ingest),
     *            {@code documentId} and {@code url} (an ingestion source's
     *            document)
     * @param baseline
     *            a previous run to compare with; absent compares nothing
     */
    record RetrievalEvaluation(List<GoldenQuery> queries, Integer k, Double minScore, String sourceId,
            List<String> matchKeys, EvaluationBaseline baseline) {
    }

    /**
     * One golden query.
     *
     * @param id
     *            pairs the query with the baseline; defaults to the query text
     * @param expected
     *            identifiers of the documents a good retrieval returns, matched
     *            exactly and case-sensitively against the {@code matchKeys}
     * @param k
     *            this query's cut-off, overriding the request's
     */
    record GoldenQuery(String id, String query, List<String> expected, Integer k) {
    }

    /**
     * The run to compare with — the {@code queries} of an earlier response, pasted
     * as they came back. Fields the comparison does not use are ignored.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record EvaluationBaseline(List<BaselineQuery> queries) {
    }

    /** One query of the baseline run; a value left out is not compared. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record BaselineQuery(String id, String query, Integer k, Boolean hit, Double reciprocalRank, Double recall) {
    }

    @DELETE
    @Path("/{id}/sources/{sourceId}/documents")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Ingestion state for this source was forgotten.")
    @Operation(summary = "Purge a source's ingestion state",
               description = "Forgets what this source has ingested, so the next run re-ingests everything. "
                       + "Does not by itself remove vectors already stored.")
    Response purgeSource(@PathParam("id") String ragConfigId,
                         @PathParam("sourceId") String sourceId,
                         @Parameter(name = "version", required = true, example = "1")
                         @QueryParam("version") Integer version);

    @GET
    @Path("/{id}/vector-space")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "The embedding space the vector store holds, the one this knowledge base "
            + "is configured for, and whether they match.")
    @Operation(summary = "Read the vector space",
               description = "Which embedding model (provider, model, vector size) the vectors in this knowledge base's external "
                       + "vector store were made with, and the one the configuration now names. When they differ, searching and "
                       + "ingesting are refused until the knowledge base is re-embedded. In-memory knowledge bases are not tracked "
                       + "(a changed embedding configuration replaces their store).")
    Response readVectorSpace(@PathParam("id") String ragConfigId,
                             @Parameter(name = "version", required = true, example = "1")
                             @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/reembed")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "202", description = "The vectors were removed and a run of every enabled source was started; "
            + "follow each run with GET /{id}/sources/{sourceId}/runs.")
    @APIResponse(responseCode = "403", description = "A source names a connection the caller may not use; nothing was changed.")
    @APIResponse(responseCode = "409", description = "A run is in flight for one of the sources; nothing was changed.")
    @Operation(summary = "Re-embed a knowledge base",
               description = "Removes every vector of this knowledge base from its vector store, records the embedding model it is "
                       + "configured for as the one the store now holds, forgets the ingestion state of every source and starts a "
                       + "run of each enabled source, which embeds everything again. Documents sent through POST /ingest are "
                       + "not kept by EDDI: they are removed with the vectors and listed as not re-embedded — send them again. "
                       + "Needed after the embedding model, provider or vector size of a knowledge base changed.")
    Response reembed(@PathParam("id") String ragConfigId,
                     @Parameter(name = "version", required = true, example = "1")
                     @QueryParam("version") Integer version);
}
