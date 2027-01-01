/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class DescriptorStoreTest {

    private IResourceStorage<String> resourceStorage;
    private IResourceStorageFactory storageFactory;
    private IDocumentBuilder documentBuilder;
    private DescriptorStore<String> store;

    @BeforeEach
    void setUp() throws Exception {
        storageFactory = mock(IResourceStorageFactory.class);
        documentBuilder = mock(IDocumentBuilder.class);
        resourceStorage = mock(IResourceStorage.class);

        when(storageFactory.create(eq("descriptors"), eq(documentBuilder), eq(String.class),
                eq("resource"), eq("userId"), eq("name"), eq("agentName"),
                eq("description"), eq("lastModifiedOn"), eq("deleted"), eq("originId"), eq("accessIndex")))
                .thenReturn(resourceStorage);

        store = new DescriptorStore<>(storageFactory, documentBuilder, String.class);
    }

    /**
     * Stub the batch read so that every requested id resolves to a descriptor. The
     * listing paths go through {@link IResourceStorage#readMany} — one round trip
     * for the whole page instead of one {@code read()} per id.
     */
    private void stubReadMany() {
        when(resourceStorage.readMany(anyList())).thenAnswer(invocation -> {
            List<IResourceStore.IResourceId> requested = invocation.getArgument(0);
            List<IResourceStorage.IResource<String>> resources = new ArrayList<>();
            for (IResourceStore.IResourceId id : requested) {
                resources.add(new StubResource(id.getId(), id.getVersion()));
            }
            return resources;
        });
    }

    private static final class StubResource implements IResourceStorage.IResource<String> {
        private final String id;
        private final Integer version;

        private StubResource(String id, Integer version) {
            this.id = id;
            this.version = version;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public Integer getVersion() {
            return version;
        }

        @Override
        public String getData() {
            return "data-" + id;
        }
    }

    // ==================== readDescriptor ====================

    @Test
    @DisplayName("readDescriptor — returns descriptor when found")
    void readDescriptorFound() throws Exception {
        IResourceStorage.IResource<String> resource = mock(IResourceStorage.IResource.class);
        when(resource.getData()).thenReturn("descriptor-data");
        when(resourceStorage.read("res-1", 1)).thenReturn(resource);
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(1);

        String result = store.readDescriptor("res-1", 1);
        assertEquals("descriptor-data", result);
    }

    @Test
    @DisplayName("readDescriptor — throws ResourceNotFoundException when not found")
    void readDescriptorNotFound() {
        when(resourceStorage.read("missing", 1)).thenReturn(null);
        when(resourceStorage.getCurrentVersion("missing")).thenReturn(-1);

        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> store.readDescriptor("missing", 1));
    }

    @Test
    @DisplayName("readDescriptorFromPrimary — reads through the primary view, where the nearest one has not caught up")
    void readDescriptorFromPrimaryReadsThePrimary() throws Exception {
        IResourceStorage<String> primary = mock(IResourceStorage.class);
        when(resourceStorage.primaryReads()).thenReturn(primary);
        // The nearest member has not applied the descriptor yet ...
        when(resourceStorage.read("res-1", 1)).thenReturn(null);
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(-1);
        // ... the primary has.
        IResourceStorage.IResource<String> resource = mock(IResourceStorage.IResource.class);
        when(resource.getData()).thenReturn("descriptor-data");
        when(primary.read("res-1", 1)).thenReturn(resource);
        when(primary.getCurrentVersion("res-1")).thenReturn(1);

        assertEquals("descriptor-data", store.readDescriptorFromPrimary("res-1", 1));
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.readDescriptor("res-1", 1),
                "the ordinary read goes through the default storage, not the primary view");
    }

    @Test
    @DisplayName("readDescriptorFromPrimary — a backend without replicas reads as readDescriptor does")
    void readDescriptorFromPrimaryWithoutReplicas() throws Exception {
        when(resourceStorage.primaryReads()).thenReturn(resourceStorage);
        IResourceStorage.IResource<String> resource = mock(IResourceStorage.IResource.class);
        when(resource.getData()).thenReturn("descriptor-data");
        when(resourceStorage.read("res-1", 1)).thenReturn(resource);
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(1);

        assertEquals("descriptor-data", store.readDescriptorFromPrimary("res-1", 1));
    }

    // ==================== readDescriptorWithHistory ====================

    @Test
    @DisplayName("readDescriptorWithHistory — reads including deleted versions")
    void readDescriptorWithHistory() throws Exception {
        IResourceStorage.IResource<String> resource = mock(IResourceStorage.IResource.class);
        when(resource.getData()).thenReturn("history-data");
        when(resourceStorage.read("res-1", 1)).thenReturn(resource);
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(1);

        IResourceStorage.IHistoryResource<String> historyResource = mock(IResourceStorage.IHistoryResource.class);
        when(historyResource.getData()).thenReturn("history-data");
        when(historyResource.isDeleted()).thenReturn(true);
        when(resourceStorage.readHistory("res-1", 1)).thenReturn(historyResource);

        // readDescriptorWithHistory calls readIncludingDeleted which checks both
        // current and history
        // When not in current, it reads from history
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(1);
        String result = store.readDescriptorWithHistory("res-1", 1);
        // Depending on whether it's in current or history, result varies
        assertNotNull(result);
    }

    // ==================== createDescriptor ====================

    @Test
    @DisplayName("createDescriptor — creates new descriptor")
    void createDescriptor() throws Exception {
        IResourceStorage.IResource<String> resource = mock(IResourceStorage.IResource.class);
        when(resource.getId()).thenReturn("new-id");
        when(resourceStorage.newResource(eq("res-1"), eq(1), eq("data"))).thenReturn(resource);

        assertDoesNotThrow(() -> store.createDescriptor("res-1", 1, "data"));
        verify(resourceStorage).newResource(eq("res-1"), eq(1), eq("data"));
    }

    // ==================== deleteAllDescriptor ====================

    @Test
    @DisplayName("deleteAllDescriptor — removes permanently")
    void deleteAllDescriptor() {
        store.deleteAllDescriptor("res-1");
        verify(resourceStorage).removeAllPermanently("res-1");
    }

    // ==================== getCurrentResourceId ====================

    @Test
    @DisplayName("getCurrentResourceId — returns current version")
    void getCurrentResourceId() throws Exception {
        when(resourceStorage.getCurrentVersion("res-1")).thenReturn(3);

        IResourceStore.IResourceId id = store.getCurrentResourceId("res-1");
        assertNotNull(id);
    }

    // ==================== readDescriptors ====================

    @Test
    @DisplayName("readDescriptors — returns list with filter and pagination")
    void readDescriptorsWithFilter() throws Exception {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn("res-1");
        when(resourceId.getVersion()).thenReturn(1);

        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(resourceId));
        stubReadMany();

        List<String> result = store.readDescriptors("agents", "search", 0, 20, false);
        assertEquals(1, result.size());
        assertEquals("data-res-1", result.getFirst());
    }

    @Test
    @DisplayName("readDescriptors — a search is a literal substring test on every searchable field, not a .*text.* regex")
    void searchIsALiteralContainsOnEverySearchableField() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.readDescriptors("agents", "\"a+b (x)\"", 0, 20, false);

        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        IResourceFilter.QueryFilters search = null;
        for (IResourceFilter.QueryFilters group : captor.getValue()) {
            if (group.getConnectingType() == IResourceFilter.QueryFilters.ConnectingType.OR) {
                search = group;
            }
        }
        assertNotNull(search, "the search is one OR group");
        assertEquals(List.of("userId", "name", "agentName", "description", "resource"),
                search.getQueryFilters().stream().map(IResourceFilter.QueryFilter::getField).toList());
        for (IResourceFilter.QueryFilter filter : search.getQueryFilters()) {
            assertEquals(new IResourceFilter.Contains("a+b (x)"), filter.getFilter(), filter.getField());
        }
    }

    // ==================== batching / indexing ====================

    @Test
    @DisplayName("readDescriptors — reads the whole page in ONE batch, not one read() per id")
    void readDescriptorsBatchesReads() throws Exception {
        List<IResourceStore.IResourceId> ids = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            IResourceStore.IResourceId id = mock(IResourceStore.IResourceId.class);
            when(id.getId()).thenReturn("res-" + i);
            when(id.getVersion()).thenReturn(1);
            ids.add(id);
        }
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt())).thenReturn(ids);
        stubReadMany();

        List<String> result = store.readDescriptors("agents", null, 0, IDescriptorStore.NO_LIMIT, false);

        assertEquals(25, result.size());
        // The N+1: this used to be 25 separate reads for a single listing, and up
        // to MAX_RESULT_LIMIT of them for a large one.
        verify(resourceStorage, times(1)).readMany(anyList());
        verify(resourceStorage, never()).read(anyString(), anyInt());
    }

    @Test
    @DisplayName("readDescriptors — batch result order is the storage sort order")
    void readDescriptorsPreservesOrder() throws Exception {
        IResourceStore.IResourceId first = mock(IResourceStore.IResourceId.class);
        when(first.getId()).thenReturn("res-b");
        when(first.getVersion()).thenReturn(1);
        IResourceStore.IResourceId second = mock(IResourceStore.IResourceId.class);
        when(second.getId()).thenReturn("res-a");
        when(second.getVersion()).thenReturn(1);

        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(first, second));
        stubReadMany();

        assertEquals(List.of("data-res-b", "data-res-a"), store.readDescriptors("agents", null, 0, 20, false));
    }

    @Test
    @DisplayName("construction — declares every filtered/sorted field as an index hint")
    void declaresIndexHints() {
        // Without these the descriptor collection has no index any of its queries
        // can use: listing agents becomes a full scan with a regex and a text sort
        // on top, over a collection that also holds one row per conversation.
        verifyIndexHints(storageFactory, "descriptors", documentBuilder);
    }

    @Test
    @DisplayName("construction — the collection name is overridable so descriptor types can be split apart")
    void collectionNameIsOverridable() {
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        IDocumentBuilder builder = mock(IDocumentBuilder.class);

        new DescriptorStore<>(factory, builder, String.class, "conversationdescriptors");

        verifyIndexHints(factory, "conversationdescriptors", builder);
    }

    private static void verifyIndexHints(IResourceStorageFactory factory, String collectionName, IDocumentBuilder builder) {
        verify(factory).create(eq(collectionName), eq(builder), eq(String.class),
                eq("resource"), eq("userId"), eq("name"), eq("agentName"),
                eq("description"), eq("lastModifiedOn"), eq("deleted"), eq("originId"), eq("accessIndex"));
    }

    // ==================== limit semantics ====================

    /**
     * The paging arguments {@code readDescriptors} actually hands to the storage
     * layer. These are what the contract in {@link IDescriptorStore} is about — a
     * caller asking for "everything" must not have its request quietly rewritten
     * into a 20-row page.
     */
    private record Paging(int skip, int limit) {
    }

    private Paging capturePaging(Integer index, Integer limit) throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.readDescriptors("agents", null, index, limit, false);

        ArgumentCaptor<Integer> skipCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> limitCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(resourceStorage).findResources(any(IResourceFilter.QueryFilters[].class), anyString(), skipCaptor.capture(),
                limitCaptor.capture());
        return new Paging(skipCaptor.getValue(), limitCaptor.getValue());
    }

    @Nested
    @DisplayName("readDescriptors — limit semantics")
    class LimitSemantics {

        @Test
        @DisplayName("null limit — caller has no opinion, gets the default page")
        void nullLimitUsesDefault() throws Exception {
            assertEquals(IDescriptorStore.DEFAULT_LIMIT, capturePaging(0, null).limit());
        }

        @Test
        @DisplayName("NO_LIMIT — means unlimited, NOT the default page size")
        void noLimitMeansUnlimited() throws Exception {
            Paging paging = capturePaging(0, IDescriptorStore.NO_LIMIT);

            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, paging.limit());
            assertEquals(0, paging.skip());
            // Regression guard: this used to silently resolve to 20, truncating
            // every caller that passed 0 meaning "give me everything".
            assertNotEquals(IDescriptorStore.DEFAULT_LIMIT, paging.limit());
        }

        @Test
        @DisplayName("negative limit — treated as unlimited, like NO_LIMIT")
        void negativeLimitMeansUnlimited() throws Exception {
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, capturePaging(0, -5).limit());
        }

        @Test
        @DisplayName("positive limit — honoured verbatim")
        void positiveLimitIsHonoured() throws Exception {
            assertEquals(50, capturePaging(0, 50).limit());
        }

        @Test
        @DisplayName("oversized limit — clamped to the safety ceiling")
        void oversizedLimitIsClamped() throws Exception {
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, capturePaging(0, IResourceStorage.MAX_RESULT_LIMIT + 1).limit());
        }

        @Test
        @DisplayName("index — skip is index * effective limit")
        void skipIsIndexTimesEffectiveLimit() throws Exception {
            assertEquals(100, capturePaging(2, 50).skip());
        }

        @Test
        @DisplayName("results are not post-truncated to the default page size")
        void returnsMoreThanDefaultPageSize() throws Exception {
            int count = IDescriptorStore.DEFAULT_LIMIT + 5;
            List<IResourceStore.IResourceId> ids = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                IResourceStore.IResourceId id = mock(IResourceStore.IResourceId.class);
                when(id.getId()).thenReturn("res-" + i);
                when(id.getVersion()).thenReturn(1);
                ids.add(id);
            }
            when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                    .thenReturn(ids);
            stubReadMany();

            List<String> result = store.readDescriptors("agents", null, 0, IDescriptorStore.NO_LIMIT, false);

            assertEquals(count, result.size());
        }
    }

    @Nested
    @DisplayName("limit resolution helpers")
    class LimitResolution {

        @Test
        @DisplayName("resolveDescriptorLimit — null is the only value meaning 'default page'")
        void resolveDescriptorLimitNull() {
            assertEquals(IDescriptorStore.DEFAULT_LIMIT, IDescriptorStore.resolveDescriptorLimit(null));
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, IDescriptorStore.resolveDescriptorLimit(IDescriptorStore.NO_LIMIT));
            assertEquals(7, IDescriptorStore.resolveDescriptorLimit(7));
        }

        @Test
        @DisplayName("resolveLimit — never returns a non-positive or above-ceiling value")
        void resolveLimitIsAlwaysUsable() {
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, IResourceStorage.resolveLimit(0));
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, IResourceStorage.resolveLimit(-1));
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, IResourceStorage.resolveLimit(Integer.MIN_VALUE));
            assertEquals(IResourceStorage.MAX_RESULT_LIMIT, IResourceStorage.resolveLimit(Integer.MAX_VALUE));
            assertEquals(1, IResourceStorage.resolveLimit(1));
        }
    }

    @Test
    @DisplayName("readDescriptors — includeDeleted=false constrains `deleted` to false")
    void readDescriptorsExcludesDeleted() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.readDescriptors("agents", null, 0, 20, false);

        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        assertTrue(hasDeletedFilter(captor.getValue()), "expected a `deleted` constraint when includeDeleted=false");
    }

    @Test
    @DisplayName("readDescriptors — includeDeleted=true drops the `deleted` constraint entirely")
    void readDescriptorsIncludesDeleted() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.readDescriptors("agents", null, 0, 20, true);

        // It previously added eq(deleted, true), which matched ONLY soft-deleted rows —
        // so a caller scanning with false and purging with true saw disjoint sets.
        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        assertFalse(hasDeletedFilter(captor.getValue()), "includeDeleted=true must not constrain on `deleted` at all");
    }

    private static boolean hasDeletedFilter(IResourceFilter.QueryFilters[] filters) {
        for (IResourceFilter.QueryFilters group : filters) {
            for (IResourceFilter.QueryFilter f : group.getQueryFilters()) {
                if ("deleted".equals(f.getField())) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== findByOriginId ====================

    @Test
    @DisplayName("findByOriginId — finds descriptors by origin")
    void findByOriginId() throws Exception {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn("res-1");
        when(resourceId.getVersion()).thenReturn(1);

        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(resourceId));
        stubReadMany();

        List<String> result = store.findByOriginId("origin-1");
        assertEquals(1, result.size());
        assertEquals("data-res-1", result.getFirst());
    }

    // ==================== regex built from caller input (M-P2)
    // ====================

    @Test
    @DisplayName("the type filter is an anchored prefix with the type taken literally — no ReDoS, no match-all")
    void typeFilterIsEscapedAndAnchored() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.readDescriptors("(a+)+$|.*", null, 0, 10, false);

        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        String pattern = (String) filterValue(captor.getValue(), "resource");
        assertEquals("^eddi://\\(a\\+\\)\\+\\$\\|\\.\\*", pattern);
        assertTrue(Pattern.compile(pattern).matcher("eddi://(a+)+$|.*/x").find());
        assertFalse(Pattern.compile(pattern).matcher("eddi://ai.labs.agent/agentstore/agents/x?version=1").find(),
                "a crafted type must not select every descriptor");
    }

    @Test
    @DisplayName("an ordinary type still selects its own descriptors, and only by prefix")
    void ordinaryTypeStillMatches() {
        Pattern pattern = Pattern.compile(DescriptorStore.resourceTypePrefixPattern("ai.labs.agent"));

        assertTrue(pattern.matcher("eddi://ai.labs.agent/agentstore/agents/abc?version=1").find());
        assertFalse(pattern.matcher("eddi://aiXlabsXagent/agentstore/agents/abc?version=1").find(), "a dot is a dot");
        assertFalse(pattern.matcher("x eddi://ai.labs.agent/agentstore/agents/abc").find(), "anchored at the start");
    }

    @Test
    @DisplayName("findByOriginId matches the origin id exactly — an archive file name is not a pattern")
    void findByOriginIdIsAnExactMatch() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.findByOriginId(".*");

        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        IResourceFilter.QueryFilter filter = filterOn(captor.getValue(), "originId");
        assertTrue(filter.isExact(), "the origin id must be compared for equality, not matched as a regex");
        assertEquals(".*", filter.getFilter());
    }

    @Test
    @DisplayName("findByOriginId does not select an origin id that differs only by a trailing newline")
    void findByOriginIdDoesNotMatchATrailingNewlineVariant() throws Exception {
        when(resourceStorage.findResources(any(IResourceFilter.QueryFilters[].class), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of());

        store.findByOriginId("name");

        var captor = ArgumentCaptor.forClass(IResourceFilter.QueryFilters[].class);
        verify(resourceStorage).findResources(captor.capture(), anyString(), anyInt(), anyInt());
        IResourceFilter.QueryFilter filter = filterOn(captor.getValue(), "originId");
        // An escaped "^name$" regex also selects "name\n" on MongoDB (and in
        // java.util.regex): `$` matches before a final newline there. Only an
        // equality filter is exact on both backends; the server-side half is
        // MongoResourceStorageExactMatchTest and PostgresResourceStorageContainerTest.
        assertTrue(filter.isExact());
        assertEquals("name", filter.getFilter());
    }

    private static IResourceFilter.QueryFilter filterOn(IResourceFilter.QueryFilters[] groups, String field) {
        for (IResourceFilter.QueryFilters group : groups) {
            for (IResourceFilter.QueryFilter filter : group.getQueryFilters()) {
                if (field.equals(filter.getField())) {
                    return filter;
                }
            }
        }
        throw new AssertionError("no filter on " + field);
    }

    private static Object filterValue(IResourceFilter.QueryFilters[] groups, String field) {
        for (IResourceFilter.QueryFilters group : groups) {
            for (IResourceFilter.QueryFilter filter : group.getQueryFilters()) {
                if (field.equals(filter.getField())) {
                    return filter.getFilter();
                }
            }
        }
        throw new AssertionError("no filter on " + field);
    }
    @Test
    @DisplayName("findByOriginId asks for every match, not the first ten: callers filter by workspace and EDIT afterwards")
    void findByOriginIdIsNotCappedAtTen() throws Exception {
        when(resourceStorage.findResources(any(), anyString(), anyInt(), anyInt())).thenReturn(List.of());

        store.findByOriginId("origin-1");

        verify(resourceStorage).findResources(any(), eq(DescriptorStore.FIELD_LAST_MODIFIED), eq(0), eq(IResourceStorage.MAX_RESULT_LIMIT));
    }
}
