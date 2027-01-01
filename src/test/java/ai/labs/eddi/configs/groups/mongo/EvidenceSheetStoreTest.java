/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the database ITs cannot force: rows that no longer deserialize, and the
 * matching rules of the filters. A {@code String} filter is applied as a regex,
 * where (as on MongoDB) {@code $} also matches before a final newline.
 */
class EvidenceSheetStoreTest {

    private final Map<String, EvidenceSheet> rows = new LinkedHashMap<>();
    private final List<String> unreadable = new ArrayList<>();
    private EvidenceSheetStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        IResourceStorage<EvidenceSheet> storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(anyString(), any(), eq(EvidenceSheet.class), any(String[].class))).thenReturn(storage);
        when(storage.findResources(any(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            IResourceFilter.QueryFilters[] filters = call.getArgument(0);
            var filter = filters[0].getQueryFilters().getFirst();
            return rows.entrySet().stream().filter(row -> matches(filter, row.getValue()))
                    .limit((int) call.getArgument(3)).map(row -> id(row.getKey())).toList();
        });
        when(storage.read(anyString(), anyInt())).thenAnswer(call -> {
            String id = call.getArgument(0);
            if (unreadable.contains(id)) {
                throw new IOException("corrupt row");
            }
            EvidenceSheet sheet = rows.get(id);
            if (sheet == null) {
                return null;
            }
            IResourceStorage.IResource<EvidenceSheet> resource = mock(IResourceStorage.IResource.class);
            when(resource.getData()).thenReturn(sheet);
            return resource;
        });
        doAnswer(call -> rows.remove((String) call.getArgument(0))).when(storage).removeAllPermanently(anyString());
        store = new EvidenceSheetStore(factory, mock(IDocumentBuilder.class));
    }

    private static boolean matches(IResourceFilter.QueryFilter filter, EvidenceSheet sheet) {
        String value = "createdBy".equals(filter.getField()) ? sheet.getCreatedBy() : sheet.getOwnerGroupId();
        String expected = filter.getFilter().toString();
        return filter.isExact() ? expected.equals(value) : Pattern.compile(expected).matcher(value).find();
    }

    private static IResourceStore.IResourceId id(String id) {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn(id);
        return resourceId;
    }

    private void row(String id, String group, String createdBy) {
        var sheet = new EvidenceSheet();
        sheet.setOwnerGroupId(group);
        sheet.setCreatedBy(createdBy);
        rows.put(id, sheet);
    }

    @Test
    void anUnreadableSheetFailsTheListingInsteadOfShorteningIt() {
        row("s1", "g1", "alice");
        row("s2", "g1", "alice");
        unreadable.add("s2");

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.listByOwnerGroupId("g1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void erasureThatRunsOutOfPassesFails() throws Exception {
        IResourceStorage<EvidenceSheet> storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(anyString(), any(), eq(EvidenceSheet.class), any(String[].class))).thenReturn(storage);
        var sheet = new EvidenceSheet();
        sheet.setCreatedBy("alice");
        IResourceStorage.IResource<EvidenceSheet> resource = mock(IResourceStorage.IResource.class);
        when(resource.getData()).thenReturn(sheet);
        when(storage.read(anyString(), anyInt())).thenReturn(resource);
        int[] next = new int[1];
        when(storage.findResources(any(), anyString(), anyInt(), anyInt())).thenAnswer(call -> List.of(id("s" + next[0]++)));
        var endless = new EvidenceSheetStore(factory, mock(IDocumentBuilder.class));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> endless.deleteAllForUser("alice"));
    }

    @Test
    void theCascadeRemovesAnUnreadableSheetToo() throws Exception {
        row("s1", "g1", "alice");
        row("s2", "g1", "alice");
        unreadable.add("s2");

        assertEquals(2, store.deleteByOwnerGroupId("g1"));
        assertTrue(rows.isEmpty());
    }

    @Test
    void erasureIsNotStoppedByRowsThatOnlyARegexWouldTakeForTheUsers() throws Exception {
        for (int i = 0; i < IResourceStorage.MAX_RESULT_LIMIT; i++) {
            row("other" + i, "g1", "alice\n");
        }
        row("mine", "g1", "alice");

        assertEquals(List.of("alice"), store.listAllForUser("alice", 10).stream().map(EvidenceSheet::getCreatedBy).toList());
        assertEquals(1, store.deleteAllForUser("alice"));
        assertEquals(IResourceStorage.MAX_RESULT_LIMIT, rows.size());
    }
}
