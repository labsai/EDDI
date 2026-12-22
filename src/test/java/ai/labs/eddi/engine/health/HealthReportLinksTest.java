/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.health.HealthReportService.Scope;
import ai.labs.eddi.engine.health.model.HealthReportLink;
import ai.labs.eddi.engine.health.report.HealthReports.AgentHealth;
import ai.labs.eddi.engine.health.report.HealthReports.CreatedReportLink;
import ai.labs.eddi.engine.health.report.HealthReports.DateRange;
import ai.labs.eddi.engine.health.report.HealthReports.Period;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import ai.labs.eddi.engine.health.report.HealthReports.ReportBrand;
import ai.labs.eddi.engine.health.report.HealthReports.ReportLinkInfo;
import ai.labs.eddi.engine.health.report.HealthReports.Section;
import ai.labs.eddi.engine.health.report.HealthReports.SharedHealthReport;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthReportLinks — tokens, hashes, expiry, revocation, sections")
class HealthReportLinksTest {

    static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    private IHealthReportLinkStore store;
    private HealthReportService reports;
    private IDocumentDescriptorStore descriptors;
    private HealthReportLinks links;

    @BeforeEach
    void setUp() {
        store = mock(IHealthReportLinkStore.class);
        reports = mock(HealthReportService.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        when(reports.today()).thenReturn(LocalDate.of(2026, 11, 10));
        links = new HealthReportLinks(store, reports, descriptors, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("a token is 256 random bits, base64url; only its SHA-256 is stored; it is in the response once")
    void tokenAndHash() {
        CreatedReportLink created = links.create("a", null, HealthReportLinks.DEFAULT_SECTIONS, null, "alice", "https://eddi.example");
        ArgumentCaptor<HealthReportLink> stored = ArgumentCaptor.forClass(HealthReportLink.class);
        verify(store).create(stored.capture());
        assertTrue(created.path().startsWith(HealthReportLinks.UI_PATH + "#"), created.path());
        String token = created.path().substring(created.path().indexOf('#') + 1);
        assertEquals(43, token.length());
        assertEquals(32, Base64.getUrlDecoder().decode(token).length);
        assertEquals("https://eddi.example/manage/health-report#" + token, created.url());
        assertEquals("https://eddi.example" + created.path(), created.url());
        // The token is the fragment: nothing a browser sends for the page holds it.
        String sentForThePage = created.url().substring(0, created.url().indexOf('#'));
        assertFalse(sentForThePage.contains(token), "the token is in the URL fragment only");
        HealthReportLink link = stored.getValue();
        assertEquals(HealthReportLinks.hash(token), link.tokenHash());
        assertEquals(64, link.tokenHash().length());
        assertNotEquals(token, link.tokenHash());
        assertFalse(link.toString().contains(token), "the token is nowhere in what is stored");
        assertEquals(NOW.plus(Duration.ofDays(30)), link.expiresAt());
        assertEquals("30d", link.period());
        assertEquals("alice", link.createdBy());
        assertTrue(link.id().startsWith("r-"));
        assertEquals(link.id(), created.id());

        Set<String> tokens = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            tokens.add(HealthReportLinks.newToken());
        }
        assertEquals(200, tokens.size());
    }

    @Test
    @DisplayName("expiry 1 to 90 days, a known period, at most 20 live links")
    void limits() {
        assertThrows(BadRequestException.class, () -> links.create("a", 0, HealthReportLinks.DEFAULT_SECTIONS, null, "x", ""));
        assertThrows(BadRequestException.class, () -> links.create("a", 91, HealthReportLinks.DEFAULT_SECTIONS, null, "x", ""));
        assertThrows(BadRequestException.class, () -> links.create("a", 7, HealthReportLinks.DEFAULT_SECTIONS, "1y", "x", ""));
        List<HealthReportLink> full = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            full.add(link("r-" + i, NOW.plusSeconds(60), List.of("reliability")));
        }
        full.add(link("expired", NOW.minusSeconds(1), List.of("reliability")));
        when(store.listByAgent("a")).thenReturn(full);
        assertThrows(BadRequestException.class, () -> links.create("a", 7, HealthReportLinks.DEFAULT_SECTIONS, null, "x", ""));
        verify(store, never()).create(any());
    }

    @Test
    @DisplayName("sections: the defaults leave quality out; unknown ones are refused; display order")
    void sections() {
        assertFalse(HealthReportLinks.sections(null).contains("quality"));
        assertEquals(List.of("reliability", "quality"), HealthReportLinks.sections(List.of("quality", "reliability", "quality")));
        assertThrows(BadRequestException.class, () -> HealthReportLinks.sections(List.of("drilldown")));
    }

    @Test
    @DisplayName("resolve: malformed tokens never reach the store; unknown, expired and revoked are all empty")
    void resolve() {
        assertTrue(links.resolve(null).isEmpty());
        assertTrue(links.resolve("short").isEmpty());
        assertTrue(links.resolve("../../agents/a/health/xxxxxxxxxxxxxxxxxxxxxxxxx").isEmpty());
        verify(store, never()).findByTokenHash(anyString());

        String token = HealthReportLinks.newToken();
        when(store.findByTokenHash(HealthReportLinks.hash(token))).thenReturn(Optional.of(link("r-1", NOW.plusSeconds(1), List.of())));
        assertTrue(links.resolve(token).isPresent());
        String expired = HealthReportLinks.newToken();
        when(store.findByTokenHash(HealthReportLinks.hash(expired))).thenReturn(Optional.of(link("r-2", NOW, List.of())));
        assertTrue(links.resolve(expired).isEmpty(), "expired at this instant");
        assertTrue(links.resolve(HealthReportLinks.newToken()).isEmpty(), "unknown (or revoked: the row is gone)");
    }

    @Test
    @DisplayName("list never shows a token or a hash, and leaves expired links out; revoke deletes by agent and id")
    void listAndRevoke() {
        when(store.listByAgent("a")).thenReturn(List.of(link("r-1", NOW.plusSeconds(60), List.of("reliability")),
                link("r-2", NOW.minusSeconds(60), List.of("reliability"))));
        List<ReportLinkInfo> listed = links.list("a");
        assertEquals(List.of("r-1"), listed.stream().map(ReportLinkInfo::id).toList());
        assertFalse(listed.toString().contains("hash-"), "no token hash in a listing");
        when(store.delete("a", "r-1")).thenReturn(true);
        assertTrue(links.revoke("a", "r-1", "alice"));
        assertFalse(links.revoke("a", "r-9", "alice"));
    }

    @Test
    @DisplayName("render: the shared view of the link's sections, under the brand, with the link's expiry")
    void render() throws Exception {
        DocumentDescriptor descriptor = new DocumentDescriptor();
        descriptor.setName("Support");
        when(descriptors.readCurrentDescriptor("a")).thenReturn(descriptor);
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("effectiveness", new Section(false, List.of()));
        sections.put("adoption", new Section(false, List.of()));
        AgentHealth shared = new AgentHealth("a", "Support", new Period("2026-10-12", "2026-11-10", 30), new DateRange("2026-09-12", "2026-10-11"),
                null, List.of("api"), "WATCH", List.of(new Reason("resolutionRate", "AMBER", "Resolution 30 %", null)), "support", NOW.toString(),
                "2026-11-10", sections, List.of());
        when(reports.sharedReport(any(Scope.class), eq("Support"), eq(List.of("effectiveness", "adoption")))).thenReturn(shared);
        ReportBrand brand = new ReportBrand("Acme", null, false, "/branding/logo", "#123456");

        HealthReportLink link = link("r-1", NOW.plusSeconds(60), List.of("effectiveness", "adoption"));
        SharedHealthReport r = links.render(link, List.of("default"), brand).orElseThrow();
        assertEquals(List.of("effectiveness", "adoption"), List.copyOf(r.sections().keySet()));
        assertEquals("WATCH", r.status());
        assertEquals(shared.reasons(), r.reasons());
        assertTrue(r.checks().isEmpty());
        assertEquals("Support", r.agentName());
        assertEquals(brand, r.brand());
        assertEquals(link.expiresAt().toString(), r.expiresAt());
        verify(reports, never()).report(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("the cap holds under a race: a link created earlier but inserted after another one was kept is deleted again and refused")
    void capAfterInsert() {
        List<HealthReportLink> stored = new ArrayList<>();
        for (int i = 0; i < 19; i++) {
            stored.add(new HealthReportLink(String.format("r-%02d", i), "a", "h" + i, List.of("reliability"), "30d", NOW.minusSeconds(100 - i), "x",
                    NOW.plusSeconds(3600)));
        }
        // This creation took its time (NOW) and paused; another one, created a second
        // later, inserted, saw 20 live links and kept its own. This one then inserts:
        // it sorts before the other by creation time, but 21 links are live.
        HealthReportLink later = new HealthReportLink("r-zz", "a", "hz", List.of("reliability"), "30d", NOW.plusSeconds(1), "y",
                NOW.plusSeconds(3600));
        AtomicInteger calls = new AtomicInteger();
        when(store.listByAgent("a")).thenAnswer(inv -> {
            List<HealthReportLink> all = new ArrayList<>(stored);
            if (calls.getAndIncrement() == 0) {
                return all;
            }
            ArgumentCaptor<HealthReportLink> created = ArgumentCaptor.forClass(HealthReportLink.class);
            verify(store).create(created.capture());
            all.add(later);
            all.add(created.getValue());
            return all;
        });
        assertThrows(BadRequestException.class, () -> links.create("a", 7, HealthReportLinks.DEFAULT_SECTIONS, null, "x", ""));
        verify(store).delete(eq("a"), anyString());
    }

    @Test
    @DisplayName("the cap: the 20th live link is kept")
    void capKeepsTheTwentieth() {
        List<HealthReportLink> stored = new ArrayList<>();
        for (int i = 0; i < 19; i++) {
            stored.add(new HealthReportLink(String.format("r-%02d", i), "a", "h" + i, List.of("reliability"), "30d", NOW.minusSeconds(100 - i), "x",
                    NOW.plusSeconds(3600)));
        }
        // One expired link does not count.
        stored.add(new HealthReportLink("r-old", "a", "ho", List.of("reliability"), "30d", NOW.minusSeconds(9000), "x", NOW.minusSeconds(1)));
        AtomicInteger calls = new AtomicInteger();
        when(store.listByAgent("a")).thenAnswer(inv -> {
            List<HealthReportLink> all = new ArrayList<>(stored);
            if (calls.getAndIncrement() > 0) {
                ArgumentCaptor<HealthReportLink> created = ArgumentCaptor.forClass(HealthReportLink.class);
                verify(store).create(created.capture());
                all.add(created.getValue());
            }
            return all;
        });
        links.create("a", 7, HealthReportLinks.DEFAULT_SECTIONS, null, "x", "");
        verify(store, never()).delete(eq("a"), anyString());
    }

    @Test
    @DisplayName("strict rights: the creator's EDIT is re-checked with their team snapshot; no guard means no enforcement")
    void authorized() {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        HealthAdminAudit audit = mock(HealthAdminAudit.class);
        links.with(guard, audit);
        HealthReportLink link = new HealthReportLink("r-1", "a", "h", List.of("reliability"), "30d", NOW, "alice", NOW.plusSeconds(60),
                List.of("team:ops"), false);
        when(guard.checkPrincipalLevel("a", "alice", List.of("team:ops"), false, AccessLevel.EDIT)).thenReturn(UseCheck.DENIED);
        assertEquals(UseCheck.DENIED, links.authorized(link));
        when(guard.checkPrincipalLevel("a", "alice", List.of("team:ops"), false, AccessLevel.EDIT)).thenReturn(UseCheck.ALLOWED);
        assertEquals(UseCheck.ALLOWED, links.authorized(link));

        // An erased creator's admin flag authorises nothing: the check runs as a
        // non-admin without a principal (DENIED wherever access is enforced).
        HealthReportLink creatorless = new HealthReportLink("r-2", "a", "h2", List.of("reliability"), "30d", NOW, null, NOW.plusSeconds(60),
                List.of(), true);
        when(guard.checkPrincipalLevel("a", null, List.of(), false, AccessLevel.EDIT)).thenReturn(UseCheck.DENIED);
        assertEquals(UseCheck.DENIED, links.authorized(creatorless));

        // Workspaces not enforced: the guard admits every principal (as
        // ResourceAccessGuard does when !isEnforcing()). With authentication on, an
        // erased creator's link still answers 404; with it off there is nobody to
        // erase and the guard decides.
        when(guard.checkPrincipalLevel("a", null, List.of(), false, AccessLevel.EDIT)).thenReturn(UseCheck.ALLOWED);
        assertEquals(UseCheck.DENIED, links.withAuth(true).authorized(creatorless), "auth on: a creatorless link is erased");
        assertEquals(UseCheck.ALLOWED, links.withAuth(true).authorized(link), "auth on: a creator's link is the guard's to judge");
        assertEquals(UseCheck.ALLOWED, links.withAuth(false).authorized(creatorless), "auth off: no accounts, the guard decides");

        // Creation snapshots the creator's teams and admin flag and is audited without
        // the token.
        when(guard.currentTeamSubjects()).thenReturn(List.of("team:ops"));
        when(guard.isAdmin()).thenReturn(true);
        CreatedReportLink created = links.create("a", null, HealthReportLinks.DEFAULT_SECTIONS, null, "alice", "");
        ArgumentCaptor<HealthReportLink> stored = ArgumentCaptor.forClass(HealthReportLink.class);
        verify(store).create(stored.capture());
        assertEquals(List.of("team:ops"), stored.getValue().creatorTeams());
        assertTrue(stored.getValue().creatorAdmin());
        verify(audit).linkCreated(eq("alice"), eq("a"), eq(created.id()), any(), eq("30d"), any());

        when(store.deleteByAgent("a")).thenReturn(3L);
        assertEquals(3, links.revokeAll("a", "alice"));
        verify(audit).linkRevoked("alice", "a", null, 3);
    }

    @Test
    @DisplayName("an administrator-created link is checked live: the agent must still exist, unless the creator holds EDIT anyway")
    void adminCreatedLinkChecksAgentLive() throws Exception {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        links.with(guard, mock(HealthAdminAudit.class));
        HealthReportLink adminLink = new HealthReportLink("r-1", "a", "h", List.of("reliability"), "30d", NOW, "root", NOW.plusSeconds(60),
                List.of(), true);
        // The guard admits admins unread; judged as an ordinary principal the creator
        // has no access.
        when(guard.checkPrincipalLevel("a", "root", List.of(), false, AccessLevel.EDIT)).thenReturn(UseCheck.DENIED);

        DocumentDescriptor live = new DocumentDescriptor();
        when(descriptors.readCurrentDescriptor("a")).thenReturn(live);
        assertEquals(UseCheck.ALLOWED, links.authorized(adminLink), "admin, agent exists");

        DocumentDescriptor deleted = new DocumentDescriptor();
        deleted.setDeleted(true);
        when(descriptors.readCurrentDescriptor("a")).thenReturn(deleted);
        assertEquals(UseCheck.DENIED, links.authorized(adminLink), "agent deleted");

        when(descriptors.readCurrentDescriptor("a")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertEquals(UseCheck.DENIED, links.authorized(adminLink), "agent gone");

        doThrow(new IResourceStore.ResourceStoreException("down")).when(descriptors).readCurrentDescriptor("a");
        assertEquals(UseCheck.UNKNOWN, links.authorized(adminLink), "store down");

        // Not an administrator's link: no fallback, the principal check decides.
        HealthReportLink plain = new HealthReportLink("r-2", "a", "h2", List.of("reliability"), "30d", NOW, "root", NOW.plusSeconds(60),
                List.of(), false);
        doReturn(live).when(descriptors).readCurrentDescriptor("a");
        assertEquals(UseCheck.DENIED, links.authorized(plain));
    }

    @Test
    @DisplayName("render: a deleted agent's link shows nothing")
    void deletedAgent() throws Exception {
        when(descriptors.readCurrentDescriptor("a")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertTrue(links.render(link("r-1", NOW.plusSeconds(60), List.of("reliability")), List.of(), null).isEmpty());
    }

    static HealthReportLink link(String id, Instant expiresAt, List<String> sections) {
        return new HealthReportLink(id, "a", "hash-" + id, sections, "30d", NOW.minusSeconds(3600), "alice", expiresAt);
    }
}
