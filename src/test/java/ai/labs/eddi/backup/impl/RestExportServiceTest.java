/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.backup.model.ExportPreview;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.dictionary.IDictionaryStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.propertysetter.IPropertySetterStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.util.*;
import java.util.ArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestExportService} covering security validations,
 * snippet reference extraction, preview logic, export flow, schedules, and
 * helper methods.
 */
@SharedWorkingDirTmp
class RestExportServiceTest {

    private IDocumentDescriptorStore documentDescriptorStore;
    private IAgentStore agentStore;
    private IWorkflowStore workflowStore;
    private IJsonSerialization jsonSerialization;
    private IZipArchive zipArchive;
    private SecretScrubber secretScrubber;
    private IScheduleStore scheduleStore;
    private RestExportService exportService;

    @BeforeEach
    void setUp() {
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        agentStore = mock(IAgentStore.class);
        workflowStore = mock(IWorkflowStore.class);
        var dictionaryStore = mock(IDictionaryStore.class);
        var behaviorStore = mock(IRuleSetStore.class);
        var httpCallsStore = mock(IApiCallsStore.class);
        var llmStore = mock(ILlmStore.class);
        var propertySetterStore = mock(IPropertySetterStore.class);
        var outputStore = mock(IOutputStore.class);
        var mcpCallsStore = mock(IMcpCallsStore.class);
        var ragStore = mock(IRagStore.class);
        var snippetStore = mock(IPromptSnippetStore.class);
        jsonSerialization = mock(IJsonSerialization.class);
        zipArchive = mock(IZipArchive.class);
        secretScrubber = mock(SecretScrubber.class);
        scheduleStore = mock(IScheduleStore.class);

        exportService = new RestExportService(
                documentDescriptorStore, agentStore, workflowStore,
                mock(IParserStore.class), dictionaryStore, behaviorStore, httpCallsStore, llmStore,
                propertySetterStore, outputStore, mcpCallsStore, ragStore,
                snippetStore, jsonSerialization, zipArchive, secretScrubber,
                scheduleStore, mock(ResourceAccessGuard.class), mock(BackupMetrics.class), mock(IConnectionStore.class));
    }

    // ─── getAgentZipArchive security ─────────────────────────────

    @Nested
    @DisplayName("getAgentZipArchive security validation")
    class ZipArchiveSecurity {

        @Test
        @DisplayName("should reject null filename")
        void nullFilename() {
            assertThrows(BadRequestException.class, () -> exportService.getAgentZipArchive(null));
        }

        @Test
        @DisplayName("should reject empty filename")
        void emptyFilename() {
            assertThrows(BadRequestException.class, () -> exportService.getAgentZipArchive(""));
        }

        @Test
        @DisplayName("should reject filename with path traversal")
        void pathTraversal() {
            assertThrows(BadRequestException.class, () -> exportService.getAgentZipArchive("../etc/passwd"));
        }

        @Test
        @DisplayName("should reject filename with spaces")
        void spacesInFilename() {
            assertThrows(BadRequestException.class, () -> exportService.getAgentZipArchive("agent file.zip"));
        }

        @Test
        @DisplayName("should reject filename with shell characters")
        void shellChars() {
            assertThrows(BadRequestException.class, () -> exportService.getAgentZipArchive("agent;rm -rf.zip"));
        }

        @Test
        @DisplayName("should accept valid filename with alphanumerics and valid chars")
        void validFilename() {
            // Valid pattern: alphanumeric, dots, hyphens, underscores, plus
            // Note: will throw FileNotFoundException since the file doesn't exist,
            // but should NOT throw BadRequestException (security validation passes)
            assertThrows(Exception.class, () -> exportService.getAgentZipArchive("My-Agent_v1.0+build.zip"));
            // The exception should NOT be BadRequestException
            try {
                exportService.getAgentZipArchive("valid-agent-id-1.zip");
                fail("Should throw for missing file");
            } catch (BadRequestException e) {
                fail("Should not throw BadRequestException for valid filename");
            } catch (Exception e) {
                // Expected: FileNotFoundException or similar — proves security validation
                // passed
            }
        }
    }

    // ─── exportAgent security ────────────────────────────────────

    @Nested
    @DisplayName("exportAgent path validation")
    class ExportAgentSecurity {

        @Test
        @DisplayName("should reject agentId with path traversal")
        void pathTraversalInAgentId() {
            assertThrows(BadRequestException.class,
                    () -> exportService.exportAgent("../../../etc/passwd", 1, null, null, null));
        }

        @Test
        @DisplayName("should reject agentId with forward slash")
        void slashInAgentId() {
            assertThrows(BadRequestException.class,
                    () -> exportService.exportAgent("agents/evil", 1, null, null, null));
        }

        @Test
        @DisplayName("should reject agentId with backslash")
        void backslashInAgentId() {
            assertThrows(BadRequestException.class,
                    () -> exportService.exportAgent("agents\\evil", 1, null, null, null));
        }

        @Test
        @DisplayName("should reject empty agentId")
        void emptyAgentId() {
            assertThrows(BadRequestException.class,
                    () -> exportService.exportAgent("", 1, null, null, null));
        }

        @Test
        @DisplayName("should reject null agentId")
        void nullAgentId() {
            assertThrows(BadRequestException.class,
                    () -> exportService.exportAgent(null, 1, null, null, null));
        }
    }

    // ─── exportAgent flow ────────────────────────────────────────

    @Nested
    @DisplayName("exportAgent flow")
    class ExportAgentFlow {

        @Test
        @DisplayName("should export agent and return location URI")
        void happyPath() throws Exception {
            String agentId = "agent123";
            int agentVersion = 1;

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of());
            when(agentStore.read(agentId, agentVersion)).thenReturn(agentConfig);

            var agentDescriptor = new DocumentDescriptor();
            agentDescriptor.setName("Test Agent");
            agentDescriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + agentId + "?version=" + agentVersion));
            when(documentDescriptorStore.readDescriptorWithHistory(agentId, agentVersion)).thenReturn(agentDescriptor);

            when(jsonSerialization.serialize(any())).thenReturn("{}");
            when(secretScrubber.scrubJson(anyString())).thenAnswer(inv -> inv.getArgument(0));
            when(scheduleStore.readSchedulesByAgentId(agentId)).thenReturn(List.of());

            Response response = exportService.exportAgent(agentId, agentVersion, null, null, null);

            assertNotNull(response);
            assertEquals(200, response.getStatus());
            assertNotNull(response.getLocation());
            assertTrue(response.getLocation().toString().contains(".zip"));
            verify(zipArchive).createZip(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("an export whose schedules cannot be read produces no archive: 500, the ZIP is never built (E9)")
        void failedPartFailsTheWholeExport() throws Exception {
            String agentId = "agent123";
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of());
            when(agentStore.read(agentId, 1)).thenReturn(agentConfig);
            var agentDescriptor = new DocumentDescriptor();
            agentDescriptor.setName("Test Agent");
            when(documentDescriptorStore.readDescriptorWithHistory(agentId, 1)).thenReturn(agentDescriptor);
            when(jsonSerialization.serialize(any())).thenReturn("{}");
            when(secretScrubber.scrubJson(anyString())).thenAnswer(inv -> inv.getArgument(0));
            when(scheduleStore.readSchedulesByAgentId(agentId)).thenThrow(new IllegalStateException("db down"));

            var failure = assertThrows(WebApplicationException.class, () -> exportService.exportAgent(agentId, 1, null, null, null));

            assertEquals(500, failure.getResponse().getStatus());
            assertFalse(failure.getMessage().contains("db down"), "no exception text reaches the client");
            verify(zipArchive, never()).createZip(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("should propagate ResourceNotFoundException")
        void agentNotFound() throws Exception {
            when(agentStore.read("nonexistent", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("Not found"));

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> exportService.exportAgent("nonexistent", 1, null, null, null));
        }
    }

    // ─── previewExport ───────────────────────────────────────────

    @Nested
    @DisplayName("previewExport")
    class PreviewExport {

        @Test
        @DisplayName("should return preview with agent and workflow resources")
        void happyPath() throws Exception {
            String agentId = "agent-abc";
            int agentVersion = 1;

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-1?version=2")));

            var agentDescriptor = new DocumentDescriptor();
            agentDescriptor.setName("Test Agent");

            when(agentStore.read(agentId, agentVersion)).thenReturn(agentConfig);
            when(documentDescriptorStore.readDescriptor(agentId, agentVersion)).thenReturn(agentDescriptor);

            var wfConfig = new WorkflowConfiguration();
            when(workflowStore.read("wf-1", 2)).thenReturn(wfConfig);
            when(jsonSerialization.serialize(any())).thenReturn("{}");

            var wfDescriptor = new DocumentDescriptor();
            wfDescriptor.setName("Workflow 1");
            when(documentDescriptorStore.readDescriptor("wf-1", 2)).thenReturn(wfDescriptor);

            var preview = exportService.previewExport(agentId, agentVersion);

            assertNotNull(preview);
            assertEquals(agentId, preview.agentId());
            assertEquals("Test Agent", preview.agentName());
            assertEquals(agentVersion, preview.agentVersion());
            assertFalse(preview.resources().isEmpty());
            // Should have at least agent + workflow entries
            assertTrue(preview.resources().size() >= 2);
        }

        @Test
        @DisplayName("should reject path-traversal agentId in preview")
        void previewRejectsPathTraversal() {
            assertThrows(BadRequestException.class,
                    () -> exportService.previewExport("../hack", 1));
        }

        @Test
        @DisplayName("should handle agent with no workflows")
        void noWorkflows() throws Exception {
            String agentId = "agent-empty";
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of());

            var agentDescriptor = new DocumentDescriptor();
            agentDescriptor.setName("Empty Agent");

            when(agentStore.read(agentId, 1)).thenReturn(agentConfig);
            when(documentDescriptorStore.readDescriptor(agentId, 1)).thenReturn(agentDescriptor);
            when(jsonSerialization.serialize(any())).thenReturn("{}");

            ExportPreview preview = exportService.previewExport(agentId, 1);

            assertNotNull(preview);
            assertEquals(1, preview.resources().size());
            assertEquals("agent", preview.resources().getFirst().resourceType());
            assertTrue(preview.resources().getFirst().required());
        }

        @Test
        @DisplayName("should handle null agent descriptor name")
        void nullDescriptorName() throws Exception {
            String agentId = "agent-noname";
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of());

            when(agentStore.read(agentId, 1)).thenReturn(agentConfig);
            when(documentDescriptorStore.readDescriptor(agentId, 1)).thenReturn(null);
            when(jsonSerialization.serialize(any())).thenReturn("{}");

            ExportPreview preview = exportService.previewExport(agentId, 1);

            assertNotNull(preview);
            assertNull(preview.agentName());
        }

        @Test
        @DisplayName("should assign correct workflowIndex for multiple workflows")
        void multipleWorkflowIndices() throws Exception {
            String agentId = "agent-multi";
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-a?version=1"),
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-b?version=1"),
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-c?version=1")));

            when(agentStore.read(agentId, 1)).thenReturn(agentConfig);
            when(documentDescriptorStore.readDescriptor(eq(agentId), eq(1))).thenReturn(new DocumentDescriptor());
            when(workflowStore.read(anyString(), anyInt())).thenReturn(new WorkflowConfiguration());
            when(documentDescriptorStore.readDescriptor(startsWith("wf-"), eq(1))).thenReturn(new DocumentDescriptor());
            when(jsonSerialization.serialize(any())).thenReturn("{}");

            ExportPreview preview = exportService.previewExport(agentId, 1);

            // Agent + 3 workflows = 4 resources
            var workflows = preview.resources().stream()
                    .filter(r -> "workflow".equals(r.resourceType()))
                    .toList();
            assertEquals(3, workflows.size());
        }
    }

    // ─── parseSelectedResourceIds ────────────────────────────────

    @Nested
    @DisplayName("parseSelectedResourceIds")
    class ParseSelectedResourceIds {

        private Set<String> invokeParseSelectedResourceIds(String input) throws Exception {
            Method method = RestExportService.class.getDeclaredMethod("parseSelectedResourceIds", String.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<String> result = (Set<String>) method.invoke(exportService, input);
            return result;
        }

        @Test
        @DisplayName("null input returns null (export all)")
        void nullReturnsNull() throws Exception {
            assertNull(invokeParseSelectedResourceIds(null));
        }

        @Test
        @DisplayName("empty string returns null")
        void emptyReturnsNull() throws Exception {
            assertNull(invokeParseSelectedResourceIds(""));
        }

        @Test
        @DisplayName("blank string returns null")
        void blankReturnsNull() throws Exception {
            assertNull(invokeParseSelectedResourceIds("   "));
        }

        @Test
        @DisplayName("comma-separated values parsed correctly")
        void commaSeparated() throws Exception {
            Set<String> result = invokeParseSelectedResourceIds("a,b,c");
            assertNotNull(result);
            assertEquals(3, result.size());
            assertTrue(result.containsAll(Set.of("a", "b", "c")));
        }

        @Test
        @DisplayName("whitespace around values is trimmed")
        void trimmed() throws Exception {
            Set<String> result = invokeParseSelectedResourceIds(" a , b , c ");
            assertNotNull(result);
            assertTrue(result.contains("a"));
            assertTrue(result.contains("b"));
            assertTrue(result.contains("c"));
        }

        @Test
        @DisplayName("empty entries from trailing comma are filtered")
        void trailingComma() throws Exception {
            Set<String> result = invokeParseSelectedResourceIds("a,b,");
            assertNotNull(result);
            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("preserves insertion order (LinkedHashSet)")
        void preservesOrder() throws Exception {
            Set<String> result = invokeParseSelectedResourceIds("z,a,m");
            assertNotNull(result);
            assertInstanceOf(LinkedHashSet.class, result);
            var list = new ArrayList<>(result);
            assertEquals("z", list.get(0));
            assertEquals("a", list.get(1));
            assertEquals("m", list.get(2));
        }
    }

    // ─── extractReferencedSnippetNames ───────────────────────────

    @Nested
    @DisplayName("extractReferencedSnippetNames")
    class ExtractReferencedSnippetNames {

        private Set<String> invokeExtract(List<String> configs) throws Exception {
            Method method = RestExportService.class.getDeclaredMethod("extractReferencedSnippetNames", List.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<String> result = (Set<String>) method.invoke(exportService, configs);
            return result;
        }

        @Test
        @DisplayName("extracts single snippet reference")
        void singleRef() throws Exception {
            Set<String> names = invokeExtract(List.of("Use {{snippets.cautious_mode}} here"));
            assertEquals(1, names.size());
            assertTrue(names.contains("cautious_mode"));
        }

        @Test
        @DisplayName("extracts multiple references across configs")
        void multipleRefs() throws Exception {
            Set<String> names = invokeExtract(List.of(
                    "{{snippets.intro}} text",
                    "{snippets.outro} more",
                    "{{snippets.middle}}"));
            assertEquals(3, names.size());
            assertTrue(names.containsAll(Set.of("intro", "outro", "middle")));
        }

        @Test
        @DisplayName("skips null entries")
        void nullEntries() throws Exception {
            List<String> configs = new ArrayList<>();
            configs.add(null);
            configs.add("{{snippets.valid}}");
            Set<String> names = invokeExtract(configs);
            assertEquals(1, names.size());
            assertTrue(names.contains("valid"));
        }

        @Test
        @DisplayName("skips empty entries")
        void emptyEntries() throws Exception {
            Set<String> names = invokeExtract(List.of("", "{{snippets.found}}"));
            assertEquals(1, names.size());
        }

        @Test
        @DisplayName("returns empty set when no references")
        void noRefs() throws Exception {
            Set<String> names = invokeExtract(List.of("no snippet references here"));
            assertTrue(names.isEmpty());
        }

        @Test
        @DisplayName("handles names with hyphens and digits")
        void namesWithHyphens() throws Exception {
            Set<String> names = invokeExtract(List.of("{{snippets.my-snippet-v2}}"));
            assertTrue(names.contains("my-snippet-v2"));
        }
    }

    // ─── prepareZipFilename ──────────────────────────────────────

    @Nested
    @DisplayName("prepareZipFilename")
    class PrepareZipFilename {

        private String invokePrepareZipFilename(DocumentDescriptor desc, String agentId, Integer version)
                throws Exception {
            Method method = RestExportService.class.getDeclaredMethod(
                    "prepareZipFilename", DocumentDescriptor.class, String.class, Integer.class);
            method.setAccessible(true);
            return (String) method.invoke(exportService, desc, agentId, version);
        }

        @Test
        @DisplayName("named agent includes a slugified name prefix the download endpoint accepts")
        void namedAgent() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setName("My Agent");
            String filename = invokePrepareZipFilename(desc, "abc123", 2);
            assertTrue(filename.matches("My-Agent--abc123-2-[0-9a-f]{32}\\.zip"), filename);
            assertEquals("abc123", RestExportService.agentIdOfArchive(filename));
            assertEquals("My-Agent-abc123-2.zip", RestExportService.downloadNameOf(filename),
                    "the saved name is the one archives always had, without the token");
            // The filename doubles as the download URL's path segment, so it has to
            // survive sanitizeFileName's character class.
            assertTrue(filename.matches("^[a-zA-Z0-9_.+\\-]+$"), filename);
        }

        @Test
        @DisplayName("null name agent has no prefix")
        void nullName() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setName(null);
            String filename = invokePrepareZipFilename(desc, "abc123", 1);
            assertTrue(filename.matches("abc123-1-[0-9a-f]{32}\\.zip"), filename);
        }

        @Test
        @DisplayName("empty name agent has no prefix")
        void emptyName() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setName("");
            String filename = invokePrepareZipFilename(desc, "abc123", 1);
            assertTrue(filename.matches("abc123-1-[0-9a-f]{32}\\.zip"), filename);
        }

        @Test
        @DisplayName("every archive key carries a fresh unguessable token (H2c)")
        void keysAreUnguessable() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setName("My Agent");
            String first = invokePrepareZipFilename(desc, "abc123", 1);
            String second = invokePrepareZipFilename(desc, "abc123", 1);
            assertNotEquals(first, second, "two exports of the same agent version must not share a download key");
        }

        @Test
        @DisplayName("the agent id is recovered from any key shape, including UUID ids and dotted slugs")
        void agentIdIsRecoverable() {
            // Any 32 lower-case hex characters stand for the random part of a key.
            String archiveNonce = "f".repeat(32);
            assertEquals("123e4567-e89b-12d3-a456-426614174000",
                    RestExportService.agentIdOfArchive("Bot.v2--123e4567-e89b-12d3-a456-426614174000-3-" + archiveNonce + ".zip"));
            assertEquals("123e4567-e89b-12d3-a456-426614174000",
                    RestExportService.agentIdOfArchive("123e4567-e89b-12d3-a456-426614174000-3-" + archiveNonce + ".zip"));
            // The pre-token format, and anything else not produced by prepareZipFilename.
            assertNull(RestExportService.agentIdOfArchive("My-Agent-abc123-2.zip"));
            assertNull(RestExportService.agentIdOfArchive("abc123-2-" + archiveNonce + ".tar"));
        }
    }

    // ─── convertConfigsToString ──────────────────────────────────

    @Nested
    @DisplayName("convertConfigsToString")
    class ConvertConfigsToString {

        private Map<IResourceId, String> invokeConvert(Map<IResourceId, ?> input) throws Exception {
            Method method = RestExportService.class.getDeclaredMethod("convertConfigsToString", Map.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<IResourceId, String> result = (Map<IResourceId, String>) method.invoke(exportService, input);
            return result;
        }

        @Test
        @DisplayName("serializes and scrubs each config")
        void serializesAndScrubs() throws Exception {
            var resId = testResourceId("r1", 1);
            Map<IResourceId, Object> input = Map.of(resId, "configObj");

            when(jsonSerialization.serialize("configObj")).thenReturn("{\"key\":\"val\"}");
            when(secretScrubber.scrubJson("{\"key\":\"val\"}")).thenReturn("{\"key\":\"REDACTED\"}");

            Map<IResourceId, String> result = invokeConvert(input);

            assertEquals(1, result.size());
            assertEquals("{\"key\":\"REDACTED\"}", result.get(resId));
            verify(secretScrubber).scrubJson("{\"key\":\"val\"}");
        }

        @Test
        @DisplayName("a configuration that cannot be serialized fails the export instead of writing an empty file (E9)")
        void serializationFailure() throws Exception {
            var resId = testResourceId("r1", 1);
            Map<IResourceId, Object> input = Map.of(resId, "bad");

            when(jsonSerialization.serialize("bad")).thenThrow(new IOException("fail"));

            Throwable thrown = assertThrows(InvocationTargetException.class, () -> invokeConvert(input));
            var failure = assertInstanceOf(WebApplicationException.class, thrown.getCause());
            assertEquals(422, failure.getResponse().getStatus(), "the stored resource is the problem, and the message names it");
            assertTrue(failure.getMessage().contains("r1"), failure.getMessage());
        }

        private Map<IResourceId, String> invokeConvert(Map<IResourceId, ?> input, Set<String> selectedIds) throws Exception {
            Method method = RestExportService.class.getDeclaredMethod("convertConfigsToString", Map.class, Set.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<IResourceId, String> result = (Map<IResourceId, String>) method.invoke(exportService, input, selectedIds);
            return result;
        }

        @Test
        @DisplayName("a configuration the selection leaves out is dropped when it cannot be serialized; a selected one still fails")
        void unselectedSerializationFailureIsLeftOut() throws Exception {
            var kept = testResourceId("r1", 1);
            var left = testResourceId("r2", 1);
            Map<IResourceId, Object> input = new LinkedHashMap<>();
            input.put(kept, "good");
            input.put(left, "bad");
            when(jsonSerialization.serialize("good")).thenReturn("{}");
            when(secretScrubber.scrubJson("{}")).thenReturn("{}");
            when(jsonSerialization.serialize("bad")).thenThrow(new IOException("fail"));

            assertEquals(Map.of(kept, "{}"), invokeConvert(input, Set.of("r1")));

            Throwable thrown = assertThrows(InvocationTargetException.class, () -> invokeConvert(input, Set.of("r1", "r2")));
            assertEquals(422, assertInstanceOf(WebApplicationException.class, thrown.getCause()).getResponse().getStatus());
        }
    }

    // ─── writeConfigs ────────────────────────────────────────────

    @Nested
    @DisplayName("writeConfigs")
    class WriteConfigs {

        private void invokeWrite(Path dir, Map<IResourceId, String> configs) throws Exception {
            Method method = RestExportService.class.getDeclaredMethod("writeConfigs", Path.class, Map.class, String.class);
            method.setAccessible(true);
            method.invoke(exportService, dir, configs, "langchain");
        }

        @Test
        @DisplayName("S7: a config without a descriptor row is still exported, as before")
        void missingDescriptorIsTolerated() throws Exception {
            Path dir = Files.createTempDirectory("export-configs");
            when(documentDescriptorStore.readDescriptorWithHistory("r1", 1)).thenThrow(new IResourceStore.ResourceNotFoundException("none"));

            invokeWrite(dir, Map.of(testResourceId("r1", 1), "{}"));

            assertTrue(Files.exists(dir.resolve("r1.langchain.json")));
        }

        @Test
        @DisplayName("a descriptor the store cannot read fails the export (500)")
        void storeFailureFails() throws Exception {
            Path dir = Files.createTempDirectory("export-configs");
            when(documentDescriptorStore.readDescriptorWithHistory("r1", 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));

            Throwable thrown = assertThrows(InvocationTargetException.class, () -> invokeWrite(dir, Map.of(testResourceId("r1", 1), "{}")));
            assertEquals(500, assertInstanceOf(WebApplicationException.class, thrown.getCause()).getResponse().getStatus());
        }
    }

    // ─── SNIPPET_REF_PATTERN (via reflection or observable behavior) ───

    @Nested
    @DisplayName("Snippet reference extraction pattern")
    class SnippetRefPattern {

        /**
         * Replicates the private SNIPPET_REF_PATTERN to test regex logic.
         */
        private static final Pattern SNIPPET_REF_PATTERN = Pattern.compile("snippets\\.([a-zA-Z0-9_\\-]+)");

        @Test
        @DisplayName("should match {{snippets.name}} reference")
        void matchDoubleBrace() {
            var matcher = SNIPPET_REF_PATTERN.matcher("Use {{snippets.cautious_mode}} for safety");
            assertTrue(matcher.find());
            assertEquals("cautious_mode", matcher.group(1));
        }

        @Test
        @DisplayName("should match {snippets.name} reference")
        void matchSingleBrace() {
            var matcher = SNIPPET_REF_PATTERN.matcher("{snippets.persona}");
            assertTrue(matcher.find());
            assertEquals("persona", matcher.group(1));
        }

        @Test
        @DisplayName("should extract multiple snippet names")
        void multipleSnippets() {
            String config = "{{snippets.intro}} and {{snippets.outro}} and {snippets.middle_part}";
            var matcher = SNIPPET_REF_PATTERN.matcher(config);
            var names = new ArrayList<String>();
            while (matcher.find()) {
                names.add(matcher.group(1));
            }
            assertEquals(3, names.size());
            assertTrue(names.containsAll(List.of("intro", "outro", "middle_part")));
        }

        @Test
        @DisplayName("should match names with hyphens and digits")
        void namesWithHyphensAndDigits() {
            var matcher = SNIPPET_REF_PATTERN.matcher("{{snippets.my-snippet-v2}}");
            assertTrue(matcher.find());
            assertEquals("my-snippet-v2", matcher.group(1));
        }

        @Test
        @DisplayName("should not match without snippets prefix")
        void noMatch() {
            var matcher = SNIPPET_REF_PATTERN.matcher("{{properties.user_name}}");
            assertFalse(matcher.find());
        }
    }

    // ─── Test Helpers ────────────────────────────────────────────

    private static IResourceId testResourceId(String id, int version) {
        return new IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }
}
