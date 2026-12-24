/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.UnitBlocks;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.TableText;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.StringUtilities;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code exportTable}: one table of a PDF in this conversation, stored as a
 * file (CSV, JSON or Markdown) and recorded as a file of the conversation, so
 * that it can be handed to another agent by name or read in full.
 * <p>
 * Built beside {@link DocumentTools} by {@code DocumentToolsProvider}, and only
 * when tables are detected for the task (the operator's
 * {@code eddi.documents.tables.enabled}, and a {@code tables.format}): gated by
 * absence, like {@code extractDocumentImages}.
 * <p>
 * The model names a table by its id ({@code t12.1}: the first table found on
 * page 12), as the document's content shows it, or by its page ({@code p12}),
 * which exports the page's only table or lists its tables. Pages from the
 * table's own onward are read, at most {@value #MAX_PAGES_READ}, so a table
 * continued on the next pages comes whole. The file is a derived {@code TABLE}
 * blob of the PDF: found again rather than stored twice, counted against the
 * file's per-source caps and charged to its owner. The reply never shows a
 * storage reference; cell text is data and comes behind the data header. At
 * most {@code eddi.documents.tools.max-table-exports-per-turn} calls per turn
 * and task.
 *
 * @since 6.8.0
 */
@Vetoed
public class DocumentTableTools {

    private static final Logger LOGGER = Logger.getLogger(DocumentTableTools.class);

    /**
     * Step-data key prefix of an LLM task's {@code exportTable} count this turn;
     * the task id follows ({@code default} without one).
     */
    public static final String KEY_EXPORTS_PREFIX = "documents:tableExports:";

    /** Pages read from the table's first page on, to take its continuation. */
    static final int MAX_PAGES_READ = 10;

    /**
     * Characters of the rows shown in the reply at most; the rows shown are at most
     * the task's {@code tables.maxInlineRows}.
     */
    static final int PREVIEW_CHARS = 20_000;

    /** Tables a page listing names at most. */
    static final int MAX_LISTED = 20;

    private static final Pattern TABLE_ID = Pattern.compile("(?:table\\s*)?t\\s*-?\\s*([0-9]{1,9})\\s*[.\\-]\\s*([0-9]{1,4})");
    private static final Pattern PAGE = Pattern.compile("(?:page\\s*|p\\s*)([0-9]{1,9})");

    private final IConversationMemory memory;
    private final DocumentStructureService structure;
    private final DocumentTools documentTools;
    private final SplitConfig split;
    private final EffectiveDocumentsConfig.Tables tables;
    private final TurnCounter exports;
    private final int maxExportsPerTurn;

    /**
     * @param documentTools
     *            the turn's {@link DocumentTools}, for naming a file the same way
     * @param split
     *            the task's split; {@code null} for the defaults
     * @param tables
     *            the task's effective {@code tables} block; its format is the
     *            default format
     * @param exports
     *            the task's count this turn ({@link TurnCounter#onStep})
     * @param maxExportsPerTurn
     *            {@code eddi.documents.tools.max-table-exports-per-turn}
     */
    public DocumentTableTools(IConversationMemory memory, DocumentStructureService structure, DocumentTools documentTools, SplitConfig split,
            EffectiveDocumentsConfig.Tables tables, TurnCounter exports, int maxExportsPerTurn) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.structure = Objects.requireNonNull(structure, "structure");
        this.documentTools = Objects.requireNonNull(documentTools, "documentTools");
        this.split = split != null ? split : SplitConfig.defaults();
        this.tables = Objects.requireNonNull(tables, "tables");
        this.exports = exports != null ? exports : TurnCounter.local();
        this.maxExportsPerTurn = maxExportsPerTurn;
    }

    @Tool("Stores one table of a PDF in this conversation as a file (CSV, JSON or MARKDOWN) and records it as a file of this "
            + "conversation, named in the result, so that it can be handed to another agent (converseWithAgent "
            + "attachments); the result shows the table's first rows. Name the table by its id as the document's content shows it (e.g. t12.1, the first table on page 12), "
            + "or by its page (e.g. p12) to export that page's only table or list its tables. JSON keeps merged cells; CSV and "
            + "MARKDOWN put a merged cell's text in its first column. A table found with too little confidence is read as text and "
            + "cannot be exported.")
    public String exportTable(@P("File name or number from listAttachments") String file,
                              @P("Table id such as t12.1, or a page such as p12") String table,
                              @P(value = "CSV, JSON or MARKDOWN; empty for the agent's default", required = false) String format) {
        DocumentTools.Lookup lookup = documentTools.lookup(file);
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        ConversationListing.Entry root = lookup.root();
        Wanted wanted = parse(table);
        if (wanted == null) {
            return "'" + DocumentTools.echo(table) + "' is not a table of '" + root.displayName()
                    + "'. Name a table by its id (for example t12.1) or by its page (for example p12).";
        }
        TableText.Format chosen = format == null || format.isBlank() ? defaultFormat() : TableText.Format.parse(format);
        if (chosen == null) {
            return "'" + DocumentTools.echo(format) + "' is not a table format. Use CSV, JSON or MARKDOWN.";
        }
        if (exports.get() >= maxExportsPerTurn) {
            return "Not exported: at most " + maxExportsPerTurn + " tables can be exported per turn. Answer with what you have, or "
                    + "export more on the next turn.";
        }
        // Counted before the file is read: a refusal below still cost a lookup.
        exports.increment();
        String conversationId = memory.getConversationId();
        List<TableBlock> found = new ArrayList<>();
        int lastRead;
        int pageCount;
        try {
            ReadTime time = ReadTime.of(memory);
            DocumentManifest manifest = structure.manifest(root.rootRef(), conversationId, split, false, time);
            pageCount = manifest.pageCount();
            if (wanted.page() > pageCount) {
                return "'" + root.displayName() + "' has " + pageCount + (pageCount == 1 ? " page" : " pages") + "; there is no page "
                        + wanted.page() + ".";
            }
            lastRead = (int) Math.min(pageCount, (long) wanted.page() + MAX_PAGES_READ - 1);
            AttachmentSelector selector = structure.resolve(root.rootRef(), conversationId, null, wanted.page() + "-" + lastRead, null,
                    split, time);
            // No images, no renders, no automatic files: the table itself is what is asked
            // for.
            var detectOnly = new EffectiveDocumentsConfig.Tables(EffectiveDocumentsConfig.TableImage.NEVER, tables.format(),
                    Integer.MAX_VALUE);
            UnitBlocks read = structure.blocks(selector, conversationId, split, null, null, detectOnly, ExtractionLimits.defaults(), time);
            for (Block block : read.blocks()) {
                if (block instanceof TableBlock t && t.firstPage() == wanted.page()) {
                    found.add(t);
                }
            }
        } catch (SelectorException e) {
            return "Could not export a table of '" + root.displayName() + "': " + StringUtilities.endSentence(e.getMessage());
        } catch (RuntimeException e) {
            LOGGER.warnf("exportTable failed in conversation '%s': %s", LogSanitizer.sanitize(conversationId), e.getClass().getSimpleName());
            return "Could not export a table of '" + root.displayName() + "': the document could not be read.";
        }

        TableBlock chosenTable = null;
        if (wanted.number() > 0) {
            String id = "t" + wanted.page() + "." + wanted.number();
            chosenTable = found.stream().filter(t -> t.tableId().equals(id)).findFirst().orElse(null);
            if (chosenTable == null) {
                return "No table " + id + " was found in '" + root.displayName() + "'. " + listing(found, wanted.page());
            }
        } else if (found.size() == 1) {
            chosenTable = found.getFirst();
        } else {
            return listing(found, wanted.page());
        }

        DocumentStructureService.StoredTable stored;
        try {
            stored = structure.storeTable(root.rootRef(), conversationId, chosenTable, chosen);
        } catch (SelectorException e) {
            return "Could not export table " + chosenTable.tableId() + " of '" + root.displayName() + "': "
                    + StringUtilities.endSentence(e.getMessage());
        }
        if (stored.storageRef() == null) {
            return "Table " + chosenTable.tableId() + " of '" + root.displayName() + "' was not exported: " + stored.refusal() + ".";
        }
        String name = root.displayName() + " — table " + chosenTable.tableId() + chosen.extension();
        // Identical tables share one stored file: the name it was recorded under first
        // is the one the listing shows.
        name = record(name, stored, root.rootRef());

        int columns = TableText.width(chosenTable);
        int rows = chosenTable.rows().size();
        StringBuilder out = new StringBuilder();
        out.append("Exported table ").append(chosenTable.tableId()).append(" of '").append(root.displayName()).append("' (")
                .append(chosenTable.firstPage() == chosenTable.lastPage()
                        ? "page " + chosenTable.firstPage()
                        : "pages " + chosenTable.firstPage() + "–" + chosenTable.lastPage())
                .append(", ").append(rows).append(rows == 1 ? " row" : " rows").append(" × ").append(columns)
                .append(columns == 1 ? " column" : " columns").append(") as ").append(chosen.name()).append(", recorded as \"")
                .append(name).append("\". Hand it to another agent by this name (converseWithAgent attachments).\n");
        if (stored.truncated()) {
            out.append("The table is larger than one file may hold; the file has its first part only.\n");
        }
        if (chosenTable.lastPage() == lastRead && lastRead < pageCount) {
            out.append("The table may continue after page ").append(lastRead).append("; export p").append(lastRead + 1)
                    .append(" for the rest.\n");
        }
        if (chosen != TableText.Format.JSON && TableText.hasSpans(chosenTable)) {
            out.append("It has merged cells: their text stands in their first column and row. JSON keeps the spans.\n");
        }
        out.append(DocumentTools.DATA_HEADER).append(" (the first rows)\n");
        int previewRows = tables.maxInlineRows() > 0 ? tables.maxInlineRows() : 60;
        out.append("<<<table>>>\n").append(TableText.write(chosenTable, TableText.Format.MARKDOWN, previewRows, PREVIEW_CHARS))
                .append("\n<<<end of table>>>");
        if (rows > previewRows) {
            out.append("\n").append(rows - previewRows).append(" more rows are in the file.");
        }
        return out.toString();
    }

    private TableText.Format defaultFormat() {
        return tables.format() == null ? TableText.Format.CSV : TableText.Format.valueOf(tables.format().name());
    }

    /** What the tables of a page are, for the model to pick from. */
    static String listing(List<TableBlock> found, int page) {
        if (found.isEmpty()) {
            return "No table was found on page " + page + ": its text is not laid out as a table, or the table was not recognised "
                    + "with enough confidence and is read as text.";
        }
        StringBuilder out = new StringBuilder("Tables found starting on page ").append(page).append(": ");
        for (int i = 0; i < Math.min(MAX_LISTED, found.size()); i++) {
            TableBlock t = found.get(i);
            if (i > 0) {
                out.append(", ");
            }
            out.append(t.tableId()).append(" (").append(t.rows().size()).append(" × ").append(TableText.width(t)).append(')');
        }
        if (found.size() > MAX_LISTED) {
            out.append(" and ").append(found.size() - MAX_LISTED).append(" more");
        }
        return out.append(". Name one by its id.").toString();
    }

    /**
     * A table id or a page: page, and the table's number on it (0 for the page
     * alone).
     */
    record Wanted(int page, int number) {
    }

    static Wanted parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = text.strip().toLowerCase(Locale.ROOT);
        Matcher id = TABLE_ID.matcher(t);
        if (id.matches()) {
            int page = Integer.parseInt(id.group(1));
            int number = Integer.parseInt(id.group(2));
            return page >= 1 && number >= 1 ? new Wanted(page, number) : null;
        }
        Matcher page = PAGE.matcher(t);
        if (page.matches()) {
            int p = Integer.parseInt(page.group(1));
            return p >= 1 ? new Wanted(p, 0) : null;
        }
        return null;
    }

    /**
     * Appends the table file to the current step's {@link MemoryKeys#ATTACHMENTS},
     * marked derived, once per step and file.
     *
     * @return the name the file is listed under: {@code name}, or the name it was
     *         recorded under already this turn (identical tables share one file)
     */
    private String record(String name, DocumentStructureService.StoredTable stored, String rootRef) {
        IWritableConversationStep step = memory.getCurrentStep();
        if (step == null) {
            return name;
        }
        IData<List<?>> existing = step.getData(MemoryKeys.ATTACHMENTS);
        List<Object> all = new ArrayList<>();
        if (existing != null && existing.getResult() != null) {
            all.addAll(existing.getResult());
        }
        for (Attachment present : AttachmentContextExtractor.attachmentsFrom(all)) {
            if (AttachmentContextExtractor.isRecordedDerived(present) && stored.storageRef().equalsIgnoreCase(present.getStorageRef())) {
                return present.getFileName() != null ? present.getFileName() : name;
            }
        }
        Attachment entry = new Attachment(stored.mimeType(), name, stored.sizeBytes(), stored.storageRef());
        entry.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
        entry.getMetadata().put(AttachmentSelector.META_ROOT, rootRef);
        all.add(entry);
        Data<List<?>> data = new Data<>(MemoryKeys.ATTACHMENTS.key(), all);
        data.setPublic(existing == null || existing.isPublic());
        step.storeData(data);
        return name;
    }
}
