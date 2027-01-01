/* Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.persistence.DamagedMetadataException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.PersistenceException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A persistence that actually stores things, so a write can be followed by a
 * real decrypt, with the conditional-write semantics of the production stores.
 * Counts the calls some tests assert on.
 * <p>
 * Every read hands back a copy, as a database read does. Handing back the live
 * instance would let a caller mutate storage by accident — and a guarded write
 * would then compare the row against itself and pass for the wrong reason.
 */
final class InMemorySecretPersistence implements ISecretPersistence {

    final Map<String, EncryptedSecret> secrets = new LinkedHashMap<>();
    final Map<String, EncryptedDek> deks = new LinkedHashMap<>();
    final Map<String, String> meta = new LinkedHashMap<>();

    int upsertSecretCalls;
    int insertIfAbsentCalls;
    int findSecretCalls;
    int updateSecretGrantCalls;
    int findDekCalls;
    int resealInPlaceCalls;

    /**
     * When set, runs at the start of {@link #resealSecretInPlace} — a concurrent
     * writer landing between a read and its write-back, made deterministic.
     */
    Runnable beforeResealInPlace;

    /**
     * When set, every {@link #getMetaValue} throws it — a transient store error.
     */
    RuntimeException metaReadFailure;

    /** When set, the next {@link #getMetaValue} of this key fails, once. */
    String failNextMetaReadOf;

    /**
     * When set, the next {@link #getMetaValue} of this key reports "absent" even
     * though a value is stored — the read-then-create window another node's first
     * write lands in, made deterministic.
     */
    String hideMetaOnceFor;

    /**
     * When set, every {@link #setMetaValue} of {@link #metaWriteFailureKey} (of
     * every key, if that is null) throws it — a failed metadata write.
     */
    RuntimeException metaWriteFailure;

    /** The key {@link #metaWriteFailure} applies to; null = every key. */
    String metaWriteFailureKey;

    /** When true, the double is a store that by its type keeps no metadata. */
    boolean noMetadata;

    /**
     * Metadata entries that exist and hold no text, as MongoDB can: reading one
     * fails, insert-if-absent leaves it, a write or a delete ends it.
     */
    final Set<String> damagedMeta = new HashSet<>();

    /** Turns the stored entry into one that holds no text. */
    void damageMeta(String key) {
        meta.remove(key);
        damagedMeta.add(key);
    }

    @Override
    public boolean keepsMetadata() {
        return !noMetadata;
    }

    /**
     * Runs once, immediately after the next {@link #findSecret} has taken its copy
     * — i.e. between a reader's read and whatever that reader writes next. That is
     * the window a concurrent writer lands in, made deterministic.
     */
    Runnable afterNextFind;

    /** Runs once, before the next {@link #insertDek} — a racing first store. */
    Runnable beforeNextInsertDek;

    /** Runs once, before the next {@link #updateDekWrapping}. */
    Runnable beforeNextDekRewrap;

    /** When set, the next {@link #updateDekWrapping} call throws it. */
    RuntimeException failNextDekRewrap;

    /**
     * Fails every {@link #updateDekWrapping} after this many successful ones; -1 =
     * never.
     */
    int failDekRewrapsAfter = -1;

    private static String key(String tenantId, String keyName) {
        return tenantId + "/" + keyName;
    }

    private static String dekKey(String tenantId, int generation) {
        return tenantId + "/" + generation;
    }

    static EncryptedSecret copyOf(EncryptedSecret s) {
        EncryptedSecret copy = new EncryptedSecret(s.getId(), s.getTenantId(), s.getKeyName(), s.getEncryptedValue(), s.getIv(), s.getDekId(),
                s.getChecksum(), s.getDescription(), s.getAllowedAgents() == null ? null : SecretMetadata.copyOf(s.getAllowedAgents()),
                s.getAllowedHosts() == null ? null : SecretMetadata.copyOf(s.getAllowedHosts()), s.getCreatedAt(), s.getLastAccessedAt(),
                s.getLastRotatedAt());
        copy.setAllowedAgentsTag(s.getAllowedAgentsTag());
        copy.setAllowedHostsTag(s.getAllowedHostsTag());
        copy.setSendAsDataTag(s.getSendAsDataTag());
        copy.setUnreadableFields(s.getUnreadableFields());
        return copy;
    }

    static EncryptedDek copyOf(EncryptedDek d) {
        return new EncryptedDek(d.getId(), d.getTenantId(), d.getGeneration(), d.getEncryptedDek(), d.getIv(), d.getCreatedAt());
    }

    /**
     * Mirrors both production stores: a null grant or description is "not supplied"
     * — kept on an update, defaulted on an insert.
     */
    @Override
    public void upsertSecret(EncryptedSecret secret) {
        upsertSecretCalls++;
        EncryptedSecret existing = secrets.get(key(secret.getTenantId(), secret.getKeyName()));
        EncryptedSecret written = copyOf(secret);
        if (existing != null) {
            written.setCreatedAt(existing.getCreatedAt());
            // Neither production store names this field on an update.
            written.setSendAsDataTag(existing.getSendAsDataTag());
            // As both production stores: a list that is kept keeps its tag.
            if (secret.getAllowedAgents() == null) {
                written.setAllowedAgents(existing.getAllowedAgents());
                written.setAllowedAgentsTag(existing.getAllowedAgentsTag());
            }
            if (secret.getDescription() == null) {
                written.setDescription(existing.getDescription());
            }
            if (secret.getAllowedHosts() == null) {
                written.setAllowedHosts(existing.getAllowedHosts());
                written.setAllowedHostsTag(existing.getAllowedHostsTag());
            }
        } else if (secret.getAllowedAgents() == null) {
            written.setAllowedAgents(List.of(SecretMetadata.WILDCARD_AGENT));
        }
        secrets.put(key(secret.getTenantId(), secret.getKeyName()), written);
    }

    @Override
    public boolean insertSecretIfAbsent(EncryptedSecret secret) {
        insertIfAbsentCalls++;
        return secrets.putIfAbsent(key(secret.getTenantId(), secret.getKeyName()), copyOf(secret)) == null;
    }

    @Override
    public Optional<EncryptedSecret> findSecret(String tenantId, String keyName) {
        findSecretCalls++;
        Optional<EncryptedSecret> read = Optional.ofNullable(secrets.get(key(tenantId, keyName))).map(InMemorySecretPersistence::copyOf);
        Runnable hook = afterNextFind;
        afterNextFind = null;
        if (hook != null) {
            hook.run();
        }
        return read;
    }

    @Override
    public boolean deleteSecret(String tenantId, String keyName) {
        return secrets.remove(key(tenantId, keyName)) != null;
    }

    @Override
    public List<EncryptedSecret> listSecretsByTenant(String tenantId) {
        var result = new ArrayList<EncryptedSecret>();
        for (var entry : secrets.entrySet()) {
            if (entry.getValue().getTenantId().equals(tenantId)) {
                result.add(copyOf(entry.getValue()));
            }
        }
        return result;
    }

    @Override
    public boolean updateSecretSealing(EncryptedSecret secret, String expectedDekId) {
        EncryptedSecret stored = secrets.get(key(secret.getTenantId(), secret.getKeyName()));
        if (stored == null || !Objects.equals(stored.getDekId(), expectedDekId)) {
            return false;
        }
        stored.setEncryptedValue(secret.getEncryptedValue());
        stored.setIv(secret.getIv());
        stored.setDekId(secret.getDekId());
        stored.setLastRotatedAt(secret.getLastRotatedAt());
        stored.setChecksum(secret.getChecksum());
        return true;
    }

    @Override
    public boolean resealSecretInPlace(String tenantId, String keyName, String dekId, String expectedIv, String encryptedValue, String iv,
                                       String checksum) {
        resealInPlaceCalls++;
        if (beforeResealInPlace != null) {
            beforeResealInPlace.run();
        }
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null || !Objects.equals(stored.getDekId(), dekId) || !Objects.equals(stored.getIv(), expectedIv)) {
            return false;
        }
        stored.setEncryptedValue(encryptedValue);
        stored.setIv(iv);
        if (checksum != null) {
            stored.setChecksum(checksum);
        }
        return true;
    }

    /**
     * When set, runs at the start of {@link #updateSecretIfPresent} — a concurrent
     * delete, say.
     */
    Runnable beforeUpdateIfPresent;

    @Override
    public Optional<EncryptedSecret> updateSecretIfPresent(EncryptedSecret secret) {
        if (beforeUpdateIfPresent != null) {
            beforeUpdateIfPresent.run();
        }
        EncryptedSecret stored = secrets.get(key(secret.getTenantId(), secret.getKeyName()));
        if (stored == null) {
            return Optional.empty();
        }
        EncryptedSecret replaced = copyOf(stored);
        upsertSecret(secret);
        loseAcknowledgement();
        return Optional.of(replaced);
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrant(String tenantId, String keyName, List<String> allowedAgents, String description,
                                                       String allowedAgentsTag) {
        updateSecretGrantCalls++;
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null) {
            return Optional.empty();
        }
        EncryptedSecret replaced = copyOf(stored);
        stored.setAllowedAgents(allowedAgents == null ? null : List.copyOf(allowedAgents));
        stored.setDescription(description);
        stored.setAllowedAgentsTag(allowedAgentsTag);
        loseAcknowledgement();
        return Optional.of(replaced);
    }

    /**
     * Thrown once by the next write of a secret's lists, after it is stored — an
     * acknowledgement that got lost.
     */
    RuntimeException loseNextAcknowledgement;

    private void loseAcknowledgement() {
        RuntimeException lost = loseNextAcknowledgement;
        loseNextAcknowledgement = null;
        if (lost != null) {
            throw lost;
        }
    }

    /** Runs once, at the start of the next {@link #bindSecretGrantTag}. */
    Runnable beforeNextBindTag;

    int bindTagCalls;

    /** Thrown by every {@link #bindSecretGrantTag} while set. */
    RuntimeException bindTagFailure;

    @Override
    public boolean bindSecretGrantTag(String tenantId, String keyName, VaultGrantBinding.Field field, List<String> listAsRead, String tagAsRead,
                                      String newTag) {
        bindTagCalls++;
        if (bindTagFailure != null) {
            throw bindTagFailure;
        }
        Runnable hook = beforeNextBindTag;
        beforeNextBindTag = null;
        if (hook != null) {
            hook.run();
        }
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null) {
            return false;
        }
        if (field == VaultGrantBinding.Field.AGENTS) {
            if (!SecretMetadata.sameGrant(stored.getAllowedAgents(), listAsRead) || !Objects.equals(stored.getAllowedAgentsTag(), tagAsRead)) {
                return false;
            }
            stored.setAllowedAgentsTag(newTag);
        } else {
            if (!sameHosts(stored.getAllowedHosts(), listAsRead) || !Objects.equals(stored.getAllowedHostsTag(), tagAsRead)) {
                return false;
            }
            stored.setAllowedHostsTag(newTag);
        }
        return true;
    }

    /** Runs once, at the start of the next {@link #confirmSecretGrantTags}. */
    Runnable beforeNextConfirm;

    @Override
    public boolean confirmSecretGrantTags(String tenantId, String keyName, List<String> agentsAsRead, String agentsTagAsRead,
                                          String newAgentsTag, List<String> hostsAsRead, String hostsTagAsRead, String newHostsTag) {
        Runnable hook = beforeNextConfirm;
        beforeNextConfirm = null;
        if (hook != null) {
            hook.run();
        }
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null || !SecretMetadata.sameGrant(stored.getAllowedAgents(), agentsAsRead)
                || !sameHosts(stored.getAllowedHosts(), hostsAsRead) || !Objects.equals(stored.getAllowedAgentsTag(), agentsTagAsRead)
                || !Objects.equals(stored.getAllowedHostsTag(), hostsTagAsRead)) {
            return false;
        }
        stored.setAllowedAgentsTag(newAgentsTag);
        stored.setAllowedHostsTag(newHostsTag);
        Runnable after = afterNextConfirm;
        afterNextConfirm = null;
        if (after != null) {
            after.run();
        }
        return true;
    }

    /** Runs once, right after the next confirmation that was written. */
    Runnable afterNextConfirm;

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHostsIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedHosts,
                                                                         List<String> allowedHosts, String allowedHostsTag) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null || !sameHosts(stored.getAllowedHosts(), expectedAllowedHosts)) {
            return Optional.empty();
        }
        return updateSecretAllowedHosts(tenantId, keyName, allowedHosts, allowedHostsTag);
    }

    /**
     * When set, the next {@link #findDek(String, int)} throws it — a store that is
     * briefly unreachable.
     */
    RuntimeException failNextFindDek;

    private static boolean sameHosts(List<String> left, List<String> right) {
        return new HashSet<>(left == null ? List.<String>of() : left).equals(new HashSet<>(right == null ? List.<String>of() : right));
    }

    /**
     * What a node from before grant tags, or anybody with database access, does:
     * changes a list and leaves its tag as it was.
     */
    void writeListWithoutTag(String tenantId, String keyName, VaultGrantBinding.Field field, List<String> list) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (field == VaultGrantBinding.Field.AGENTS) {
            stored.setAllowedAgents(list);
        } else {
            stored.setAllowedHosts(list);
        }
    }

    /** Removes both tags of a row: the shape of a row from before tags existed. */
    void stripTags(String tenantId, String keyName) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        stored.setAllowedAgentsTag(null);
        stored.setAllowedHostsTag(null);
    }

    /** The stored row itself, not a copy: for assertions and for tampering. */
    EncryptedSecret stored(String tenantId, String keyName) {
        return secrets.get(key(tenantId, keyName));
    }

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHosts(String tenantId, String keyName, List<String> allowedHosts, String allowedHostsTag) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null) {
            return Optional.empty();
        }
        EncryptedSecret replaced = copyOf(stored);
        stored.setAllowedHosts(allowedHosts == null ? List.of() : List.copyOf(allowedHosts));
        stored.setAllowedHostsTag(allowedHostsTag);
        loseAcknowledgement();
        return Optional.of(replaced);
    }

    @Override
    public Optional<EncryptedSecret> updateSecretSendAsData(String tenantId, String keyName, String sendAsDataTag) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null) {
            return Optional.empty();
        }
        EncryptedSecret replaced = copyOf(stored);
        stored.setSendAsDataTag(sendAsDataTag);
        loseAcknowledgement();
        return Optional.of(replaced);
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrantIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedAgents,
                                                                  List<String> allowedAgents,
                                                                  String description, String allowedAgentsTag) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored == null || !SecretMetadata.sameGrant(stored.getAllowedAgents(), expectedAllowedAgents)) {
            return Optional.empty();
        }
        return updateSecretGrant(tenantId, keyName, allowedAgents, description != null ? description : stored.getDescription(),
                allowedAgentsTag);
    }

    @Override
    public void touchLastAccessed(String tenantId, String keyName, Instant lastAccessedAt) {
        EncryptedSecret stored = secrets.get(key(tenantId, keyName));
        if (stored != null) {
            stored.setLastAccessedAt(lastAccessedAt);
        }
    }

    @Override
    public void upsertDek(EncryptedDek dek) {
        deks.put(dekKey(dek.getTenantId(), dek.getGeneration()), copyOf(dek));
    }

    @Override
    public boolean insertDek(EncryptedDek dek) {
        Runnable hook = beforeNextInsertDek;
        beforeNextInsertDek = null;
        if (hook != null) {
            hook.run();
        }
        return deks.putIfAbsent(dekKey(dek.getTenantId(), dek.getGeneration()), copyOf(dek)) == null;
    }

    @Override
    public boolean updateDekWrapping(EncryptedDek dek, String expectedIv) {
        Runnable hook = beforeNextDekRewrap;
        beforeNextDekRewrap = null;
        if (hook != null) {
            hook.run();
        }
        RuntimeException failure = failNextDekRewrap;
        failNextDekRewrap = null;
        if (failure != null) {
            throw failure;
        }
        if (failDekRewrapsAfter == 0) {
            throw new PersistenceException("simulated failure part-way through a KEK rotation");
        }
        EncryptedDek stored = deks.get(dekKey(dek.getTenantId(), dek.getGeneration()));
        if (stored == null || !Objects.equals(stored.getIv(), expectedIv)) {
            return false;
        }
        stored.setEncryptedDek(dek.getEncryptedDek());
        stored.setIv(dek.getIv());
        if (failDekRewrapsAfter > 0) {
            failDekRewrapsAfter--;
        }
        return true;
    }

    @Override
    public boolean deleteDekIfWrappedWith(String tenantId, int generation, String expectedIv) {
        EncryptedDek stored = deks.get(dekKey(tenantId, generation));
        if (stored == null || !Objects.equals(stored.getIv(), expectedIv)) {
            return false;
        }
        deks.remove(dekKey(tenantId, generation));
        return true;
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId) {
        findDekCalls++;
        return listDeks(tenantId).stream().reduce((first, second) -> second);
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId, int generation) {
        findDekCalls++;
        RuntimeException failure = failNextFindDek;
        failNextFindDek = null;
        if (failure != null) {
            throw failure;
        }
        return Optional.ofNullable(deks.get(dekKey(tenantId, generation))).map(InMemorySecretPersistence::copyOf);
    }

    @Override
    public List<EncryptedDek> listDeks(String tenantId) {
        return deks.values().stream().filter(d -> d.getTenantId().equals(tenantId)).sorted(Comparator.comparingInt(EncryptedDek::getGeneration))
                .map(InMemorySecretPersistence::copyOf).toList();
    }

    @Override
    public void deleteDek(String tenantId) {
        deks.entrySet().removeIf(e -> e.getValue().getTenantId().equals(tenantId));
    }

    @Override
    public List<EncryptedDek> listAllDeks() {
        return deks.values().stream().map(InMemorySecretPersistence::copyOf).toList();
    }

    @Override
    public String getMetaValue(String key) {
        if (metaReadFailure != null) {
            throw metaReadFailure;
        }
        if (key.equals(failNextMetaReadOf)) {
            failNextMetaReadOf = null;
            throw new PersistenceException("store unreachable");
        }
        if (key.equals(hideMetaOnceFor)) {
            hideMetaOnceFor = null;
            return null;
        }
        if (damagedMeta.contains(key)) {
            throw new DamagedMetadataException(key);
        }
        return noMetadata ? null : meta.get(key);
    }

    @Override
    public void setMetaValue(String key, String value) {
        if (metaWriteFailure != null && (metaWriteFailureKey == null || metaWriteFailureKey.equals(key))) {
            throw metaWriteFailure;
        }
        if (!noMetadata) {
            damagedMeta.remove(key);
            meta.put(key, value);
        }
    }

    /** When set, the next {@link #setMetaValueIfAbsent} for this key throws. */
    String failNextSetIfAbsentFor;

    /**
     * Runs once, just before the next {@link #setMetaValueIfAbsent} — e.g. a KEK
     * rotation elsewhere completing between the caller's check and its insert.
     */
    Runnable beforeNextSetIfAbsent;

    /**
     * Atomic, as both production stores are: {@link #hideMetaOnceFor} only fools a
     * plain {@link #getMetaValue}, never the insert-if-absent itself.
     */
    @Override
    public String setMetaValueIfAbsent(String key, String value) {
        Runnable hook = beforeNextSetIfAbsent;
        beforeNextSetIfAbsent = null;
        if (hook != null) {
            hook.run();
        }
        if (key.equals(failNextSetIfAbsentFor)) {
            failNextSetIfAbsentFor = null;
            throw new PersistenceException("simulated failure writing " + key);
        }
        if (noMetadata) {
            return null;
        }
        if (damagedMeta.contains(key)) {
            throw new DamagedMetadataException(key);
        }
        meta.putIfAbsent(key, value);
        return meta.get(key);
    }

    /** When set, the next {@link #deleteMetaValue} call throws it. */
    RuntimeException failNextMetaDelete;

    @Override
    public void deleteMetaValue(String key) {
        RuntimeException failure = failNextMetaDelete;
        failNextMetaDelete = null;
        if (failure != null) {
            throw failure;
        }
        damagedMeta.remove(key);
        meta.remove(key);
    }

    @Override
    public int deleteMetaValuesWithPrefix(String prefix) {
        int before = meta.size();
        meta.keySet().removeIf(key -> key.startsWith(prefix));
        return before - meta.size();
    }
}
