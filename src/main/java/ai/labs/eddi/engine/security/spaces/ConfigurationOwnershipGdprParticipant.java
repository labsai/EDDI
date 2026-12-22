/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pseudonymises an erased person on the descriptors of the configurations they
 * own, shared or were shared — current and historic versions, soft-deleted ones
 * included, on either store.
 * <p>
 * A configuration outlives its author, and its descriptor named them in plain
 * text: {@code ownerId}, a personal {@code spaceId} of {@code user:<id>}, the
 * {@code accessIndex} tokens derived from both, and the grants they gave or
 * were given. The change log already names the same person by the keyed
 * pseudonym ({@code configChanges}), which the descriptor undid. Erasure
 * therefore puts the same pseudonym wherever the descriptor named the person
 * and rebuilds the access index from the result, so the two agree and nothing
 * names them.
 * <p>
 * The configuration itself is kept, and so is every other person's access:
 * administrators still read, edit and deploy it (the role admits everything), a
 * team space's members still see a team resource, a published or internal one
 * stays so. Only the erased person's own access ends — no principal is called
 * by the pseudonym. Rows are rewritten in place with no new version and no
 * change-log entry: an erasure is not an edit of the configuration.
 */
@ApplicationScoped
public class ConfigurationOwnershipGdprParticipant implements IGdprParticipant {

    static final String FIELD_OWNER_ID = "ownerId";
    static final String FIELD_SPACE_ID = "spaceId";
    static final String FIELD_GRANT_SUBJECT = "grants.subject";
    static final String FIELD_GRANTED_BY = "grants.grantedBy";

    private final IDocumentDescriptorStore descriptorStore;
    private final GdprPseudonymizer pseudonymizer;

    @Inject
    public ConfigurationOwnershipGdprParticipant(IDocumentDescriptorStore descriptorStore, GdprPseudonymizer pseudonymizer) {
        this.descriptorStore = descriptorStore;
        this.pseudonymizer = pseudonymizer;
    }

    @Override
    public String name() {
        return "configurationOwnership";
    }

    @Override
    public long erase(String userId) throws Exception {
        if (isNoPerson(userId)) {
            return 0;
        }
        String principal = userId.trim();
        String pseudonym = pseudonymizer.pseudonymFor(principal);
        String subject = Subjects.user(principal);
        Map<String, List<String>> matches = new LinkedHashMap<>();
        matches.put(FIELD_OWNER_ID, List.of(principal));
        matches.put(FIELD_SPACE_ID, List.of(subject));
        matches.put(FIELD_GRANT_SUBJECT, List.of(subject));
        matches.put(FIELD_GRANTED_BY, List.of(principal));
        return descriptorStore.rewriteMatching(matches, descriptor -> pseudonymize(descriptor, principal, pseudonym));
    }

    /**
     * The descriptor with every mention of {@code principal} replaced by
     * {@code pseudonym} and its access index rebuilt, or {@code null} when it names
     * nobody to replace.
     */
    static DocumentDescriptor pseudonymize(DocumentDescriptor descriptor, String principal, String pseudonym) {
        if (descriptor == null) {
            return null;
        }
        String subject = Subjects.user(principal);
        String pseudonymSubject = Subjects.user(pseudonym);
        boolean changed = false;
        if (principal.equals(descriptor.getOwnerId())) {
            descriptor.setOwnerId(pseudonym);
            changed = true;
        }
        if (subject.equals(descriptor.getSpaceId())) {
            descriptor.setSpaceId(pseudonymSubject);
            changed = true;
        }
        if (descriptor.getGrants() != null) {
            List<ResourceGrant> grants = new ArrayList<>(descriptor.getGrants().size());
            for (ResourceGrant grant : descriptor.getGrants()) {
                if (grant == null) {
                    grants.add(null);
                    continue;
                }
                String grantSubject = subject.equals(grant.getSubject()) ? pseudonymSubject : grant.getSubject();
                String grantedBy = principal.equals(grant.getGrantedBy()) ? pseudonym : grant.getGrantedBy();
                if (!Objects.equals(grantSubject, grant.getSubject()) || !Objects.equals(grantedBy, grant.getGrantedBy())) {
                    grant = new ResourceGrant(grantSubject, grant.getLevel(), grantedBy, grant.getGrantedOn());
                    changed = true;
                }
                grants.add(grant);
            }
            descriptor.setGrants(grants);
        }
        if (!changed) {
            return null;
        }
        descriptor.setAccessIndex(DescriptorAccess.buildIndex(descriptor));
        return descriptor;
    }

    /**
     * Nothing to export: the descriptors name the person by id only, and the
     * configurations they describe are the deployment's, not personal data. What
     * the person changed is exported by {@code configChanges}.
     */
    @Override
    public Object export(String userId) {
        return null;
    }

    /**
     * {@code system} and {@code anonymous} name no person, as in the change log.
     */
    private static boolean isNoPerson(String userId) {
        return userId == null || userId.isBlank() || ChangeContext.SYSTEM_ACTOR.equals(userId.trim())
                || ChangeContext.ANONYMOUS_ACTOR.equals(userId.trim());
    }
}
