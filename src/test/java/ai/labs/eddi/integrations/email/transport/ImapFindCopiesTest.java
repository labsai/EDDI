/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import jakarta.mail.FetchProfile;
import jakarta.mail.Message;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPMessage;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("a mail is found again among others that carry its Message-ID")
class ImapFindCopiesTest {

    private static final String ID = "<dup@example.com>";
    private static final EmailChannelSettings SETTINGS = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c",
            "host", "imap.x.com", "address", "a@x.com"));

    private IMAPFolder folder;
    private final List<IMAPMessage> messages = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        folder = mock(IMAPFolder.class);
        when(folder.getFullName()).thenReturn("INBOX");
        when(folder.getUIDValidity()).thenReturn(1L);
        when(folder.search(any())).thenAnswer(invocation -> messages.toArray(Message[]::new));
    }

    private IMAPMessage add(String content) throws Exception {
        IMAPMessage message = mock(IMAPMessage.class);
        when(message.getHeader("Message-ID")).thenReturn(new String[]{ID});
        when(message.getSizeLong()).thenReturn((long) content.length());
        doAnswer(invocation -> {
            invocation.<OutputStream>getArgument(0).write(content.getBytes(StandardCharsets.US_ASCII));
            return null;
        }).when(message).writeTo(any());
        messages.add(message);
        when(folder.getUID(message)).thenReturn((long) messages.size());
        return message;
    }

    private String found(String sourceRef, String hash) throws Exception {
        var session = new ImapMailTransport.ImapSession("int-1", mock(IMAPStore.class), folder);
        return new String(session.findByMessageId(ID, SETTINGS, 100, sourceRef, hash).orElseThrow().raw(), StandardCharsets.US_ASCII);
    }

    @Test
    @DisplayName("the one at the place it was seen at is read first, however many others there are")
    void byPlace() throws Exception {
        for (int i = 0; i < 300; i++) {
            add("copy " + i);
        }
        add("the mail");

        assertEquals("the mail", found("imap:INBOX:1:301", null));
        verify(messages.getFirst(), never()).writeTo(any());
    }

    @Test
    @DisplayName("moved since, it is found by its content among many small copies and behind large ones")
    void byContent() throws Exception {
        for (int i = 0; i < 20; i++) {
            add("copy " + i);
            add("l".repeat(90));
        }
        add("the mail");
        String hash = new MailTransport.FoundMessage("the mail".getBytes(StandardCharsets.US_ASCII), null, null).sha256();

        assertEquals("the mail", found("imap:INBOX:9:9", hash));
    }

    @Test
    @DisplayName("a search reads no more than eight messages of the largest size, and says that it stopped")
    void bounded() throws Exception {
        for (int i = 0; i < 20; i++) {
            add("l".repeat(100));
        }

        var stopped = assertThrows(MailboxException.class, () -> found(null, "00".repeat(32)));
        assertEquals(MailboxException.Category.INCOMPLETE, stopped.getCategory());
        verify(messages.get(8), never()).writeTo(any());
    }

    @Test
    @DisplayName("a copy larger than what is left to read is not read to its end, and that is no word about its size")
    void restOfTheBudget() throws Exception {
        add("s".repeat(50));
        for (int i = 0; i < 8; i++) {
            add("l".repeat(100));
        }
        IMAPMessage last = messages.getLast();
        var refused = new AtomicBoolean();
        doAnswer(invocation -> {
            try {
                invocation.<OutputStream>getArgument(0).write(new byte[100]);
            } catch (IOException e) {
                refused.set(true);
                throw e;
            }
            return null;
        }).when(last).writeTo(any());

        var stopped = assertThrows(MailboxException.class, () -> found(null, "00".repeat(32)));

        assertEquals(MailboxException.Category.INCOMPLETE, stopped.getCategory());
        assertTrue(refused.get());
    }

    @Test
    @DisplayName("of very many hits a bounded number is looked at, the one at the known place among them, and the search says so")
    void manyHits() throws Exception {
        IMAPMessage other = add("other");
        when(other.getHeader("Message-ID")).thenReturn(new String[]{"<x" + ID.substring(1)});
        while (messages.size() < 1_500) {
            messages.add(other);
        }
        IMAPMessage mail = add("the mail");
        when(folder.getMessageByUID(messages.size())).thenReturn(mail);

        assertEquals("the mail", found("imap:INBOX:1:" + messages.size(), null));

        var asked = ArgumentCaptor.forClass(Message[].class);
        verify(folder, atLeastOnce()).fetch(asked.capture(), any(FetchProfile.class));
        assertTrue(asked.getAllValues().stream().allMatch(batch -> batch.length <= 100));
        for (String place : new String[]{null, "imap:INBOX:2:1", "imap:INBOX:1:x"}) {
            var stopped = assertThrows(MailboxException.class, () -> found(place, null));
            assertEquals(MailboxException.Category.INCOMPLETE, stopped.getCategory(), "never that it is not there");
        }
    }
}
