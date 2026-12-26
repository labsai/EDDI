/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Who a knowledge base answers: every user of an agent that binds it
 * ({@link #AGENT_USERS}, the default), or only the person who created it
 * ({@link #OWNER}).
 *
 * <p>
 * A source that reads somebody's own account copies files only that person may
 * open, so it is accepted in an {@code OWNER} knowledge base only. The audience
 * is fixed when the knowledge base is created: changed later, the chunks
 * already stored would change readers with it.
 *
 * <p>
 * Everything here reads an unknown audience as {@code OWNER}: a value this
 * version does not know must not open a knowledge base to more people.
 */
public final class KnowledgeBaseAudience {

    public static final String AGENT_USERS = "AGENT_USERS";
    public static final String OWNER = "OWNER";

    /**
     * What the owner of a knowledge base is prefixed with while it is being erased.
     * No principal carries it ({@code ReservedPrincipals}), so it is nobody's.
     */
    public static final String BEING_ERASED_PREFIX = "erasure-pending:";

    /**
     * References that only an administrator or a connection's owner can repoint.
     */
    private static final Pattern CREDENTIAL_REFERENCE = Pattern
            .compile("\\$\\{\\s*(?:vault|eddivault|connection)\\s*:[^}$]*}");

    private KnowledgeBaseAudience() {
    }

    /** Whether only its owner may read, change or run this knowledge base. */
    public static boolean isOwnerOnly(RagConfiguration config) {
        return config != null && !AGENT_USERS.equals(of(config));
    }

    /** The audience, with an absent one read as the default. */
    public static String of(RagConfiguration config) {
        String audience = config == null ? null : config.getAudience();
        return audience == null ? AGENT_USERS : audience;
    }

    /** Whether {@code principal} is the recorded owner; false when none is. */
    public static boolean isOwnedBy(RagConfiguration config, String principal) {
        return config != null && principal != null && !principal.isBlank() && principal.equals(config.getOwner());
    }

    /** The owner recorded while {@code userId}'s knowledge base is being erased. */
    public static String beingErased(String userId) {
        return BEING_ERASED_PREFIX + userId;
    }

    /** Whether an erasure of {@code userId} began here and has not finished. */
    public static boolean isBeingErasedFor(RagConfiguration config, String userId) {
        return config != null && userId != null && !userId.isBlank() && beingErased(userId).equals(config.getOwner());
    }

    /** Whether an erasure of its owner began here and has not finished. */
    public static boolean isBeingErased(RagConfiguration config) {
        return isOwnerOnly(config) && config.getOwner() != null && config.getOwner().startsWith(BEING_ERASED_PREFIX);
    }

    /**
     * The person an {@link #OWNER} knowledge base belongs to, also while their
     * erasure is under way; {@code null} when it names nobody.
     */
    public static String personOf(RagConfiguration config) {
        if (!isOwnerOnly(config) || config.getOwner() == null || config.getOwner().isBlank()) {
            return null;
        }
        String owner = config.getOwner();
        return owner.startsWith(BEING_ERASED_PREFIX) ? owner.substring(BEING_ERASED_PREFIX.length()) : owner;
    }

    /**
     * Whether nobody can own this {@link #OWNER} knowledge base any more: its owner
     * was erased (or is being erased), or it was copied without a signed-in user.
     * It is never used again.
     */
    public static boolean isOrphaned(RagConfiguration config) {
        return isOwnerOnly(config)
                && (config.getOwner() == null || config.getOwner().isBlank() || config.getOwner().startsWith(BEING_ERASED_PREFIX));
    }

    /** Whether a source reads the knowledge base owner's own account. */
    public static boolean readsPersonalAccount(IngestionSource source) {
        return source != null && IngestionSource.TYPE_MICROSOFT_365_FILES.equals(source.typeOrDefault())
                && source.getMicrosoft365Files() != null && source.getMicrosoft365Files().readsOwnDrive();
    }

    /** Whether any source reads the knowledge base owner's own account. */
    public static boolean hasPersonalSource(RagConfiguration config) {
        return config != null && config.getSources() != null
                && config.getSources().stream().anyMatch(KnowledgeBaseAudience::readsPersonalAccount);
    }

    /**
     * Why this combination of audience, sources and storage is not allowed, or null
     * when it is.
     */
    public static String ineligibility(RagConfiguration config) {
        if (config == null) {
            return null;
        }
        String audience = of(config);
        if (!AGENT_USERS.equals(audience) && !OWNER.equals(audience)) {
            return "Unsupported audience '" + audience + "' (supported: " + AGENT_USERS + ", " + OWNER + ")";
        }
        if (AGENT_USERS.equals(audience)) {
            return hasPersonalSource(config)
                    ? "microsoft365Files.drive 'me' reads one person's own OneDrive, and this knowledge base answers every user of its "
                            + "agents. Create a knowledge base with audience '" + OWNER + "' for it"
                    : null;
        }
        if (Boolean.TRUE.equals(config.getDocumentIndex())) {
            return "A document index cannot have audience '" + OWNER + "'";
        }
        if (KnowledgeBaseStorage.NAMESPACE_NAME.equals(config.getStoreNamespace())) {
            return "A knowledge base with audience '" + OWNER + "' is stored under its own id; storeNamespace '"
                    + KnowledgeBaseStorage.NAMESPACE_NAME + "' is not supported";
        }
        if (KnowledgeBaseStorage.explicitPhysicalName(config) != null) {
            return "A knowledge base with audience '" + OWNER + "' shares its storage with no other: leave out storeParameters."
                    + KnowledgeBaseStorage.physicalNameParameter(config.getStoreType());
        }
        String variable = variableIn("embeddingParameters", config.getEmbeddingParameters());
        if (variable == null) {
            variable = variableIn("storeParameters", config.getStoreParameters());
        }
        MultimodalSettings multimodal = config.getMultimodal();
        if (variable == null && multimodal != null && multimodal.getCompanionText() != null) {
            // Every image is sent to this model.
            variable = variableIn("multimodal.companionText.parameters", multimodal.getCompanionText().getParameters());
        }
        return variable == null
                ? null
                : variable + " of a knowledge base with audience '" + OWNER + "' must be written out (or be a ${vault:...} reference): "
                        + "any editor can change a ${vars:...} variable, which would send the owner's documents to another server";
    }

    private static String variableIn(String map, Map<String, String> parameters) {
        if (parameters == null) {
            return null;
        }
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (parameter.getValue() != null && CREDENTIAL_REFERENCE.matcher(parameter.getValue()).replaceAll("").contains("${")) {
                return map + "." + parameter.getKey();
            }
        }
        return null;
    }
}
