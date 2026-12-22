/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.team.ITeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRequests;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.engine.hitl.oversight.AgentOriginatedRequests;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code /documentlibrary} with team libraries, wired the way CDI wires it:
 * the real {@link TeamLibraryRequests} gate over mocked security beans, the
 * real {@link TeamLibrarySettingsService} over a map-backed store, an in-memory
 * attachment store. Two teams — {@code engineering} and {@code sales} — and
 * documents seeded the only way a team document comes to be in this version:
 * saved to a personal library, then moved.
 * <p>
 * The caller is set per test: principal, groups, admin role, whether
 * authorization is enforced, whether the team library is on.
 */
public final class TeamLibraryRestFixture {

    public static final String ENG_DOC = "6560a1b2c3d4e5f6a7b8c9e0";
    public static final String ENG_DOC_DAVE = "6560a1b2c3d4e5f6a7b8c9e1";
    public static final String SALES_DOC = "6560a1b2c3d4e5f6a7b8c9e2";
    public static final String ALICES_DOC = "6560a1b2c3d4e5f6a7b8c9e3";
    public static final String CONV = "64b7f0c2a1d3e4f5a6b7c8e0";
    /** Carol's own conversation, with one uploaded file not yet in any library. */
    public static final String CAROL_CONV = "64b7f0c2a1d3e4f5a6b7c8e1";
    public static final String CAROL_FILE = "6560a1b2c3d4e5f6a7b8c9e4";
    public static final TeamSpace ENG = TeamSpace.parse("engineering").orElseThrow();
    public static final TeamSpace SALES = TeamSpace.parse("sales").orElseThrow();
    public static final byte[] BYTES = "%PDF-1.7 the team handbook".getBytes(StandardCharsets.US_ASCII);

    public final InMemoryAttachmentStore store = new InMemoryAttachmentStore();
    public final Map<String, TeamLibrarySettings> settingsRows = new HashMap<>();
    public final RestDocumentLibrary rest;
    /** What the REST surface reads from, when a test wraps {@link #store}. */
    public IAttachmentStore storeInUse;
    public final TeamLibrarySettingsService settings;
    /** The team library's audit ledger, a mock. */
    public final AuditLedgerService ledger = mock(AuditLedgerService.class);

    public String principal = "carol";
    public Set<String> groups = new LinkedHashSet<>(List.of("engineering"));
    public boolean admin;
    public boolean authorization = true;
    public boolean teamLibraryEnabled = true;
    public TeamLibraryLimits operator = new TeamLibraryLimits(500, 1_000_000, 365, true, 2);

    public TeamLibraryRestFixture() throws Exception {
        ITeamLibrarySettingsStore settingsStore = new ITeamLibrarySettingsStore() {
            @Override
            public Optional<TeamLibrarySettings> read(String ownerKey) {
                return Optional.ofNullable(settingsRows.get(ownerKey));
            }

            @Override
            public void write(String ownerKey, TeamLibrarySettings value) {
                settingsRows.put(ownerKey, value);
            }
        };
        // Enabled exactly as the CDI constructor decides it: the switch AND enforced
        // workspaces, which need authorization.
        settings = new TeamLibrarySettingsService(() -> settingsStore, () -> teamLibraryEnabled && authorization, () -> operator);

        ConversationAccessGuard guard = mock(ConversationAccessGuard.class);
        when(guard.authorizationEnabled()).thenAnswer(i -> authorization);
        when(guard.callerActor(any())).thenAnswer(i -> principal);
        when(guard.requireExistingConversationOwner(CAROL_CONV)).thenReturn("carol");
        when(ledger.isEnabled()).thenReturn(true);
        ResourceAccessGuard access = mock(ResourceAccessGuard.class);
        when(access.callerSpaces()).thenAnswer(i -> CallerSpaces.of(principal, groups));
        // With authorization off, OwnershipValidator calls everyone an administrator.
        when(access.isAdmin()).thenAnswer(i -> admin || !authorization);
        UserDirectory directory = mock(UserDirectory.class);
        when(directory.lookup(any())).thenAnswer(i -> {
            Map<String, DirectoryUser> found = new HashMap<>();
            for (Object p : i.<Collection<?>>getArgument(0)) {
                if ("carol".equals(p)) {
                    found.put("carol", new DirectoryUser("carol", "sub-carol", "carol.w", "carol@example.com", true, "Carol Writer", List.of(),
                            null, null));
                }
                if ("dave".equals(p)) {
                    // Known, but with no name: label() falls back to the principal, which
                    // must never be shown.
                    found.put("dave", new DirectoryUser("dave", "sub-dave", "dave@example.com", "dave@example.com", true, null, List.of(), null,
                            null));
                }
            }
            return found;
        });
        TeamLibraryRequests teams = new TeamLibraryRequests(access, guard, settings, directory);
        AgentOriginatedRequests marker = mock(AgentOriginatedRequests.class);
        when(marker.currentRequestIsMarked()).thenAnswer(i -> agentCall);

        @SuppressWarnings("unchecked")
        Instance<IAttachmentStore> stores = mock(Instance.class);
        when(stores.isResolvable()).thenReturn(true);
        when(stores.get()).thenAnswer(i -> storeInUse != null ? storeInUse : store);
        @SuppressWarnings("unchecked")
        Instance<DocumentJobService> jobs = mock(Instance.class);
        when(jobs.isResolvable()).thenReturn(false);
        IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
        ConversationMemory carols = new ConversationMemory(CAROL_CONV, "6560a1b2c3d4e5f6a7b8ca01", 1, "carol");
        carols.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "guide.pdf", BYTES.length, CAROL_FILE))));
        when(memoryStore.loadConversationMemorySnapshot(CAROL_CONV))
                .thenAnswer(i -> ConversationMemoryUtilities.convertConversationMemory(carols));
        store.put(CAROL_FILE, "guide.pdf", "application/pdf", BYTES, CAROL_CONV);
        rest = new RestDocumentLibrary(stores, new DocumentLibraryService(store, null).withAudit(new DocumentLibraryAudit(ledger)), guard,
                memoryStore, DocumentSettings.of(Map.of(), null), jobs, teams, marker);

        seedTeam(ENG_DOC, "handbook.pdf", "carol", ENG);
        seedTeam(ENG_DOC_DAVE, "roadmap.pdf", "dave", ENG);
        seedTeam(SALES_DOC, "pricing.pdf", "erin", SALES);
        store.put(ALICES_DOC, "alice.pdf", "application/pdf", BYTES, CONV);
        store.promote(ALICES_DOC, CONV, new OwnerRef(OwnerScope.USER, LibraryIdentity.ownerKeyOf("alice"), "alice"),
                new LibraryMeta("Alice's", "alices", null, null));
    }

    private void seedTeam(String ref, String filename, String contributor, TeamSpace team) throws Exception {
        store.put(ref, filename, "application/pdf", BYTES, CONV);
        String personal = LibraryIdentity.ownerKeyOf(contributor);
        String slug = filename.substring(0, filename.indexOf('.'));
        store.promote(ref, CONV, new OwnerRef(OwnerScope.USER, personal, contributor), new LibraryMeta(slug, slug, null, null));
        store.moveOwner(ref, personal, new OwnerRef(OwnerScope.TEAM, team.ownerKey(), null));
    }

    /**
     * Acts as {@code principal} in {@code groups}, verified, not an administrator.
     */
    /**
     * Whether the current request carries the agent-call marker (an agent's tool
     * call).
     */
    public boolean agentCall;

    public TeamLibraryRestFixture as(String principal, String... groups) {
        this.principal = principal;
        this.groups = new LinkedHashSet<>(List.of(groups));
        this.admin = false;
        return this;
    }

    /** The HTTP status a call ends with: 200 when it returns. */
    public static int status(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (WebApplicationException e) {
            return e.getResponse().getStatus();
        }
    }

    /** The {@code code} of an error body. */
    public static String code(WebApplicationException e) {
        return String.valueOf(((Map<?, ?>) e.getResponse().getEntity()).get("code"));
    }
}
