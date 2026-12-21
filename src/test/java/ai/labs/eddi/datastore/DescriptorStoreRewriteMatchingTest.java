/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DescriptorStore#rewriteMatching} reaches a current version saved while
 * it ran (rt681 review of security F5): an update carries the owner over, and
 * the new row was not among the ids the first pass looked up.
 */
class DescriptorStoreRewriteMatchingTest {

    private static final String ID = "6b268ccf4b32643c9a4fff82";
    private static final Map<String, List<String>> OWNER = Map.of("ownerId", List.of("alice"));
    private static final UnaryOperator<String> PSEUDONYMIZE = s -> s.contains("alice") ? s.replace("alice", "gdpr-erased:k1:aa") : null;

    private IResourceStorage<String> storage;
    private DescriptorStore<String> store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(anyString(), any(), any(), any(String[].class))).thenAnswer(i -> storage);
        store = new DescriptorStore<>(factory, mock(IDocumentBuilder.class), String.class);
        when(storage.newResource(anyString(), anyInt(), anyString())).thenAnswer(i -> resource(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(storage.newHistoryResourceFor(any(), anyBoolean())).thenAnswer(i -> history(i.getArgument(0), i.getArgument(1)));
        when(storage.replaceHistory(any())).thenReturn(true);
    }

    @Test
    void aVersionSavedWhileTheRewriteRanIsRewrittenToo() throws Exception {
        // Round 1: v1 is current when looked up, but another principal saves v2 (owner
        // carried over) before the write, so v1 is history and v2 is a row the first
        // pass never saw.
        when(storage.findResourceIdsContainingAny(eq("ownerId"), anyCollection()))
                .thenReturn(List.of(id(1)), List.of(id(2)), List.of());
        when(storage.read(ID, 1)).thenReturn(resource(ID, 1, "owner=alice"));
        when(storage.read(ID, 2)).thenReturn(resource(ID, 2, "owner=alice;editedBy=bob"));
        doThrow(new IResourceStore.ResourceModifiedException("moved on")).when(storage).storeIfCurrentVersion(any(), eq(1));
        when(storage.findHistoryResourceIdsContainingAny(eq("ownerId"), anyCollection()))
                .thenReturn(List.of(id(1)), List.of(), List.of());
        when(storage.readHistory(ID, 1)).thenReturn(history(resource(ID, 1, "owner=alice"), false));

        long rewritten = store.rewriteMatching(OWNER, PSEUDONYMIZE);

        assertEquals(2, rewritten);
        verify(storage).storeIfCurrentVersion(resourceWith("owner=gdpr-erased:k1:aa;editedBy=bob"), eq(2));
    }

    @Test
    void aStoreThatNeverSettlesIsReportedNotSilentlyLeft() throws Exception {
        when(storage.findResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of(id(1)));
        when(storage.read(ID, 1)).thenReturn(resource(ID, 1, "owner=alice"));
        doThrow(new IResourceStore.ResourceModifiedException("moved on")).when(storage).storeIfCurrentVersion(any(), eq(1));
        when(storage.findHistoryResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of());

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.rewriteMatching(OWNER, PSEUDONYMIZE));
    }

    @Test
    void aGuardedWriteLandsOnlyWhileTheStampIsUnchanged() throws Exception {
        when(storage.findResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of(id(1)), List.of());
        when(storage.read(ID, 1)).thenReturn(resource(ID, 1, "owner=alice;stamp=111"));
        when(storage.findHistoryResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of());

        long rewritten = store.rewriteMatching(OWNER, PSEUDONYMIZE, STAMP);

        assertEquals(1, rewritten);
        verify(storage).storeIfFieldEquals(resourceWith("owner=gdpr-erased:k1:aa;stamp=111"), eq("lastModifiedOn"), eq(111L));
        verify(storage, never()).storeIfCurrentVersion(any(), anyInt());
    }

    @Test
    void aRevokeThatKeepsTheVersionIsReadAgainNotOverwritten() throws Exception {
        // Round 1 read stamp 111; before the write a revocation rewrote the row at the
        // same version and stamped it 222, so the guarded write is refused. Round 2
        // reads the row as stored now (grant already gone) and rewrites that.
        when(storage.findResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of(id(1)), List.of(id(1)), List.of());
        when(storage.read(ID, 1)).thenReturn(resource(ID, 1, "owner=alice;grant=bob;stamp=111"),
                resource(ID, 1, "owner=alice;stamp=222"));
        doThrow(new IResourceStore.ResourceModifiedException("stamp moved")).when(storage)
                .storeIfFieldEquals(any(), eq("lastModifiedOn"), eq(111L));
        when(storage.findHistoryResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of());

        long rewritten = store.rewriteMatching(OWNER, PSEUDONYMIZE, STAMP);

        assertEquals(1, rewritten);
        verify(storage).storeIfFieldEquals(resourceWith("owner=gdpr-erased:k1:aa;stamp=222"), eq("lastModifiedOn"), eq(222L));
        // The stale snapshot was offered once and refused; only the fresh one landed.
        verify(storage, times(2)).storeIfFieldEquals(any(), eq("lastModifiedOn"), anyLong());
    }

    @Test
    void aRowWithoutAStampMustStillHaveNone() throws Exception {
        when(storage.findResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of(id(1)), List.of());
        when(storage.read(ID, 1)).thenReturn(resource(ID, 1, "owner=alice"));
        when(storage.findHistoryResourceIdsContainingAny(eq("ownerId"), anyCollection())).thenReturn(List.of());

        assertEquals(1, store.rewriteMatching(OWNER, PSEUDONYMIZE, STAMP));

        verify(storage).storeIfFieldsEqual(resourceWith("owner=gdpr-erased:k1:aa"), argThat(m -> m.size() == 1 && m.containsKey("lastModifiedOn")
                && m.get("lastModifiedOn") == null));
    }

    private static final Function<String, Long> STAMP = data -> {
        int at = data.indexOf("stamp=");
        return at < 0 ? null : Long.valueOf(data.substring(at + 6));
    };

    private static IResourceStore.IResourceId id(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static IResourceStorage.IResource<String> resource(String id, Integer version, String data) {
        return new IResourceStorage.IResource<>() {
            @Override
            public String getData() {
                return data;
            }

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

    private static IResourceStorage.IHistoryResource<String> history(IResourceStorage.IResource<String> resource, boolean deleted) {
        return new IResourceStorage.IHistoryResource<>() {
            @Override
            public boolean isDeleted() {
                return deleted;
            }

            @Override
            public String getData() throws IOException {
                return resource.getData();
            }

            @Override
            public String getId() {
                return resource.getId();
            }

            @Override
            public Integer getVersion() {
                return resource.getVersion();
            }
        };
    }

    private static IResourceStorage.IResource<String> resourceWith(String data) {
        return argThat(r -> {
            try {
                return r != null && data.equals(r.getData());
            } catch (IOException e) {
                return false;
            }
        });
    }
}
