/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.utils.PageBounds;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads one configuration resource's change history for a caller: {@code GET
 * …/{id}/changes} on every configuration store ({@code IRestVersionInfo}).
 * <p>
 * Reading it takes what reading the resource takes ({@link AccessLevel#VIEW}).
 * How much of a row comes back depends on the caller's level:
 * <ul>
 * <li>VIEW: what happened, when, to which version, how it arrived, and the
 * author's name as the user directory knows it (never an address: a name shaped
 * like one, the principal or a display name, is left out);</li>
 * <li>EDIT and above: also the note, the client, the detail, the changeset, the
 * version it was based on or restored from, and the {@code compatible}
 * flag;</li>
 * <li>an administrator: also the raw principal.</li>
 * </ul>
 * A deleted resource keeps its descriptor, so the same levels apply to it. Once
 * that is purged too, only a caller who sees everything still reads the rows;
 * anyone else gets an empty list, or 403 under {@code admin-only} legacy
 * visibility, where a resource without an owner is not theirs to read.
 */
// Unremovable: IRestVersionInfo's default method reaches this bean through
// CDI.current().select, which ArC's unused-bean removal does not see.
@Unremovable
@ApplicationScoped
public class ConfigChangeHistory {

    static final int DEFAULT_LIMIT = 20;

    private static final Set<String> NOT_A_PERSON = Set.of(ChangeContext.SYSTEM_ACTOR, ChangeContext.ANONYMOUS_ACTOR);

    private final IConfigChangeStore store;
    private final ResourceAccessGuard accessGuard;

    @Inject
    public ConfigChangeHistory(IConfigChangeStore store, ResourceAccessGuard accessGuard) {
        this.store = store;
        this.accessGuard = accessGuard;
    }

    /** The bean, for the stores' shared REST mixin, which cannot inject. */
    public static ConfigChangeHistory current() {
        return CDI.current().select(ConfigChangeHistory.class).get();
    }

    /**
     * One page of a resource's changes, newest first.
     *
     * @param resourceUri
     *            the store's resource URI; rows of another resource type are left
     *            out, so a store answers only for its own resources
     * @param id
     *            the resource
     * @param index
     *            the page, from 0
     * @param limit
     *            rows a page, at most {@link PageBounds#maxLimit()}
     * @throws io.quarkus.security.ForbiddenException
     *             when the caller may not read the resource
     */
    public List<ConfigChangeView> read(String resourceUri, String id, Integer index, Integer limit) {
        PageBounds.require(index, limit);
        String type = RestUtilities.extractDescriptorType(resourceUri);
        AccessLevel level = accessGuard.requireAccess(id, AccessLevel.VIEW, type.substring(type.lastIndexOf('.') + 1));

        if (!accessGuard.seesEverything() && !accessGuard.isRecorded(id)) {
            // Rows outlive the descriptor of a purged resource, and with it the record of
            // whose it was. Answered like an unknown id, not on the legacy fallback.
            return List.of();
        }

        // The default stays within a ceiling set below it.
        int pageSize = limit == null || limit < 1 ? Math.min(DEFAULT_LIMIT, PageBounds.maxLimit()) : limit;
        long offset = (index == null ? 0L : index) * pageSize;
        if (offset > Integer.MAX_VALUE) {
            return List.of();
        }
        List<ConfigChange> rows = store.history(id, (int) offset, pageSize).stream().filter(row -> type.equals(row.resourceType())).toList();

        boolean details = level != null && level.includes(AccessLevel.EDIT);
        boolean admin = accessGuard.isAdmin();
        Map<String, String> labels = labels(rows);
        return rows.stream().map(row -> view(row, labels.get(row.actor()), details, admin)).toList();
    }

    private Map<String, String> labels(List<ConfigChange> rows) {
        Set<String> people = new LinkedHashSet<>();
        for (ConfigChange row : rows) {
            if (row.actor() != null && !NOT_A_PERSON.contains(row.actor())) {
                people.add(row.actor());
            }
        }
        return accessGuard.principalLabels(people);
    }

    private static ConfigChangeView view(ConfigChange row, String label, boolean details, boolean admin) {
        String synthetic = row.actor() != null && NOT_A_PERSON.contains(row.actor()) ? row.actor() : null;
        String shown = synthetic != null ? synthetic : label;
        // The directory's label is a display name or the principal, and either can be
        // an email address: only an administrator may learn one from here.
        if (!admin && DirectoryUser.emailForm(shown)) {
            shown = null;
        }
        String actor = admin ? row.actor() : null;
        if (!details) {
            return new ConfigChangeView(row.resourceVersion(), row.kind(), row.at(), row.origin(), shown, actor, null, null, null, null, null, null,
                    null, true, synthetic);
        }
        return new ConfigChangeView(row.resourceVersion(), row.kind(), row.at(), row.origin(), shown, actor, row.note(), row.client(), row.via(),
                row.changesetId(), row.basedOnVersion(), row.restoredFrom(), row.compatible(), false, synthetic);
    }
}
