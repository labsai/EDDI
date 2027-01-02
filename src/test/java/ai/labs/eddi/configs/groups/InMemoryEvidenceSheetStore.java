/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An {@link IEvidenceSheetStore} over serialized documents, so a caller never
 * shares an instance with what is stored - like a database. Runs the store
 * contract and backs the service and tool tests.
 */
public class InMemoryEvidenceSheetStore implements IEvidenceSheetStore {

    private static final AtomicInteger IDS = new AtomicInteger();

    private final ObjectMapper mapper = mapper();
    private final Map<String, byte[]> documents = new LinkedHashMap<>();

    private static ObjectMapper mapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        SerializationCustomizer.configureObjectMapper(mapper, false);
        return mapper;
    }

    @Override
    public synchronized String create(EvidenceSheet sheet) throws IResourceStore.ResourceStoreException {
        String id = String.format("%024x", IDS.incrementAndGet());
        sheet.setId(id);
        documents.put(id, write(sheet));
        return id;
    }

    @Override
    public synchronized EvidenceSheet read(String id) throws IResourceStore.ResourceNotFoundException {
        byte[] document = documents.get(id);
        if (document == null) {
            throw new IResourceStore.ResourceNotFoundException("Evidence sheet not found.");
        }
        return parse(document);
    }

    @Override
    public synchronized void updateIfRevision(EvidenceSheet sheet, long expectedRevision)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException {
        byte[] stored = documents.get(sheet.getId());
        if (stored == null) {
            throw new SheetGoneException("Evidence sheet no longer exists.", null);
        }
        if (parse(stored).getRevision() != expectedRevision) {
            throw new IResourceStore.ResourceModifiedException("modified");
        }
        documents.put(sheet.getId(), write(sheet));
    }

    @Override
    public synchronized void delete(String id) {
        documents.remove(id);
    }

    @Override
    public synchronized List<EvidenceSheet> listByOwnerGroupId(String ownerGroupId) {
        List<EvidenceSheet> sheets = new ArrayList<>();
        for (byte[] document : documents.values()) {
            EvidenceSheet sheet = parse(document);
            if (sheet.getOwnerGroupId().equals(ownerGroupId)) {
                sheets.add(sheet);
            }
        }
        sheets.sort(Comparator.comparing(EvidenceSheet::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())));
        return sheets;
    }

    @Override
    public synchronized long deleteByOwnerGroupId(String ownerGroupId) {
        List<EvidenceSheet> sheets = listByOwnerGroupId(ownerGroupId);
        sheets.forEach(s -> documents.remove(s.getId()));
        return sheets.size();
    }

    @Override
    public synchronized long deleteAllForUser(String userId) {
        List<String> ids = documents.values().stream().map(this::parse).filter(s -> userId.equals(s.getCreatedBy())).map(EvidenceSheet::getId)
                .toList();
        ids.forEach(documents::remove);
        return ids.size();
    }

    @Override
    public synchronized List<EvidenceSheet> listAllForUser(String userId, int limit) {
        return documents.values().stream().map(this::parse).filter(s -> userId.equals(s.getCreatedBy()))
                .sorted(Comparator.comparing(EvidenceSheet::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))).limit(limit)
                .toList();
    }

    private byte[] write(EvidenceSheet sheet) throws IResourceStore.ResourceStoreException {
        try {
            return mapper.writeValueAsBytes(sheet);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getMessage(), e);
        }
    }

    private EvidenceSheet parse(byte[] document) {
        try {
            return mapper.readValue(document, EvidenceSheet.class);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
