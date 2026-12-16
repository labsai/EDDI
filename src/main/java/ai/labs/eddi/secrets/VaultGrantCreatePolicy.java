/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterPresence;
import ai.labs.eddi.engine.cluster.ClusterStartable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Whether a secret may be <em>created</em>, under {@code enforce}, with a grant
 * that leaves out a deployed agent already configured to use it — stored, with
 * a warning naming the agent — or must be refused (409) as it always was.
 * <p>
 * <b>Why the refusal is the default.</b> Such an agent was deployed while the
 * secret did not exist, so no deployment check has seen this grant. What keeps
 * the value from it is {@link SecretResolver}'s check at resolution (#1179) —
 * but only on a node that runs {@code eddi.vault.grant-enforcement=enforce}
 * with a version that checks grants at resolution. The vault is shared: a node
 * in {@code warn} or {@code off}, or one running an earlier EDDI version (a
 * node mid-upgrade, or the whole deployment after a rollback), resolves it for
 * that agent all the same. The refusal holds on every node, because it keeps
 * the secret out of the vault; the warning holds only where the resolver
 * enforces. So the warning is used only when every node is known to enforce.
 * <p>
 * <b>Two conditions, both needed.</b>
 * <ol>
 * <li>{@value #PROPERTY}{@code =true}: the operator's statement that every node
 * resolving secrets from this vault enforces grants at resolution, and that
 * nothing will be rolled back to a version that does not while secrets created
 * this way exist. Nothing at runtime can promise the second half — a rollback
 * is a future event, and a stopped node is invisible — so it can only be
 * asserted.</li>
 * <li>On a cluster ({@code eddi.messaging.type=nats}), every live member
 * advertises {@code enforce} in its presence record ({@value #PRESENCE_FIELD}).
 * This can only take the warning away, never grant it: a member in another
 * mode, one that does not advertise at all (an earlier version), or a member
 * list that cannot be read keeps the refusal.</li>
 * </ol>
 */
@ApplicationScoped
public class VaultGrantCreatePolicy implements ClusterStartable {

    /** The operator's assertion; see the class comment. */
    public static final String PROPERTY = "eddi.vault.all-nodes-enforce-grants";

    /** The field this node's grant-enforcement mode is advertised under. */
    static final String PRESENCE_FIELD = "vaultGrantEnforcement";

    private static final String ENFORCE = VaultGrantGate.Mode.ENFORCE.name().toLowerCase(Locale.ROOT);

    private final VaultGrantGate.Mode mode;
    private final boolean asserted;
    private final ClusterConfig clusterConfig;
    private final Instance<ClusterPresence> presence;

    @Inject
    public VaultGrantCreatePolicy(
            @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME) String grantEnforcement,
            @ConfigProperty(name = PROPERTY, defaultValue = "false") boolean asserted, ClusterConfig clusterConfig,
            Instance<ClusterPresence> presence) {
        this.mode = VaultGrantGate.Mode.parseStrict(grantEnforcement);
        this.asserted = asserted;
        this.clusterConfig = clusterConfig;
        this.presence = presence;
    }

    /**
     * Advertises this node's mode in its presence record, so the other members can
     * tell whether it enforces. Called only in cluster mode.
     */
    @Override
    public void startCluster() {
        String advertised = mode.name().toLowerCase(Locale.ROOT);
        presence.get().contribute(() -> Map.of(PRESENCE_FIELD, advertised));
    }

    /**
     * Why a create whose grant leaves out a deployed agent must be refused rather
     * than stored with a warning, or null when the warning is safe.
     *
     * @return a reason for the server log (it may name nodes), or null
     */
    public String whyCreatesMustRefuse() {
        if (!asserted) {
            return PROPERTY + " is not set to true";
        }
        if (clusterConfig == null || !clusterConfig.isNats()) {
            return null;
        }
        List<Map<String, Object>> members;
        try {
            members = presence.get().currentMembersStrict();
        } catch (RuntimeException e) {
            return "the cluster's members could not be read (" + e.getMessage() + ")";
        }
        if (members == null || members.isEmpty()) {
            return "no cluster member could be seen";
        }
        List<String> notEnforcing = new ArrayList<>();
        for (Map<String, Object> member : members) {
            if (!ENFORCE.equals(member.get(PRESENCE_FIELD))) {
                notEnforcing.add(member.get("node") + "=" + member.getOrDefault(PRESENCE_FIELD, "not advertised"));
            }
        }
        if (!notEnforcing.isEmpty()) {
            return "cluster member(s) " + String.join(", ", notEnforcing) + " do not advertise grant enforcement 'enforce' (another mode, "
                    + "or a version that does not check grants at resolution)";
        }
        return null;
    }
}
