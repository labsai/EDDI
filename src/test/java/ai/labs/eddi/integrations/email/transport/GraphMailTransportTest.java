/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.integrations.email.reply.EmailReplyComposer;
import ai.labs.eddi.integrations.email.transport.MailTransport.Batch;
import ai.labs.eddi.integrations.email.transport.MailTransport.MailboxSession;
import ai.labs.eddi.integrations.microsoft.graph.GraphCall;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Graph mail transport against recorded-shape Graph responses. These are
 * fixtures written from the Microsoft Learn documentation, not recordings of a
 * real tenant: delta ordering, {@code $value} fidelity and Message-ID
 * preservation on send remain unverified.
 */
class GraphMailTransportTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
    private static final String FOLDER = "AAMkAGInbox==";
    private static final String BASE = "https://graph.microsoft.com/v1.0";
    private static final String FOLDER_ENCODED = "AAMkAGInbox%3D%3D";

    private GraphClient graph;
    private GraphMailTransport transport;
    private EmailChannelSettings settings;

    @BeforeEach
    void setUp() throws Exception {
        graph = mock(GraphClient.class);
        transport = new GraphMailTransport(graph, () -> NOW);
        settings = settings(Map.of());
        when(graph.getJson(any(), eq("/users/support%40example.com/mailFolders/inbox?$select=id"))).thenReturn(json("{\"id\":\"" + FOLDER + "\"}"));
    }

    private static EmailChannelSettings settings(Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail", "address",
                "support@example.com", "processedAction", "move:EDDI Processed"));
        pc.putAll(extra);
        return EmailChannelSettings.from(pc);
    }

    private static JsonNode json(String text) throws Exception {
        return JSON.readTree(text);
    }

    private static String item(String id, String received) {
        return "{\"id\":\"" + id + "\",\"internetMessageId\":\"<" + id + "@example.com>\",\"receivedDateTime\":\"" + received + "\"}";
    }

    private static JsonNode page(String nextLink, String deltaLink, String... items) throws Exception {
        String links = (nextLink != null ? ",\"@odata.nextLink\":\"" + nextLink + "\"" : "")
                + (deltaLink != null ? ",\"@odata.deltaLink\":\"" + deltaLink + "\"" : "");
        return json("{\"value\":[" + String.join(",", items) + "]" + links + "}");
    }

    private MailboxSession open() throws Exception {
        return transport.open("int-1", settings);
    }

    @Nested
    class Delta {
        @Test
        void startsAfterExistingMailWithAFilteredCreatedOnlyDelta() throws Exception {
            MailboxSession session = open();
            MailboxCursor start = session.startCursor();
            assertEquals(EmailChannelSettings.TRANSPORT_GRAPH, start.transport());
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d1"));
            Batch batch = session.messagesAfter(start, 100);
            assertTrue(batch.entries().isEmpty());
            ArgumentCaptor<String> request = ArgumentCaptor.forClass(String.class);
            verify(graph, atLeastOnce()).getJson(any(), request.capture());
            String delta = request.getAllValues().getLast();
            assertTrue(delta.contains("changeType=created"), delta);
            assertTrue(delta.contains("$filter=receivedDateTime%20ge%202026-12-03T10%3A00%3A00Z"), delta);
            // Nothing listed, but the position moved to the delta link.
            assertEquals(BASE + "/delta?$deltatoken=d1", GraphCursor.parse(batch.end()).orElseThrow().link());
            assertFalse(batch.cursorReset());
        }

        @Test
        void everyRequestAsksForImmutableIds() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d1", item("m1", "2026-12-03T10:01:00Z")));
            Batch batch = session.messagesAfter(session.startCursor(), 100);
            when(graph.getBytes(any(), anyString(), anyLong())).thenReturn("raw".getBytes(StandardCharsets.UTF_8));
            batch.entries().getFirst().message().fetchRaw(1000);
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?"))).thenReturn(json("{\"value\":[]}"));
            when(graph.postJson(any(), anyString(), any())).thenReturn(json("{\"id\":\"target\"}"));
            session.markProcessed(batch.entries().getFirst().message(), settings);
            ArgumentCaptor<GraphCall> calls = ArgumentCaptor.forClass(GraphCall.class);
            verify(graph, atLeastOnce()).getJson(calls.capture(), anyString());
            verify(graph, atLeastOnce()).getBytes(calls.capture(), anyString(), anyLong());
            verify(graph, atLeastOnce()).postJson(calls.capture(), anyString(), any());
            for (GraphCall call : calls.getAllValues()) {
                assertTrue(call.headers().getOrDefault("Prefer", "").contains("IdType=\"ImmutableId\""), call.toString());
                assertEquals("support@example.com", call.concurrencyKey());
            }
        }

        @Test
        void skipsRemovedEntriesAndOrdersByReceivedTime() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/"))).thenReturn(json("{\"id\":\"" + FOLDER + "\"}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d1", item("late", "2026-12-03T10:05:00Z"),
                            "{\"id\":\"gone\",\"@removed\":{\"reason\":\"deleted\"}}", item("early", "2026-12-03T10:01:00Z")));
            Batch batch = session.messagesAfter(session.startCursor(), 100);
            assertEquals(List.of("graph:early", "graph:late"), batch.entries().stream().map(e -> e.message().sourceRef()).toList());
            assertEquals("<early@example.com>", batch.entries().getFirst().message().envelopeMessageId());
            assertEquals(Instant.parse("2026-12-03T10:01:00Z"), batch.entries().getFirst().message().internalDate());
            assertFalse(batch.entries().getFirst().message().alreadyProcessed());
        }

        @Test
        void onlyTheLastEntryOfAPageMovesToTheNextLink() throws Exception {
            MailboxSession session = open();
            MailboxCursor start = session.startCursor();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(BASE + "/delta?$skiptoken=p2", null, item("a", "2026-12-03T10:01:00Z"), item("b", "2026-12-03T10:02:00Z")));
            when(graph.getJson(any(), eq(BASE + "/delta?$skiptoken=p2"))).thenReturn(page(null, BASE + "/delta?$deltatoken=d2", item("c",
                    "2026-12-03T10:03:00Z")));
            Batch batch = session.messagesAfter(start, 100);
            assertEquals(3, batch.entries().size());
            GraphCursor first = GraphCursor.parse(batch.entries().get(0).settles()).orElseThrow();
            GraphCursor second = GraphCursor.parse(batch.entries().get(1).settles()).orElseThrow();
            GraphCursor third = GraphCursor.parse(batch.entries().get(2).settles()).orElseThrow();
            // Inside page 1: still page 1's request, with "a" settled.
            assertEquals(null, first.link());
            assertEquals(Set.of(GraphCursor.key("a")), first.settled());
            // Last of page 1: page 2, nothing of it settled.
            assertEquals(BASE + "/delta?$skiptoken=p2", second.link());
            assertEquals(Set.of(), second.settled());
            assertEquals(BASE + "/delta?$deltatoken=d2", third.link());
            assertEquals(third, GraphCursor.parse(batch.end()).orElseThrow());
        }

        @Test
        void aStopInsideAPageResumesWithoutTheSettledMessages() throws Exception {
            MailboxSession session = open();
            String pageLink = BASE + "/delta?$skiptoken=p1";
            MailboxCursor midPage = GraphCursor.start("support@example.com", FOLDER, NOW)
                    .at(pageLink, Set.of(GraphCursor.key("a"), GraphCursor.key("b")))
                    .toMailboxCursor();
            when(graph.getJson(any(), eq(pageLink))).thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("c", "2026-12-03T10:03:00Z"),
                    item("a", "2026-12-03T10:01:00Z"), item("b", "2026-12-03T10:02:00Z")));
            Batch batch = session.messagesAfter(midPage, 100);
            assertEquals(List.of("graph:c"), batch.entries().stream().map(e -> e.message().sourceRef()).toList());
            assertFalse(batch.cursorReset());
        }

        @Test
        void aPageListedAgainWithAnotherMessageLosesNothing() throws Exception {
            // Page 1 is re-requested (its link is the initial request) and now also holds
            // "early", received before the settled "b": it must not be skipped.
            MailboxSession session = open();
            MailboxCursor midPage = GraphCursor.start("support@example.com", FOLDER, NOW).at(null, Set.of(GraphCursor.key("b"))).toMailboxCursor();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("b", "2026-12-03T10:02:00Z"), item("early", "2026-12-03T10:00:30Z"),
                            item("c", "2026-12-03T10:03:00Z")));
            Batch batch = session.messagesAfter(midPage, 100);
            assertEquals(List.of("graph:early", "graph:c"), batch.entries().stream().map(e -> e.message().sourceRef()).toList());
        }

        private GraphCursor caughtUp(GraphCursor before, Map<String, String> extra) throws Exception {
            when(graph.getJson(any(), eq(BASE + "/delta?$deltatoken=d1"))).thenReturn(page(null, BASE + "/delta?$deltatoken=d2",
                    item("a", "2026-12-03T09:59:00Z"), item("b", "2026-12-03T10:00:00Z")));
            Batch batch = transport.open("int-1", settings(extra)).messagesAfter(before.toMailboxCursor(), 100);
            assertEquals(2, batch.entries().size());
            assertFalse(batch.cursorReset());
            assertEquals(batch.end(), batch.entries().getLast().settles());
            return GraphCursor.parse(batch.end()).orElseThrow();
        }

        private GraphCursor chain(int listed) {
            return GraphCursor.start("support@example.com", FOLDER, Instant.parse("2026-10-01T00:00:00Z"))
                    .at(BASE + "/delta?$deltatoken=d1", Set.of())
                    .counting(listed);
        }

        @Test
        void aChainCountsWhatItListedAndGoesOnBelowTheLimit() throws Exception {
            GraphCursor end = caughtUp(chain(GraphCursor.RENEW_AFTER - 3), Map.of());
            assertEquals(GraphCursor.RENEW_AFTER - 1, end.listed());
            assertEquals(BASE + "/delta?$deltatoken=d2", end.link());
        }

        @Test
        void aLongChainThatCaughtUpIsReplacedFromAWeekBefore() throws Exception {
            GraphCursor end = caughtUp(chain(GraphCursor.RENEW_AFTER - 2), Map.of());
            assertEquals(chain(0).renewed(NOW.minus(GraphMailTransport.RENEWAL_OVERLAP).getEpochSecond(), NOW), end);
        }

        @Test
        void mailThatCannotBeMovedDoesNotRenewTheChainAgainAndAgain() throws Exception {
            // Every new chain lists it again, so its length alone says nothing.
            // However long listing it took: the time counts from the end of it.
            GraphCursor first = caughtUp(renewedAt(NOW.minus(3, ChronoUnit.DAYS), 3000, -1), Map.of());
            assertEquals(3002, first.listed());
            assertEquals(NOW.getEpochSecond(), first.renewedAt());
            assertEquals(3002, first.caughtUp());
            assertEquals(3999, caughtUp(renewedAt(NOW.minus(1, ChronoUnit.HOURS), 3997, 3002), Map.of()).listed());
            assertEquals(0, caughtUp(renewedAt(NOW.minus(1, ChronoUnit.DAYS), 3000, 3000), Map.of()).listed());
        }

        @Test
        void aBusyMailboxRenewsItsChainAgainTheSameDay() throws Exception {
            // Or it would reach Microsoft's cap, and new mail would wait for the next day.
            Instant hourAgo = NOW.minus(1, ChronoUnit.HOURS);
            assertEquals(0, caughtUp(renewedAt(hourAgo, GraphCursor.RENEW_AFTER, 100), Map.of()).listed());
            assertEquals(0, caughtUp(renewedAt(hourAgo, 4000, 3002), Map.of()).listed());
        }

        @Test
        void aChainCutShortIsListedAgainAfterAnHour() throws Exception {
            transport.ledgerRetention = Duration.ofDays(3650);
            int cap = GraphCursor.CHAIN_CAP;
            GraphCursor again = caughtUp(renewedAt(NOW.minus(1, ChronoUnit.HOURS), cap, cap), Map.of());
            assertEquals(0, again.listed());
            assertEquals(chain(0).floor(), again.floor(), "the same start, for what was left out");
            assertEquals(5002, caughtUp(renewedAt(NOW.minus(5, ChronoUnit.MINUTES), cap, cap), Map.of()).listed());
            assertEquals(5002, caughtUp(renewedAt(NOW.minus(3, ChronoUnit.HOURS), cap, -1), Map.of()).listed(),
                    "listing it took hours: not again at once");
        }

        @Test
        void aChainThatGrewToTheCapAfterItCaughtUpDoesNotStartOver() throws Exception {
            transport.ledgerRetention = Duration.ofDays(3650);
            GraphCursor next = caughtUp(renewedAt(NOW.minus(1, ChronoUnit.HOURS), GraphCursor.CHAIN_CAP, 3900), Map.of());
            assertEquals(0, next.listed());
            assertEquals(NOW.minus(GraphMailTransport.RENEWAL_OVERLAP).getEpochSecond(), next.floor());
        }

        @Test
        void afterAPauseANewChainReachesBackToBeforeIt() throws Exception {
            // The round after the pause may have been cut at the cap: what it left out
            // arrived during the pause.
            GraphCursor before = chain(100).atEnd(NOW.minus(10, ChronoUnit.DAYS)).counting(GraphCursor.CHAIN_CAP);
            GraphCursor next = caughtUp(before, Map.of());
            assertEquals(0, next.listed());
            assertEquals(NOW.minus(10, ChronoUnit.DAYS).minus(GraphMailTransport.RENEWAL_OVERLAP).getEpochSecond(), next.floor());
            transport.ledgerRetention = Duration.ofDays(3);
            assertEquals(NOW.minus(2, ChronoUnit.DAYS).getEpochSecond(), caughtUp(before, Map.of()).floor(), "never beyond the ledger");
        }

        @Test
        void aRetentionOfZeroMeansTheDefault() throws Exception {
            transport.ledgerRetention = Duration.ZERO;
            assertEquals(NOW.minus(GraphMailTransport.RENEWAL_OVERLAP).getEpochSecond(),
                    caughtUp(chain(GraphCursor.RENEW_AFTER), Map.of()).floor());
        }

        private GraphCursor renewedAt(Instant when, int listed, int caughtUp) {
            GraphCursor chain = chain(0).renewed(chain(0).floor(), when).at(BASE + "/delta?$deltatoken=d1", Set.of());
            return caughtUp < 0 ? chain.counting(listed) : chain.counting(caughtUp).atEnd(when).counting(listed - caughtUp).atEnd(NOW);
        }

        @Test
        void aNewChainNeverReachesBackBeyondWhatTheLedgerKnows() throws Exception {
            transport.ledgerRetention = Duration.ofDays(3);
            long twoDays = NOW.minus(2, ChronoUnit.DAYS).getEpochSecond();
            assertEquals(twoDays, caughtUp(chain(GraphCursor.RENEW_AFTER), Map.of()).floor());
            assertEquals(twoDays, caughtUp(chain(GraphCursor.CHAIN_CAP), Map.of()).floor());
        }

        @Test
        void aLongChainIsNotReplacedWhileMorePagesFollow() throws Exception {
            when(graph.getJson(any(), eq(BASE + "/delta?$deltatoken=d1")))
                    .thenReturn(page(BASE + "/delta?$skiptoken=p2", null, item("a", "2026-12-03T09:59:00Z")));
            Batch batch = open().messagesAfter(chain(GraphCursor.CHAIN_CAP).toMailboxCursor(), 1);
            assertEquals(BASE + "/delta?$skiptoken=p2", GraphCursor.parse(batch.end()).orElseThrow().link());
        }

        @Test
        void aChainAtMicrosoftsCapIsListedAgainFromItsFloor() throws Exception {
            transport.ledgerRetention = Duration.ofDays(3650);
            GraphCursor before = chain(GraphCursor.CHAIN_CAP - 2);
            assertEquals(before.renewed(before.floor(), NOW), caughtUp(before, Map.of()));
        }

        @Test
        void aCursorWithoutACountIsReplacedOnceItCaughtUp() throws Exception {
            String[] parts = chain(7).toMailboxCursor().position().split("\\|", -1);
            parts[4] = "";
            MailboxCursor old = new MailboxCursor(EmailChannelSettings.TRANSPORT_GRAPH, String.join("|", parts));
            GraphCursor parsed = GraphCursor.parse(old).orElseThrow();
            assertEquals(GraphCursor.RENEW_AFTER, parsed.listed());
            assertEquals(NOW.minus(GraphMailTransport.RENEWAL_OVERLAP).getEpochSecond(), caughtUp(parsed, Map.of()).floor());
        }

        @Test
        void anOlderWorkerCanStillContinueTheCursor() throws Exception {
            // Before the counters it read exactly six parts, and only compared the settled
            // entries with message keys.
            GraphCursor cursor = chain(0).renewed(chain(0).floor(), NOW).at(BASE + "/delta?$deltatoken=d1", Set.of(GraphCursor.key("a")))
                    .counting(3000).atEnd(NOW);
            String position = cursor.toMailboxCursor().position();
            assertEquals(6, position.split("\\|", -1).length, position);
            assertEquals(cursor, GraphCursor.parse(cursor.toMailboxCursor()).orElseThrow());
        }

        @Test
        void aRenewalAfterAPauseLongerThanTheLedgerRemembersSaysSo() throws Exception {
            List<String> logged = new ArrayList<>();
            Handler handler = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    logged.add(String.valueOf(record.getMessage()));
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            };
            Logger logger = Logger.getLogger(GraphMailTransport.class.getName());
            Level level = logger.getLevel();
            logger.setLevel(Level.ALL);
            logger.addHandler(handler);
            try {
                caughtUp(chain(100).atEnd(NOW.minus(10, ChronoUnit.DAYS)).counting(GraphCursor.CHAIN_CAP), Map.of());
                assertTrue(logged.stream().noneMatch(m -> m.contains("not listing mail received before")), logged.toString());

                caughtUp(chain(100).atEnd(NOW.minus(40, ChronoUnit.DAYS)).counting(GraphCursor.CHAIN_CAP), Map.of());
                assertEquals(1, logged.stream().filter(m -> m.contains("not listing mail received before")).count(), logged.toString());
            } finally {
                logger.removeHandler(handler);
                logger.setLevel(level);
            }
        }

        private GraphCursor listedFrom(GraphCursor cursor) throws Exception {
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d2"));
            Batch batch = open().messagesAfter(cursor.toMailboxCursor(), 100);
            return GraphCursor.parse(batch.end()).orElseThrow();
        }

        @Test
        void aChainThatStartsAfterALongPauseDoesNotReachBeyondTheLedger() throws Exception {
            GraphCursor old = GraphCursor.start("support@example.com", FOLDER, NOW.minus(40, ChronoUnit.DAYS));
            assertEquals(NOW.minus(29, ChronoUnit.DAYS).getEpochSecond(), listedFrom(old).floor());
            ArgumentCaptor<String> request = ArgumentCaptor.forClass(String.class);
            verify(graph, atLeastOnce()).getJson(any(), request.capture());
            assertTrue(request.getAllValues().getLast().contains("receivedDateTime%20ge%202026-11-04T10%3A00%3A00Z"),
                    request.getAllValues().getLast());
        }

        @Test
        void aFloorAtTheEdgeOfTheWindowIsKeptByTheNextPoll() throws Exception {
            // A renewal sets the floor to exactly the window; it is listed a poll later.
            transport = new GraphMailTransport(graph, () -> NOW.plus(1, ChronoUnit.MINUTES));
            Instant floor = NOW.minus(29, ChronoUnit.DAYS);
            assertEquals(floor.getEpochSecond(), listedFrom(GraphCursor.start("support@example.com", FOLDER, floor)).floor());
        }

        @Test
        void theReplayWindowNeverExceedsTheRetention() throws Exception {
            transport.ledgerRetention = Duration.ofMinutes(30);
            assertEquals(NOW.minus(30, ChronoUnit.MINUTES).getEpochSecond(), caughtUp(chain(GraphCursor.CHAIN_CAP), Map.of()).floor());
        }

        @Test
        void aCursorRoundTripsItsSettledKeys() throws Exception {
            GraphCursor cursor = GraphCursor.start("support@example.com", FOLDER, NOW).at(BASE + "/delta?$skiptoken=x|y",
                    Set.of(GraphCursor.key("a"), GraphCursor.key("b")));
            assertEquals(cursor, GraphCursor.parse(cursor.toMailboxCursor()).orElseThrow());
            assertFalse(cursor.toString().contains("skiptoken"));
        }

        @Test
        void aFullBatchEndsAtItsLastEntryNotAtTheNextLink() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("a", "2026-12-03T10:01:00Z"), item("b", "2026-12-03T10:02:00Z"),
                            item("c", "2026-12-03T10:03:00Z")));
            Batch batch = session.messagesAfter(session.startCursor(), 2);
            assertEquals(2, batch.entries().size());
            GraphCursor end = GraphCursor.parse(batch.end()).orElseThrow();
            assertEquals(Set.of(GraphCursor.key("a"), GraphCursor.key("b")), end.settled());
            assertEquals(null, end.link());
        }

        @Test
        void anExpiredTokenRestartsFromTheFloorWithAReset() throws Exception {
            MailboxSession session = open();
            Instant floor = Instant.parse("2026-11-10T00:00:00Z");
            MailboxCursor stale = GraphCursor.start("support@example.com", FOLDER, floor).at(BASE + "/delta?$deltatoken=old", Set.of())
                    .toMailboxCursor();
            when(graph.getJson(any(), eq(BASE + "/delta?$deltatoken=old")))
                    .thenThrow(new GraphException(GraphException.Kind.CURSOR_INVALID, 410, null, null, "gone", null));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=new", item("x", "2026-11-11T00:00:00Z")));
            Batch batch = session.messagesAfter(stale, 100);
            assertTrue(batch.cursorReset());
            assertEquals(1, batch.entries().size());
            ArgumentCaptor<String> request = ArgumentCaptor.forClass(String.class);
            verify(graph, atLeastOnce()).getJson(any(), request.capture());
            assertTrue(request.getAllValues().getLast().contains("2026-11-10T00%3A00%3A00Z"), request.getAllValues().getLast());
        }

        @Test
        void aCursorOfAnotherMailboxOrTransportIsNeverContinued() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d"));
            MailboxCursor otherMailbox = GraphCursor.start("other@example.com", FOLDER, NOW).at(BASE + "/delta?$deltatoken=theirs", Set.of())
                    .toMailboxCursor();
            assertTrue(session.messagesAfter(otherMailbox, 10).cursorReset());
            assertTrue(session.messagesAfter(new MailboxCursor("imap", "1:5"), 10).cursorReset());
            verify(graph, never()).getJson(any(), eq(BASE + "/delta?$deltatoken=theirs"));
        }

        @Test
        void aBadRequestOnAStoredLinkRestartsButNotOnTheInitialRequest() throws Exception {
            MailboxSession session = open();
            MailboxCursor stored = GraphCursor.start("support@example.com", FOLDER, NOW).at(BASE + "/delta?$deltatoken=odd", Set.of())
                    .toMailboxCursor();
            when(graph.getJson(any(), eq(BASE + "/delta?$deltatoken=odd")))
                    .thenThrow(new GraphException(GraphException.Kind.BAD_REQUEST, 400, "BadRequest", null, "bad", null));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=new"));
            assertTrue(session.messagesAfter(stored, 10).cursorReset());

            // The initial request is EDDI's own: a 400 there is a real error, not a stale
            // link.
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenThrow(new GraphException(GraphException.Kind.BAD_REQUEST, 400, "BadRequest", null, "bad", null));
            assertThrows(MailboxException.class, () -> session.messagesAfter(session.startCursor(), 10));
        }

        @Test
        void otherFailuresAreNotResets() throws Exception {
            MailboxSession session = open();
            MailboxCursor cursor = GraphCursor.start("support@example.com", FOLDER, NOW).at(BASE + "/delta?$deltatoken=t", Set.of())
                    .toMailboxCursor();
            when(graph.getJson(any(), eq(BASE + "/delta?$deltatoken=t")))
                    .thenThrow(new GraphException(GraphException.Kind.THROTTLED, 429, null, null, "slow down", null));
            MailboxException e = assertThrows(MailboxException.class, () -> session.messagesAfter(cursor, 10));
            assertEquals(MailboxException.Category.CONNECTION, e.getCategory());
        }

        @Test
        void aForbiddenFolderFailsTheOpenAsAuthentication() throws Exception {
            when(graph.getJson(any(), eq("/users/support%40example.com/mailFolders/inbox?$select=id")))
                    .thenThrow(new GraphException(GraphException.Kind.FORBIDDEN, 403, "ErrorAccessDenied", null, "denied", null));
            MailboxException e = assertThrows(MailboxException.class, () -> open());
            assertEquals(MailboxException.Category.AUTHENTICATION, e.getCategory());
        }

        @Test
        void aMissingFolderFailsTheOpenAsFolder() throws Exception {
            EmailChannelSettings nested = settings(Map.of("folder", "Support/Queue"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter="))).thenReturn(json("{\"value\":[]}"));
            MailboxException e = assertThrows(MailboxException.class, () -> transport.open("int-1", nested));
            assertEquals(MailboxException.Category.FOLDER, e.getCategory());
            verify(graph, never()).postJson(any(), anyString(), any());
        }

        @Test
        void anotherMailboxDoesNotInheritTheFloor() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d"));
            MailboxCursor old = GraphCursor.start("other@example.com", FOLDER, Instant.parse("2026-01-01T00:00:00Z"))
                    .at(BASE + "/delta?$deltatoken=theirs", Set.of())
                    .toMailboxCursor();
            Batch batch = session.messagesAfter(old, 10);
            assertTrue(batch.cursorReset());
            // The rescan covers the last day before NOW, not the other mailbox's chain
            // since January.
            assertEquals(NOW.minusSeconds(86_400).getEpochSecond(), GraphCursor.parse(batch.start()).orElseThrow().floor());
        }

        @Test
        void aBadRequestOnALaterPageOfOneListingIsAnErrorNotAReset() throws Exception {
            MailboxSession session = open();
            MailboxCursor stored = GraphCursor.start("support@example.com", FOLDER, NOW).at(BASE + "/delta?$skiptoken=p1", Set.of())
                    .toMailboxCursor();
            when(graph.getJson(any(), eq(BASE + "/delta?$skiptoken=p1")))
                    .thenReturn(page(BASE + "/delta?$skiptoken=p2", null, item("a", "2026-12-03T10:01:00Z")));
            when(graph.getJson(any(), eq(BASE + "/delta?$skiptoken=p2")))
                    .thenThrow(new GraphException(GraphException.Kind.BAD_REQUEST, 400, "BadRequest", null, "bad", null));
            assertThrows(MailboxException.class, () -> session.messagesAfter(stored, 100));
            verify(graph, never()).getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?"));
        }

        @Test
        void aDeltaLinkTooLongToStoreFailsWithAReason() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=" + "x".repeat(MailboxCursor.MAX_POSITION_LENGTH)));
            MailboxException e = assertThrows(MailboxException.class, () -> session.messagesAfter(session.startCursor(), 10));
            assertTrue(e.getMessage().contains("cannot be stored"), e.getMessage());
        }
    }

    @Nested
    class Marking {
        @Test
        void movesToTheResolvedFolderAndCreatesItOnce() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("m1", "2026-12-03T10:01:00Z"), item("m2", "2026-12-03T10:02:00Z")));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter=displayName"))).thenReturn(json("{\"value\":[]}"));
            when(graph.postJson(any(), eq("/users/support%40example.com/mailFolders"), any())).thenReturn(json("{\"id\":\"processed-id\"}"));
            Batch batch = session.messagesAfter(session.startCursor(), 10);
            assertEquals(MailTransport.MarkResult.MOVED, session.markProcessed(batch.entries().get(0).message(), settings));
            assertEquals(MailTransport.MarkResult.MOVED, session.markProcessed(batch.entries().get(1).message(), settings));
            verify(graph).postJson(any(), eq("/users/support%40example.com/mailFolders"), eq(Map.of("displayName", "EDDI Processed")));
            verify(graph).postJson(any(), eq("/users/support%40example.com/messages/m1/move"), eq(Map.of("destinationId", "processed-id")));
            verify(graph).postJson(any(), eq("/users/support%40example.com/messages/m2/move"), eq(Map.of("destinationId", "processed-id")));
        }

        @Test
        void neverDeletesOrMarksRead() throws Exception {
            // The transport has no call that would: every write is a folder create or a
            // move.
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("m1", "2026-12-03T10:01:00Z")));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter=displayName")))
                    .thenReturn(json("{\"value\":[{\"id\":\"p\",\"displayName\":\"eddi processed\"}]}"));
            Batch batch = session.messagesAfter(session.startCursor(), 10);
            session.markProcessed(batch.entries().getFirst().message(), settings);
            ArgumentCaptor<String> paths = ArgumentCaptor.forClass(String.class);
            verify(graph).postJson(any(), paths.capture(), any());
            assertEquals(List.of("/users/support%40example.com/messages/m1/move"), paths.getAllValues());
        }

        @Test
        void aPathMayStartAtAWellKnownFolder() throws Exception {
            // "Inbox/Support": the Inbox by its well-known name, whatever the mailbox's
            // language calls it.
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/inbox/childFolders?$filter=")))
                    .thenReturn(json("{\"value\":[]}"));
            when(graph.getJson(any(), eq("/users/support%40example.com/mailFolders/" + FOLDER_ENCODED + "/childFolders?$filter="
                    + GraphClient.query("displayName eq 'Support'") + "&$select=id,displayName&$top=10")))
                    .thenReturn(json("{\"value\":[{\"id\":\"support-id\",\"displayName\":\"Support\"}]}"));
            assertEquals(Optional.of("support-id"), transport.resolveFolder(settings, "Inbox/Support", false));
        }

        @Test
        void resolvesANestedPath() throws Exception {
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter=")))
                    .thenReturn(json("{\"value\":[{\"id\":\"parent\",\"displayName\":\"Support\"}]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/parent/childFolders?$filter=")))
                    .thenReturn(json("{\"value\":[{\"id\":\"child\",\"displayName\":\"Done\"}]}"));
            assertEquals(Optional.of("child"), transport.resolveFolder(settings, "Support/Done", false));
            verify(graph, never()).postJson(any(), anyString(), any());
        }
    }

    @Nested
    class Recovery {
        @Test
        void findsByExactMessageIdInTheMoveFolder() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages?$filter=")))
                    .thenReturn(json("{\"value\":[]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter=displayName")))
                    .thenReturn(json("{\"value\":[{\"id\":\"moved\",\"displayName\":\"EDDI Processed\"}]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/moved/messages?$filter=")))
                    .thenReturn(json("{\"value\":[" + item("near", "2026-12-03T10:00:00Z").replace("<near@", "<x-near@") + ","
                            + item("exact", "2026-12-03T10:01:00Z") + "]}"));
            when(graph.getBytes(any(), eq("/users/support%40example.com/messages/exact/$value"), eq(5000L)))
                    .thenReturn("mime".getBytes(StandardCharsets.UTF_8));
            Optional<MailTransport.FoundMessage> found = session.findByMessageId("<exact@example.com>", settings, 5000);
            assertTrue(found.isPresent());
            assertArrayEquals("mime".getBytes(StandardCharsets.UTF_8), found.get().raw());
            assertEquals("graph:exact", found.get().sourceRef());
        }

        @Test
        void quotesInTheMessageIdAreEscaped() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/"))).thenReturn(json("{\"value\":[]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?"))).thenReturn(json("{\"value\":[]}"));
            session.findByMessageId("<a'b@example.com>", settings, 10);
            ArgumentCaptor<String> request = ArgumentCaptor.forClass(String.class);
            verify(graph, atLeastOnce()).getJson(any(), request.capture());
            assertTrue(request.getAllValues().stream().anyMatch(r -> r.contains(GraphClient.query("'<a''b@example.com>'"))),
                    request.getAllValues().toString());
        }

        @Test
        void aMessageDeletedAfterListingIsGone() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("deleted", "2026-12-03T10:01:00Z")));
            when(graph.getBytes(any(), anyString(), anyLong()))
                    .thenThrow(new GraphException(GraphException.Kind.NOT_FOUND, 404, null, null, "gone", null));
            var message = session.messagesAfter(session.startCursor(), 1).entries().getFirst().message();
            assertEquals(MailboxException.Category.GONE, assertThrows(MailboxException.class, () -> message.fetchRaw(10)).getCategory());
        }

        @Test
        void aMessageDeletedBetweenSearchAndFetchIsNotFound() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages?$filter=")))
                    .thenReturn(json("{\"value\":[" + item("exact", "2026-12-03T10:01:00Z") + "]}"));
            when(graph.getBytes(any(), anyString(), anyLong()))
                    .thenThrow(new GraphException(GraphException.Kind.NOT_FOUND, 404, null, null, "gone", null));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders?$filter=displayName")))
                    .thenReturn(json("{\"value\":[]}"));
            assertEquals(Optional.empty(), session.findByMessageId("<exact@example.com>", settings, 5000));
        }

        @Test
        void aTooLargeMessageIsReportedAsSuch() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("big", "2026-12-03T10:01:00Z")));
            when(graph.getBytes(any(), anyString(), anyLong())).thenThrow(new GraphException(GraphException.Kind.TOO_LARGE, "big", null));
            var message = session.messagesAfter(session.startCursor(), 1).entries().getFirst().message();
            assertEquals(MailboxException.Category.TOO_LARGE, assertThrows(MailboxException.class, () -> message.fetchRaw(10)).getCategory());
        }
    }

    @Nested
    class HeldMail {
        private static final String ROOT_FILTER = "/users/support%40example.com/mailFolders?$filter=";
        private static final String INBOX_SEARCH = "/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages?$filter=";

        private static byte[] mail(String messageId, String body) {
            return ("Message-ID: " + messageId + "\r\nFrom: alice@example.org\r\nSubject: hi\r\n\r\n" + body + "\r\n")
                    .getBytes(StandardCharsets.UTF_8);
        }

        private static String sha(byte[] raw) throws Exception {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        }

        private static String hit(String id, String messageId) {
            return "{\"id\":\"" + id + "\",\"internetMessageId\":\"" + messageId + "\",\"receivedDateTime\":\"2026-12-03T10:01:00Z\"}";
        }

        private void bytes(String id, byte[] raw) throws Exception {
            when(graph.getBytes(any(), eq("/users/support%40example.com/messages/" + id + "/$value"), anyLong())).thenReturn(raw);
        }

        /** The processed folder at the root, {@code EDDI/Held} under {@code EDDI}. */
        private void folders() throws Exception {
            when(graph.getJson(any(), startsWith(ROOT_FILTER))).thenReturn(
                    json("{\"value\":[{\"id\":\"processed\",\"displayName\":\"EDDI Processed\"},{\"id\":\"eddi\",\"displayName\":\"EDDI\"}]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/eddi/childFolders?$filter=")))
                    .thenReturn(json("{\"value\":[{\"id\":\"held\",\"displayName\":\"Held\"}]}"));
        }

        private void search(String folderPath, String... hits) throws Exception {
            when(graph.getJson(any(), startsWith(folderPath))).thenReturn(json("{\"value\":[" + String.join(",", hits) + "]}"));
        }

        @Test
        void heldMailMovesToTheHeldFolderCreatedOnceAndProcessedMailStaysApart() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("m1", "2026-12-03T10:01:00Z"), item("m2", "2026-12-03T10:02:00Z"),
                            item("m3", "2026-12-03T10:03:00Z")));
            when(graph.getJson(any(), startsWith(ROOT_FILTER))).thenReturn(json("{\"value\":[]}"));
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/eddi/childFolders?$filter=")))
                    .thenReturn(json("{\"value\":[]}"));
            when(graph.postJson(any(), eq("/users/support%40example.com/mailFolders"), eq(Map.of("displayName", "EDDI"))))
                    .thenReturn(json("{\"id\":\"eddi\"}"));
            when(graph.postJson(any(), eq("/users/support%40example.com/mailFolders/eddi/childFolders"), eq(Map.of("displayName", "Held"))))
                    .thenReturn(json("{\"id\":\"held-id\"}"));
            when(graph.postJson(any(), eq("/users/support%40example.com/mailFolders"), eq(Map.of("displayName", "EDDI Processed"))))
                    .thenReturn(json("{\"id\":\"processed-id\"}"));
            Batch batch = session.messagesAfter(session.startCursor(), 10);

            assertEquals(MailTransport.MarkResult.MOVED, session.markHeld(batch.entries().get(0).message(), settings));
            assertEquals(MailTransport.MarkResult.MOVED, session.markHeld(batch.entries().get(1).message(), settings));
            assertEquals(MailTransport.MarkResult.MOVED, session.markProcessed(batch.entries().get(2).message(), settings));

            verify(graph, times(1)).postJson(any(), eq("/users/support%40example.com/mailFolders/eddi/childFolders"),
                    eq(Map.of("displayName", "Held")));
            verify(graph).postJson(any(), eq("/users/support%40example.com/messages/m1/move"), eq(Map.of("destinationId", "held-id")));
            verify(graph).postJson(any(), eq("/users/support%40example.com/messages/m2/move"), eq(Map.of("destinationId", "held-id")));
            verify(graph).postJson(any(), eq("/users/support%40example.com/messages/m3/move"), eq(Map.of("destinationId", "processed-id")));
        }

        @Test
        void aHeldFolderThatCannotBeCreatedFailsAsFolder() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith("/users/support%40example.com/mailFolders/AAMkAGInbox%3D%3D/messages/delta?")))
                    .thenReturn(page(null, BASE + "/delta?$deltatoken=d", item("m1", "2026-12-03T10:01:00Z")));
            when(graph.getJson(any(), startsWith(ROOT_FILTER))).thenReturn(json("{\"value\":[]}"));
            when(graph.postJson(any(), anyString(), any())).thenReturn(json("{}"));
            var message = session.messagesAfter(session.startCursor(), 1).entries().getFirst().message();
            assertEquals(MailboxException.Category.FOLDER,
                    assertThrows(MailboxException.class, () -> session.markHeld(message, settings)).getCategory());
            verify(graph, never()).postJson(any(), eq("/users/support%40example.com/messages/m1/move"), any());
        }

        private void meta(String id, String messageId) throws Exception {
            when(graph.getJson(any(), eq("/users/support%40example.com/messages/" + id + "?$select=id,internetMessageId,receivedDateTime")))
                    .thenReturn(json(hit(id, messageId)));
        }

        private void metaFails(String id, GraphException.Kind kind, int status) throws Exception {
            when(graph.getJson(any(), eq("/users/support%40example.com/messages/" + id + "?$select=id,internetMessageId,receivedDateTime")))
                    .thenThrow(new GraphException(kind, status, null, null, "refused", null));
        }

        @Test
        void aReleaseFindsTheMessageByItsGraphIdWithoutSearching() throws Exception {
            MailboxSession session = open();
            byte[] approved = mail("<dup@example.com>", "approved");
            meta("held1", "<DUP@example.com>");
            bytes("held1", approved);
            Optional<MailTransport.FoundMessage> found = session.findByMessageId("<dup@example.com>", settings, 5000, "graph:held1", sha(approved));
            assertEquals("graph:held1", found.orElseThrow().sourceRef());
            assertArrayEquals(approved, found.get().raw());
            // The authenticator reads the received time.
            assertEquals(Instant.parse("2026-12-03T10:01:00Z"), found.get().internalDate());
            verify(graph, never()).getJson(any(), contains("/messages?$filter="));
        }

        @Test
        void aGraphIdWhoseMailCarriesAnotherMessageIdIsNotTaken() throws Exception {
            MailboxSession session = open();
            folders();
            meta("held1", "<other@example.com>");
            meta("held2", "<evil<dup@example.com>>");
            byte[] inbox = mail("<dup@example.com>", "inbox");
            search(INBOX_SEARCH, hit("x", "<dup@example.com>"));
            search("/users/support%40example.com/mailFolders/processed/messages?$filter=");
            search("/users/support%40example.com/mailFolders/held/messages?$filter=");
            bytes("x", inbox);
            assertEquals("graph:x", session.findByMessageId("<dup@example.com>", settings, 5000, "graph:held1", null).orElseThrow().sourceRef());
            assertEquals("graph:x", session.findByMessageId("<dup@example.com>", settings, 5000, "graph:held2", null).orElseThrow().sourceRef());
            verify(graph, never()).getBytes(any(), eq("/users/support%40example.com/messages/held1/$value"), anyLong());
            verify(graph, never()).getBytes(any(), eq("/users/support%40example.com/messages/held2/$value"), anyLong());
        }

        @Test
        void aGraphIdThatIsGoneOrRefusedFallsBackToTheMessageIdSearch() throws Exception {
            MailboxSession session = open();
            byte[] inbox = mail("<dup@example.com>", "inbox");
            search(INBOX_SEARCH, hit("y", "<dup@example.com>"));
            bytes("y", inbox);
            metaFails("gone", GraphException.Kind.NOT_FOUND, 404);
            metaFails("bad", GraphException.Kind.BAD_REQUEST, 400);
            // Listed, then deleted before its MIME was read.
            meta("late", "<dup@example.com>");
            when(graph.getBytes(any(), eq("/users/support%40example.com/messages/late/$value"), anyLong()))
                    .thenThrow(new GraphException(GraphException.Kind.NOT_FOUND, 404, null, null, "gone", null));
            for (String ref : List.of("graph:gone", "graph:bad", "graph:late")) {
                assertEquals("graph:y", session.findByMessageId("<dup@example.com>", settings, 5000, ref, sha(inbox)).orElseThrow().sourceRef(), ref);
            }
        }

        @Test
        void anyOtherFailureOfTheIdLookupFailsTheSearch() throws Exception {
            MailboxSession session = open();
            metaFails("held1", GraphException.Kind.FORBIDDEN, 403);
            MailboxException e = assertThrows(MailboxException.class,
                    () -> session.findByMessageId("<dup@example.com>", settings, 5000, "graph:held1", null));
            assertEquals(MailboxException.Category.AUTHENTICATION, e.getCategory());
        }

        @Test
        void aCopyFetchedByIdIsNotFetchedAgainWhenTheSearchListsIt() throws Exception {
            MailboxSession session = open();
            meta("held1", "<dup@example.com>");
            bytes("held1", mail("<dup@example.com>", "changed"));
            search(INBOX_SEARCH, hit("held1", "<dup@example.com>"));
            session.findByMessageId("<dup@example.com>", settings, 5000, "graph:held1", sha(mail("<dup@example.com>", "approved")));
            verify(graph, times(1)).getBytes(any(), eq("/users/support%40example.com/messages/held1/$value"), anyLong());
        }

        @Test
        void anOversizedTwinDoesNotHideTheApprovedCopyAndIsReportedWhenAlone() throws Exception {
            MailboxSession session = open();
            byte[] approved = mail("<dup@example.com>", "approved");
            search(INBOX_SEARCH, hit("big", "<dup@example.com>"), hit("ok", "<dup@example.com>"));
            when(graph.getBytes(any(), eq("/users/support%40example.com/messages/big/$value"), anyLong()))
                    .thenThrow(new GraphException(GraphException.Kind.TOO_LARGE, "big", null));
            bytes("ok", approved);
            assertEquals("graph:ok", session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(approved)).orElseThrow().sourceRef());

            MailboxSession alone = open();
            when(graph.getJson(any(), startsWith(INBOX_SEARCH))).thenReturn(json("{\"value\":[" + hit("big", "<dup@example.com>") + "]}"));
            when(graph.getJson(any(), startsWith(ROOT_FILTER))).thenReturn(json("{\"value\":[]}"));
            assertEquals(MailboxException.Category.TOO_LARGE,
                    assertThrows(MailboxException.class, () -> alone.findByMessageId("<dup@example.com>", settings, 5000, null, null)).getCategory());
        }

        @Test
        void aSecondPageOfCopiesWithoutTheApprovedOneIsIncompleteNotAbsent() throws Exception {
            MailboxSession session = open();
            when(graph.getJson(any(), startsWith(INBOX_SEARCH)))
                    .thenReturn(json("{\"value\":[" + hit("c0", "<dup@example.com>") + "],\"@odata.nextLink\":\"" + BASE + "/next\"}"));
            when(graph.getJson(any(), startsWith(ROOT_FILTER))).thenReturn(json("{\"value\":[]}"));
            bytes("c0", mail("<dup@example.com>", "copy"));
            MailboxException e = assertThrows(MailboxException.class,
                    () -> session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(mail("<dup@example.com>", "approved"))));
            assertEquals(MailboxException.Category.INCOMPLETE, e.getCategory());
            // Found on the first page: the next link is not a reason to refuse.
            assertEquals("graph:c0", session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(mail("<dup@example.com>", "copy")))
                    .orElseThrow().sourceRef());
        }

        @Test
        void aHashedSourceRefIsNeverFetchedAsAnId() throws Exception {
            MailboxSession session = open();
            byte[] inbox = mail("<dup@example.com>", "inbox");
            search(INBOX_SEARCH, hit("y", "<dup@example.com>"));
            bytes("y", inbox);
            session.findByMessageId("<dup@example.com>", settings, 5000, "graph:sha256:abc", sha(inbox));
            verify(graph, never()).getJson(any(), contains("?$select=id,internetMessageId,receivedDateTime"));
            verify(graph, never()).getBytes(any(), contains("sha256"), anyLong());
        }

        @Test
        void twoMailsWithOneMessageIdAreToldApartByTheirHash() throws Exception {
            MailboxSession session = open();
            byte[] first = mail("<dup@example.com>", "first");
            byte[] second = mail("<dup@example.com>", "second");
            search(INBOX_SEARCH, hit("a", "<dup@example.com>"), hit("b", "<DUP@example.com>"));
            bytes("a", first);
            bytes("b", second);
            assertEquals("graph:b", session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(second)).orElseThrow().sourceRef());
            assertEquals("graph:a", session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(first)).orElseThrow().sourceRef());
            assertEquals("graph:a", session.findByMessageId("<dup@example.com>", settings, 5000, null, null).orElseThrow().sourceRef());
        }

        @Test
        void theApprovedMailInTheHeldFolderIsNotShadowedByATwinInTheInbox() throws Exception {
            MailboxSession session = open();
            folders();
            byte[] twin = mail("<dup@example.com>", "twin");
            byte[] approved = mail("<dup@example.com>", "approved");
            search(INBOX_SEARCH, hit("twin", "<dup@example.com>"));
            search("/users/support%40example.com/mailFolders/processed/messages?$filter=");
            search("/users/support%40example.com/mailFolders/held/messages?$filter=", hit("approved", "<dup@example.com>"));
            bytes("twin", twin);
            bytes("approved", approved);
            Optional<MailTransport.FoundMessage> found = session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(approved));
            assertEquals("graph:approved", found.orElseThrow().sourceRef());
            assertArrayEquals(approved, found.get().raw());
        }

        @Test
        void tooManyCopiesWithoutTheApprovedOneIsIncompleteNotAbsent() throws Exception {
            MailboxSession session = open();
            folders();
            String[] hits = new String[GraphMailTransport.MAX_EXACT_HITS_FETCHED + 1];
            for (int i = 0; i < hits.length; i++) {
                hits[i] = hit("c" + i, "<dup@example.com>");
            }
            search(INBOX_SEARCH, hits);
            when(graph.getBytes(any(), anyString(), anyLong())).thenReturn(mail("<dup@example.com>", "copy"));
            MailboxException e = assertThrows(MailboxException.class,
                    () -> session.findByMessageId("<dup@example.com>", settings, 5000, null, sha(mail("<dup@example.com>", "approved"))));
            assertEquals(MailboxException.Category.INCOMPLETE, e.getCategory());
            verify(graph, times(GraphMailTransport.MAX_EXACT_HITS_FETCHED)).getBytes(any(), anyString(), anyLong());
        }
    }

    @Nested
    class Sending {
        private byte[] mime(String headers) {
            return (headers + "From: support@example.com\r\nSubject: Re: hi\r\nMessage-ID: <r1@example.com>\r\n\r\nBody\r\n")
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Test
        void postsTheMimeBase64AsTextPlainFromTheMailbox() throws Exception {
            when(graph.postText(any(), anyString(), anyString(), anyString())).thenReturn(202);
            byte[] mime = mime("To: Alice <alice@example.org>\r\n");
            assertEquals("graph 202", transport.send("int-1", settings, mime, "alice@example.org"));
            verify(graph).postText(any(), eq("/users/support%40example.com/sendMail"), eq(Base64.getEncoder().encodeToString(mime)),
                    eq("text/plain"));
        }

        @Test
        void sendsWhatTheRealReplyComposerRenders() throws Exception {
            // The composer the reply sender uses, with a Graph conversation integration (no
            // smtpHost)
            // and a non-ASCII sender name: its To must pass the one-recipient check
            // unchanged.
            when(graph.postText(any(), anyString(), anyString(), anyString())).thenReturn(202);
            EmailChannelSettings named = settings(Map.of("fromName", "Zoë's Support"));
            byte[] mime = new EmailReplyComposer(null)
                    .render(named, "Alice.Smith@Example.org", new EmailReplyComposer.Thread("Invoice 42", "<m1@example.org>", List.of()),
                            "Thanks, it is paid.", "<r1@eddi.example>")
                    .mime();
            assertEquals("graph 202", transport.send("int-1", named, mime, "Alice.Smith@Example.org"));
            String sent = new String(mime, StandardCharsets.UTF_8);
            assertTrue(sent.contains("<m1@example.org>"), sent);
            assertTrue(sent.contains("<r1@eddi.example>"), sent);
        }

        @Test
        void refusesAMimeThatNamesAnyoneElse() throws Exception {
            for (String headers : List.of("To: alice@example.org\r\nCc: eve@example.org\r\n", "To: alice@example.org, eve@example.org\r\n",
                    "To: alice@example.org\r\nBcc: eve@example.org\r\n", "To: eve@example.org\r\n", "")) {
                MailSendException e = assertThrows(MailSendException.class,
                        () -> transport.send("int-1", settings, mime(headers), "alice@example.org"), headers);
                assertTrue(e.isPermanent(), headers);
            }
            verify(graph, never()).postText(any(), anyString(), anyString(), anyString());
        }

        @Test
        void triggerModeNeverSends() throws Exception {
            EmailChannelSettings trigger = settings(Map.of("mode", "trigger"));
            MailSendException e = assertThrows(MailSendException.class,
                    () -> transport.send("int-1", trigger, mime("To: alice@example.org\r\n"), "alice@example.org"));
            assertEquals(MailSendException.Category.NOT_CONFIGURED, e.getCategory());
            verify(graph, never()).postText(any(), anyString(), anyString(), anyString());
        }

        @Test
        void sendMailReportsAnUnsignedSendWithoutASigner() throws Exception {
            when(graph.postText(any(), anyString(), anyString(), anyString())).thenReturn(202);
            MailTransport.Sent sent = transport.sendMail("int-1", settings, mime("To: alice@example.org\r\n"), "alice@example.org");
            assertEquals(new MailTransport.Sent("graph 202", false), sent);
        }

        @Test
        void signRequiredWithoutASignerSendsNothing() throws Exception {
            ChannelIntegrationConfiguration configuration = new ChannelIntegrationConfiguration();
            configuration.setPlatformConfig(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail", "address",
                    "support@example.com", "processedAction", "move:EDDI Processed"));
            EmailControl control = new EmailControl();
            EmailControl.Smime smime = new EmailControl.Smime();
            smime.setSign(EmailControl.SignMode.REQUIRED);
            smime.setConnection("smime-cert");
            control.setSmime(smime);
            configuration.setEmailControl(control);
            EmailChannelSettings required = EmailChannelSettings.from(configuration);
            MailSendException e = assertThrows(MailSendException.class,
                    () -> transport.sendMail("int-1", required, mime("To: alice@example.org\r\n"), "alice@example.org"));
            assertEquals(MailSendException.Category.SIGNING, e.getCategory());
            assertFalse(e.isPermanent());
            verify(graph, never()).postText(any(), anyString(), anyString(), anyString());
        }

        @Test
        void aThreadReplyGoesOutWhenTheMimeNamesExactlyTheEnvelope() throws Exception {
            when(graph.postText(any(), anyString(), anyString(), anyString())).thenReturn(202);
            byte[] mime = mime("To: alice@example.org\r\nCc: Bob <bob@example.org>\r\n");
            MailTransport.Sent sent = transport.sendMail("int-1", settings, mime, List.of("alice@example.org", "Bob@Example.org"));
            assertEquals("graph 202", sent.providerResponse());
        }

        @Test
        void aThreadReplyNamingAnyoneOutsideTheEnvelopeIsRefused() throws Exception {
            for (String headers : List.of("To: alice@example.org\r\nCc: bob@example.org, eve@example.org\r\n",
                    "To: alice@example.org\r\n", "To: alice@example.org\r\nCc: bob@example.org\r\nBcc: eve@example.org\r\n",
                    // every envelope address, but one of them twice
                    "To: alice@example.org\r\nCc: Alice@example.org, bob@example.org\r\n")) {
                MailSendException e = assertThrows(MailSendException.class,
                        () -> transport.sendMail("int-1", settings, mime(headers), List.of("alice@example.org", "bob@example.org")), headers);
                assertTrue(e.isPermanent(), headers);
            }
            assertThrows(MailSendException.class, () -> transport.sendMail("int-1", settings, mime("To: alice@example.org\r\n"), List.of()));
            // an empty envelope is refused even when the MIME names no one either
            assertThrows(MailSendException.class, () -> transport.sendMail("int-1", settings, mime(""), List.of()));
            verify(graph, never()).postText(any(), anyString(), anyString(), anyString());
        }

        @Test
        void aPolicyRefusalOnSendIsRetried() throws Exception {
            // OutboundHttp reports a Graph host that does not resolve (a DNS blip) as a
            // policy refusal.
            when(graph.postText(any(), anyString(), anyString(), anyString()))
                    .thenThrow(new GraphException(GraphException.Kind.POLICY, "graph.microsoft.com does not resolve", null));
            MailSendException e = assertThrows(MailSendException.class,
                    () -> transport.send("int-1", settings, mime("To: alice@example.org\r\n"), "alice@example.org"));
            assertFalse(e.isPermanent());
        }

        @Test
        void aForbiddenSendIsRetriableAuthenticationAndABadRequestIsPermanent() throws Exception {
            when(graph.postText(any(), anyString(), anyString(), anyString()))
                    .thenThrow(new GraphException(GraphException.Kind.FORBIDDEN, 403, null, null, "no", null))
                    .thenThrow(new GraphException(GraphException.Kind.BAD_REQUEST, 400, null, null, "bad", null));
            MailSendException forbidden = assertThrows(MailSendException.class,
                    () -> transport.send("int-1", settings, mime("To: alice@example.org\r\n"), "alice@example.org"));
            assertEquals(MailSendException.Category.AUTHENTICATION, forbidden.getCategory());
            assertFalse(forbidden.isPermanent());
            MailSendException bad = assertThrows(MailSendException.class,
                    () -> transport.send("int-1", settings, mime("To: alice@example.org\r\n"), "alice@example.org"));
            assertTrue(bad.isPermanent());
        }
    }

    @Nested
    class SaveTime {
        @Test
        void aRefusedCanaryIsTheGoodOutcome() throws Exception {
            EmailChannelSettings withCanary = settings(Map.of("canaryMailbox", "ceo@example.com"));
            when(graph.getJson(any(), eq("/users/ceo%40example.com/mailFolders/inbox?$select=id")))
                    .thenThrow(new GraphException(GraphException.Kind.FORBIDDEN, 403, null, null, "denied", null));
            assertEquals(GraphMailTransport.CanaryResult.REFUSED, transport.checkCanary(withCanary));
        }

        @Test
        void aReadableCanaryWarns() throws Exception {
            EmailChannelSettings withCanary = settings(Map.of("canaryMailbox", "ceo@example.com"));
            when(graph.getJson(any(), eq("/users/ceo%40example.com/mailFolders/inbox?$select=id"))).thenReturn(json("{\"id\":\"x\"}"));
            assertEquals(GraphMailTransport.CanaryResult.READABLE, transport.checkCanary(withCanary));
        }

        @Test
        void aMissingCanaryProvesNothing() throws Exception {
            EmailChannelSettings withCanary = settings(Map.of("canaryMailbox", "ceo@example.com"));
            when(graph.getJson(any(), eq("/users/ceo%40example.com/mailFolders/inbox?$select=id")))
                    .thenThrow(new GraphException(GraphException.Kind.NOT_FOUND, 404, null, null, "no", null));
            assertEquals(GraphMailTransport.CanaryResult.UNCHECKED, transport.checkCanary(withCanary));
        }

        @Test
        void readableMailboxPassesAndAForbiddenOneNamesTheRoles() throws Exception {
            assertEquals(Optional.empty(), transport.checkReadable(settings));
            when(graph.getJson(any(), eq("/users/support%40example.com/mailFolders/inbox?$select=id")))
                    .thenThrow(new GraphException(GraphException.Kind.FORBIDDEN, 403, null, null, "denied", null));
            assertTrue(transport.checkReadable(settings).orElseThrow().contains("Application Mail.ReadWrite"));
        }
    }

    @Test
    void aLongIdGetsAHashedSourceRef() {
        String ref = GraphMailTransport.sourceRefOf("x".repeat(300));
        assertTrue(ref.startsWith("graph:sha256:"));
        assertTrue(ref.length() <= GraphMailTransport.MAX_SOURCE_REF);
    }
}
