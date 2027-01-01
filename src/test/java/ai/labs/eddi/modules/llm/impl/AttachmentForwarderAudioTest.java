/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.Attached;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.File;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService.Support;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link AttachmentForwarder} with {@code audio.extract}, end to end over the
 * real structure service, extractor and an in-memory store: a part's embedded
 * audio reaches a model that hears audio, and is named for one that does not.
 */
@DisplayName("AttachmentForwarder — embedded audio in a part")
class AttachmentForwarderAudioTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long MB = 1024L * 1024;

    private InMemoryAttachmentStore store;
    private ConversationMemory memory;
    private byte[] song;

    @BeforeEach
    void setUp() {
        song = EmbeddedFileFixtures.mp3(5);
        byte[] pdf = EmbeddedFileFixtures.pdf(2, List.of(new Attached(2, 300, File.of("song.mp3", song))),
                List.of(File.of("x.mp3", EmbeddedFileFixtures.exe())));
        store = new InMemoryAttachmentStore().put(REF, "talk.pdf", "application/pdf", pdf, CONV);
        memory = new ConversationMemory(CONV, AGENT, 1, "user-1");
        Attachment att = new Attachment("application/pdf", "talk.pdf", 0, REF);
        att.getMetadata().putAll(new AttachmentSelector(REF, "2-2", null, null).toMetadata());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(att)));
    }

    private List<Content> send(boolean hears, String documents) throws Exception {
        var structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), new AttachmentTextExtractor(50_000),
                mock(OutboundHttp.class), new SimpleMeterRegistry(), 10 * MB, 20 * MB).withDocuments(structure, DocumentSettings.none());
        var config = EffectiveDocumentsConfig.resolve(new ObjectMapper().readValue(documents, DocumentsConfig.class), DocumentSettings.none());
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("question")));
        forwarder.forward(messages, memory, "gemini", "gemini-2.5-pro", Support.OFF, Support.OFF, hears ? Support.ON : Support.OFF, true,
                config);
        List<Content> contents = ((UserMessage) messages.getLast()).contents();
        return contents.subList(1, contents.size());
    }

    @Test
    @DisplayName("a model that hears audio gets the clip after its announcement")
    void hears() throws Exception {
        List<Content> contents = send(true, "{\"audio\":{\"extract\":true}}");

        AudioContent audio = contents.stream().filter(AudioContent.class::isInstance).map(AudioContent.class::cast).findFirst().orElseThrow();
        assertEquals(Base64.getEncoder().encodeToString(song), audio.audio().base64Data());
        String before = assertInstanceOf(TextContent.class, contents.get(contents.indexOf(audio) - 1)).text();
        assertTrue(before.contains("Text on page 2 before the file\n[Audio 'song.mp3', 0:05]"), before);
        assertEquals(1, store.derivedRefs(REF, Derivation.Kind.AUDIO).size(), "the executable is never stored");
    }

    @Test
    @DisplayName("a model that does not hear audio reads the announcement only")
    void deaf() throws Exception {
        List<Content> contents = send(false, "{\"audio\":{\"extract\":true}}");

        assertTrue(contents.stream().noneMatch(AudioContent.class::isInstance));
        String all = contents.stream().filter(TextContent.class::isInstance).map(c -> ((TextContent) c).text()).reduce("", String::concat);
        assertTrue(all.contains("[Audio 'song.mp3', 0:05, not transcribed]"), all);
    }

    @Test
    @DisplayName("without audio.extract the part goes as its text, and nothing is enumerated or stored")
    void off() throws Exception {
        List<Content> contents = send(true, "{}");

        assertTrue(contents.stream().noneMatch(AudioContent.class::isInstance));
        assertTrue(store.derivedRefs(REF, Derivation.Kind.AUDIO).isEmpty());
    }
}
