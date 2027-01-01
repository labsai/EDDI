/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor.TitleSource;
import ai.labs.eddi.engine.memory.model.ConversationState;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * @author ginccc
 */
@ApplicationScoped
public class ConversationDescriptorStore implements IConversationDescriptorStore {
    private static final Logger LOGGER = Logger.getLogger(ConversationDescriptorStore.class);
    private static final String FIELD_USER_ID = "userId";
    private final DescriptorStore<ConversationDescriptor> descriptorStore;

    /**
     * Every write forgets what the current request remembered about the
     * conversation's descriptor. Field-injected so that directly constructed
     * instances keep working; {@code null} there means nothing is remembered.
     */
    @Inject
    Instance<ConversationDescriptorMemo> descriptorMemoInstance;

    /**
     * The shortest time, in seconds, between two stamps of one conversation's
     * {@code lastModifiedOn} from this node; {@code 0} (the default, and what a
     * directly constructed instance gets) stamps on every turn. See
     * {@link #updateTimeStamp}.
     */
    @ConfigProperty(name = "eddi.conversations.last-modified-min-interval-seconds", defaultValue = "0")
    long lastModifiedMinIntervalSeconds;

    /**
     * Upper bound on the conversations whose last stamp this node remembers. An
     * evicted entry costs one extra stamp, never a missed one; at roughly 200 bytes
     * an entry this stays under 5 MB.
     */
    static final long STAMP_MEMO_MAX_ENTRIES = 20_000;

    /**
     * The conversations this node stamped within the interval, each with the clock
     * reading taken <em>before</em> its stamp was sent; {@code null} when the
     * interval is 0. The interval is measured from that reading, not from the
     * acknowledgment, so a slow write cannot stretch the lag past the interval. The
     * cache's own expiry only bounds memory.
     */
    private volatile Cache<String, Long> recentlyStamped;
    private volatile Ticker stampTicker = Ticker.systemTicker();
    private volatile long stampIntervalNanos;

    @Inject
    public ConversationDescriptorStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        descriptorStore = new DescriptorStore<>(storageFactory, documentBuilder, ConversationDescriptor.class);
    }

    @PostConstruct
    void initStampThrottle() {
        configureStampThrottle(lastModifiedMinIntervalSeconds, Ticker.systemTicker());
    }

    /** Sets up (or, at {@code seconds <= 0}, switches off) the stamp throttle. */
    void configureStampThrottle(long seconds, Ticker ticker) {
        stampTicker = ticker;
        stampIntervalNanos = Duration.ofSeconds(Math.max(seconds, 0)).toNanos();
        recentlyStamped = seconds <= 0
                ? null
                : Caffeine.newBuilder().maximumSize(STAMP_MEMO_MAX_ENTRIES).expireAfterWrite(Duration.ofSeconds(seconds)).ticker(ticker)
                        .build();
    }

    /**
     * Stamps the conversation's {@code lastModifiedOn}, which the retention sweep
     * and the listings sort and filter on, with one update of that field.
     * <p>
     * With {@code eddi.conversations.last-modified-min-interval-seconds} above 0, a
     * conversation this node stamped successfully less than that long ago is not
     * stamped again. The interval runs from the moment the earlier stamp was sent,
     * so a slow write does not extend it, and the stored value then trails the
     * conversation's last turn by less than the interval (unless a full descriptor
     * write lowered it, which the throttle cannot see): the first turn a node runs
     * for a conversation always stamps, a failed stamp is not remembered (the next
     * turn retries), and there is no trailing stamp, so the last turn before a
     * pause can be up to the interval older than what is stored. Each node keeps
     * its own record, so a conversation moving between nodes is stamped more often,
     * never less.
     * <p>
     * This used to be a read-modify-write: the current id, the descriptor read
     * twice over and a version-checked replace of the whole document — three reads
     * and a write on every turn, and a replace that could undo a concurrent edit of
     * any other descriptor field. A failure is logged and swallowed rather than
     * thrown: the turn has already been stored, and the next turn stamps again.
     */
    @Override
    public void updateTimeStamp(String conversationId) {
        Cache<String, Long> throttle = recentlyStamped;
        Ticker ticker = stampTicker;
        long sampledAtNanos = ticker.read();
        if (throttle != null && conversationId != null) {
            Long lastSampled = throttle.getIfPresent(conversationId);
            if (lastSampled != null && sampledAtNanos - lastSampled < stampIntervalNanos) {
                return;
            }
        }
        ConversationDescriptorMemo.forget(descriptorMemoInstance, conversationId);
        long now = System.currentTimeMillis();
        boolean stamped;
        try {
            stamped = descriptorStore.touchLastModified(conversationId, now);
            if (!stamped) {
                LOGGER.debugf("No live descriptor to stamp for conversation %s", sanitize(conversationId));
            }
        } catch (UnsupportedOperationException e) {
            stamped = updateTimeStampByRewrite(conversationId, now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not update lastModifiedOn of conversation %s: %s", sanitize(conversationId), e.getMessage());
            stamped = false;
        }
        if (stamped && throttle != null && conversationId != null) {
            throttle.put(conversationId, sampledAtNanos);
        }
    }

    /**
     * For a storage backend that cannot update a single field; neither shipped
     * storage takes this path. Keeps a later stored value, as the single update
     * does, but a read-modify-write is not atomic.
     */
    private boolean updateTimeStampByRewrite(String conversationId, long now) {
        try {
            var resourceId = descriptorStore.getCurrentResourceId(conversationId);
            var descriptor = descriptorStore.readDescriptor(conversationId, resourceId.getVersion());
            Date stored = descriptor.getLastModifiedOn();
            if (stored != null && stored.getTime() >= now) {
                return true;
            }
            descriptor.setLastModifiedOn(new Date(now));
            descriptorStore.setDescriptor(conversationId, resourceId.getVersion(), descriptor);
            return true;
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            LOGGER.debugf("No live descriptor to stamp for conversation %s", sanitize(conversationId));
            return false;
        }
    }

    @Override
    public List<ConversationDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        return descriptorStore.readDescriptors(type, filter, index, limit, includeDeleted);
    }

    @Override
    public List<ConversationDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted,
                                                        List<IResourceFilter.QueryFilters> restrictions)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        return descriptorStore.readDescriptorsRestricted(type, filter, index, limit, includeDeleted, restrictions);
    }

    @Override
    public ConversationDescriptor readDescriptor(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        return descriptorStore.readDescriptor(resourceId, version);
    }

    @Override
    public ConversationDescriptor readDescriptorFromPrimary(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        return descriptorStore.readDescriptorFromPrimary(resourceId, version);
    }

    @Override
    public ConversationDescriptor readDescriptorWithHistory(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        return descriptorStore.readDescriptorWithHistory(resourceId, version);
    }

    @Override
    public Integer updateDescriptor(String resourceId, Integer version, ConversationDescriptor descriptor)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {

        ConversationDescriptorMemo.forget(descriptorMemoInstance, resourceId);
        return descriptorStore.updateDescriptor(resourceId, version, descriptor);
    }

    @Override
    public void setDescriptor(String resourceId, Integer version, ConversationDescriptor descriptor)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        ConversationDescriptorMemo.forget(descriptorMemoInstance, resourceId);
        descriptorStore.setDescriptor(resourceId, version, descriptor);
    }

    @Override
    public void createDescriptor(String resourceId, Integer version, ConversationDescriptor descriptor) throws IResourceStore.ResourceStoreException {

        ConversationDescriptorMemo.forget(descriptorMemoInstance, resourceId);
        descriptorStore.createDescriptor(resourceId, version, descriptor);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return descriptorStore.getCurrentResourceId(id);
    }

    @Override
    public void deleteDescriptor(String resourceId, Integer version)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {

        ConversationDescriptorMemo.forget(descriptorMemoInstance, resourceId);
        descriptorStore.deleteDescriptor(resourceId, version);
    }

    @Override
    public void deleteAllDescriptor(String resourceId) {
        ConversationDescriptorMemo.forget(descriptorMemoInstance, resourceId);
        descriptorStore.deleteAllDescriptor(resourceId);
    }

    @Override
    public Set<String> findIdsByUserId(String userId) {
        return descriptorStore.findIdsByField(FIELD_USER_ID, userId);
    }

    @Override
    public ConversationDescriptor readNewestFromPrimary(String resourceId) throws IResourceStore.ResourceStoreException {
        return descriptorStore.readNewestFromPrimary(resourceId);
    }

    @Override
    public List<ConversationDescriptor> findByOriginId(String originId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return descriptorStore.findByOriginId(originId);
    }

    @Override
    public boolean writeGeneratedTitle(String conversationId, String title, TitleSource source) {
        Objects.requireNonNull(title, "title");
        if (source != TitleSource.AUTO && source != TitleSource.LLM) {
            throw new IllegalArgumentException("Not a generated title source: " + source);
        }
        // AUTO lands only where there is no title at all; LLM also replaces AUTO.
        List<String> replaceable = source == TitleSource.LLM ? List.of(TitleSource.AUTO.name()) : List.of();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put(ConversationDescriptor.FIELD_TITLE, title);
        fields.put(ConversationDescriptor.FIELD_TITLE_SOURCE, source.name());
        return setFields(conversationId, fields, ConversationDescriptor.FIELD_TITLE_SOURCE, replaceable);
    }

    @Override
    public boolean writeOwnerEdit(String conversationId, String title, Boolean pinned) {
        if (title == null && pinned == null) {
            throw new IllegalArgumentException("Nothing to write: neither a title nor a pin");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (title != null) {
            fields.put(ConversationDescriptor.FIELD_TITLE, title);
            fields.put(ConversationDescriptor.FIELD_TITLE_SOURCE, TitleSource.USER.name());
        }
        if (pinned != null) {
            fields.put(ConversationDescriptor.FIELD_PINNED, pinned);
        }
        return setFields(conversationId, fields, null, List.of());
    }

    @Override
    public boolean markEnded(String conversationId) {
        return setFields(conversationId, Map.of(ConversationDescriptor.FIELD_CONVERSATION_STATE, ConversationState.ENDED.name()), null,
                List.of());
    }

    private boolean setFields(String conversationId, Map<String, Object> fields, String guardField, Collection<String> replaceable) {
        ConversationDescriptorMemo.forget(descriptorMemoInstance, conversationId);
        try {
            return descriptorStore.setFieldsIf(conversationId, fields, guardField, replaceable);
        } catch (UnsupportedOperationException e) {
            return setFieldsByRewrite(conversationId, fields, guardField, replaceable);
        }
    }

    /**
     * For a storage backend that cannot update single fields: a read-modify-write
     * of the whole descriptor. Not atomic — the backends EDDI ships both take the
     * single update above.
     */
    private boolean setFieldsByRewrite(String conversationId, Map<String, Object> fields, String guardField, Collection<String> replaceable) {
        try {
            var resourceId = descriptorStore.getCurrentResourceId(conversationId);
            var descriptor = descriptorStore.readDescriptor(conversationId, resourceId.getVersion());
            if (guardField != null && descriptor.getTitleSource() != null && !replaceable.contains(descriptor.getTitleSource().name())) {
                return false;
            }
            if (fields.containsKey(ConversationDescriptor.FIELD_TITLE)) {
                descriptor.setTitle((String) fields.get(ConversationDescriptor.FIELD_TITLE));
                descriptor.setTitleSource(TitleSource.valueOf((String) fields.get(ConversationDescriptor.FIELD_TITLE_SOURCE)));
            }
            if (fields.get(ConversationDescriptor.FIELD_PINNED) instanceof Boolean pinned) {
                descriptor.setPinned(pinned);
            }
            if (fields.get(ConversationDescriptor.FIELD_CONVERSATION_STATE) instanceof String state) {
                descriptor.setConversationState(ConversationState.valueOf(state));
            }
            descriptorStore.setDescriptor(conversationId, resourceId.getVersion(), descriptor);
            return true;
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            LOGGER.debugf("No live descriptor to update for conversation %s", sanitize(conversationId));
            return false;
        }
    }
}
