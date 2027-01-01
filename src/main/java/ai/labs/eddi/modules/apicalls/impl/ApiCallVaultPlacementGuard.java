/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * What {@link VaultDataPlacement} says about stored httpcalls configurations,
 * before one of their calls runs.
 * <p>
 * The check in {@link ApiCallExecutor} is the one that holds: it also sees what
 * a {@code ${vars:…}} expands to. This class tells the people concerned
 * earlier:
 * <ul>
 * <li>the <b>editor</b>, when saving: a reference written literally into a body
 * or a path, to a secret that may not be sent there, is a 400 naming each
 * field. Applied by the REST store on create, update, patch and duplicate, and
 * by the import and upgrade paths, which create documents directly;</li>
 * <li>the <b>operator</b>, at startup: one WARN naming every stored
 * configuration (current versions) whose calls are refused, so that an upgrade
 * shows them before a user's turn does.</li>
 * </ul>
 */
@ApplicationScoped
public class ApiCallVaultPlacementGuard {

    private static final Logger LOGGER = Logger.getLogger(ApiCallVaultPlacementGuard.class);

    private static final String DESCRIPTOR_TYPE = "ai.labs.apicalls";

    /** Pages of descriptors read before the inventory gives up. */
    private static final int MAX_PAGES = 10_000;

    /** Lines of the startup warning; the rest is only counted. */
    static final int MAX_LISTED = 100;

    /** One reference in a field where a secret is sent as data. */
    record Placement(String callName, String field, SecretReference secret) {
    }

    private final VaultDataPlacement placement;
    private final ISecretProvider secretProvider;
    private final IDocumentDescriptorStore descriptorStore;
    private final IApiCallsStore apiCallsStore;
    private final GlobalVariableResolver globalVariableResolver;

    @Inject
    public ApiCallVaultPlacementGuard(VaultDataPlacement placement, ISecretProvider secretProvider, IDocumentDescriptorStore descriptorStore,
            IApiCallsStore apiCallsStore, GlobalVariableResolver globalVariableResolver) {
        this.placement = placement;
        this.secretProvider = secretProvider;
        this.descriptorStore = descriptorStore;
        this.apiCallsStore = apiCallsStore;
        this.globalVariableResolver = globalVariableResolver;
    }

    // ─── Saving ───

    /**
     * @throws BadRequestException
     *             under {@code enforce}, with a JSON body naming every reference in
     *             an {@link ApiCallsConfiguration} that may not be where it is; any
     *             other document is not checked. A reference into another tenant
     *             than the default one is left to the check at run time: answering
     *             it here would tell any editor which secrets another space holds
     */
    public void requireNone(Object document) {
        if (!(document instanceof ApiCallsConfiguration configuration) || placement.mode() != Mode.ENFORCE) {
            return;
        }
        List<String> problems = placements(configuration, UnaryOperator.identity()).stream().distinct()
                .filter(found -> SecretReference.DEFAULT_TENANT.equals(found.secret().tenantId()))
                .filter(found -> placement.isKnownUnsendable(found.secret()))
                .map(found -> VaultDataPlacement.describe(found.secret(), found.field(), "http call '" + found.callName() + "'")).toList();
        if (problems.isEmpty()) {
            return;
        }
        String message = String.join(" ", problems);
        Map<String, Object> body = new LinkedHashMap<>(ErrorResponses.body(ErrorResponses.BAD_REQUEST, message));
        body.put("problems", problems);
        throw new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build());
    }

    // ─── Startup ───

    /**
     * Default observer priority, which runs after the vault settled whether it is
     * available.
     */
    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:ApiCallVaultPlacementGuard.onStartup", this::startInventory);
    }

    private void startInventory() {
        // Read before anything else: a mode that cannot be parsed fails the start,
        // whether or not the vault is enabled.
        if (placement.mode() != Mode.OFF && secretProvider.isAvailable()) {
            Thread.ofVirtual().name("vault-data-placement-check").start(OrgPropagation.wrap(this::scanAndWarn));
        }
    }

    /** Scans and logs the one WARN; never throws. */
    void scanAndWarn() {
        try {
            Map<String, Set<Placement>> found = scan();
            if (!found.isEmpty()) {
                LOGGER.warn(warning(found, placement.mode()));
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("[SECURITY] Could not check the httpcalls for vault secrets in a request body or path: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * The current version of every httpcalls configuration with a reference that is
     * refused, by resource URI. Variables are expanded.
     */
    Map<String, Set<Placement>> scan() {
        Map<String, Set<Placement>> found = new LinkedHashMap<>();
        if (!collectStored(placed -> placement.isKnownUnsendable(placed.secret()), found)) {
            LOGGER.warn("[SECURITY] Not every httpcalls configuration could be read while looking for vault secrets in a request body or path "
                    + "(the debug log names them), so a list of them may be incomplete.");
        }
        return found;
    }

    /**
     * The stored calls that put one secret in a body or a path.
     *
     * @param calls
     *            one line per place, at most {@link #MAX_LISTED}
     * @param complete
     *            false when a configuration could not be read or the list was cut
     */
    public record PlacingCalls(List<String> calls, boolean complete) {
    }

    /**
     * Which stored calls (current versions, variables expanded) put {@code secret}
     * in a body or a path: for an edit of its grant after which they are refused.
     * Empty when the rule is {@code off}.
     */
    public PlacingCalls callsPlacing(SecretReference secret) {
        if (placement.mode() == Mode.OFF) {
            return new PlacingCalls(List.of(), true);
        }
        Map<String, Set<Placement>> found = new LinkedHashMap<>();
        boolean complete = collectStored(placed -> placed.secret().equals(secret), found);
        List<String> calls = new ArrayList<>();
        found.forEach((resource, placed) -> placed
                .forEach(place -> calls.add(resource + " call '" + place.callName() + "' in " + place.field())));
        return calls.size() > MAX_LISTED
                ? new PlacingCalls(List.copyOf(calls.subList(0, MAX_LISTED)), false)
                : new PlacingCalls(List.copyOf(calls), complete);
    }

    /** Whether every configuration was listed and read. */
    private boolean collectStored(Predicate<Placement> wanted, Map<String, Set<Placement>> sink) {
        boolean complete = true;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> descriptors;
            try {
                descriptors = descriptorStore.readDescriptors(DESCRIPTOR_TYPE, "", page, IDescriptorStore.NO_LIMIT, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.debugf("Could not list the httpcalls configurations: %s", sanitize(e.getMessage()));
                return false;
            }
            if (descriptors == null || descriptors.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                complete &= scanOne(descriptor, wanted, sink);
            }
        }
        return complete;
    }

    private boolean scanOne(DocumentDescriptor descriptor, Predicate<Placement> wanted, Map<String, Set<Placement>> sink) {
        if (descriptor == null || descriptor.getResource() == null) {
            return true;
        }
        String resource = descriptor.getResource().toString();
        try {
            IResourceStore.IResourceId id = RestUtilities.extractResourceId(descriptor.getResource());
            if (id == null || id.getId() == null) {
                return true;
            }
            Set<Placement> found = new LinkedHashSet<>(placements(apiCallsStore.read(id.getId(), id.getVersion()), this::expanded));
            found.removeIf(wanted.negate());
            if (!found.isEmpty()) {
                sink.put(resource, found);
            }
            return true;
        } catch (Exception e) {
            LOGGER.debugf("Could not read %s while checking vault references: %s", sanitize(resource), sanitize(e.getMessage()));
            return false;
        }
    }

    private String expanded(String value) {
        try {
            return GlobalVariableResolver.expandFully(globalVariableResolver, value);
        } catch (RuntimeException e) {
            return value; // A variable the call itself is refused for.
        }
    }

    static String warning(Map<String, Set<Placement>> found, Mode mode) {
        var text = new StringBuilder("[SECURITY] ").append(found.size()).append(" httpcalls configuration(s) put a vault secret that is "
                + "restricted to hosts in a request body or URL path, and the secret does not allow it (sendAsData). ");
        text.append(mode == Mode.ENFORCE
                ? "These calls are REFUSED (" + VaultDataPlacement.MODE_PROPERTY + "=enforce):"
                : "These calls are still sent (" + VaultDataPlacement.MODE_PROPERTY + "=warn) and would be refused under enforce:");
        int listed = 0;
        int total = 0;
        for (var entry : found.entrySet()) {
            for (Placement placement : entry.getValue()) {
                total++;
                if (listed < MAX_LISTED) {
                    listed++;
                    text.append("\n  - ").append(sanitize(entry.getKey())).append(" call '").append(sanitize(placement.callName())).append("': ")
                            .append(sanitize(placement.secret().tenantId() + "/" + placement.secret().keyName())).append(" in ")
                            .append(placement.field());
                }
            }
        }
        if (total > listed) {
            text.append("\n  … and ").append(total - listed).append(" more");
        }
        return text.append("\nMove the reference to a header, or allow the secret to be sent this way with PUT "
                + "/secretstore/secrets/{tenantId}/{keyName}/grant {\"allowedAgents\": [the secret's current list], \"sendAsData\": true}. Whoever "
                + "may write an httpcall with that secret can then read it if an allowed host returns what it is sent.").toString();
    }

    // ─── Finding them ───

    static List<Placement> placements(ApiCallsConfiguration configuration, UnaryOperator<String> expand) {
        List<Placement> found = new ArrayList<>();
        if (configuration == null || configuration.getHttpCalls() == null) {
            return found;
        }
        for (ApiCall call : configuration.getHttpCalls()) {
            if (call == null || call.getRequest() == null) {
                continue;
            }
            String url = expand.apply(ApiCallExecutor.targetDestination(configuration.getTargetServerUrl(), call.getRequest().getPath()));
            if (url != null) {
                collect(url, VaultDataPlacement.pathLength(url), call, VaultDataPlacement.PATH_FIELD, found);
            }
            String body = expand.apply(call.getRequest().getBody());
            if (body != null) {
                collect(body, body.length(), call, VaultDataPlacement.BODY_FIELD, found);
            }
        }
        return found;
    }

    private static void collect(String value, int length, ApiCall call, String field, List<Placement> sink) {
        for (ReferenceScanner.Match match : SecretReference.scanner().findAll(value)) {
            if (match.start() < length) {
                sink.add(new Placement(call.getName(), field, SecretReference.of(match)));
            }
        }
    }
}
