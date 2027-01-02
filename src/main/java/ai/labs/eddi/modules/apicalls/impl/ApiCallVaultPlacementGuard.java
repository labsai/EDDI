/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.llm.impl.VaultReferencePlacementGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.CredentialPlacement;
import ai.labs.eddi.secrets.CredentialPlacement.DataUse;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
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

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * What {@link VaultDataPlacement} says about stored httpcalls and LLM
 * configurations, before one of their requests is sent.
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
 * configuration (current and deployed versions) whose calls are refused, so
 * that an upgrade shows them before a user's turn does.</li>
 * </ul>
 */
@ApplicationScoped
public class ApiCallVaultPlacementGuard {

    private static final Logger LOGGER = Logger.getLogger(ApiCallVaultPlacementGuard.class);

    /** The descriptor types, which are the hosts of the resource URIs as well. */
    private static final String API_CALLS_TYPE = "ai.labs.apicalls";
    private static final String LLM_TYPE = "ai.labs.llm";

    /** Pages of descriptors read before the inventory gives up. */
    private static final int MAX_PAGES = 10_000;

    /** Lines of the startup warning; the rest is only counted. */
    static final int MAX_LISTED = 100;

    /**
     * One reference that is sent as data.
     *
     * @param where
     *            the call or model in its configuration, as a message names it
     */
    record Placement(String where, DataUse use) {
    }

    private final VaultDataPlacement placement;
    private final ISecretProvider secretProvider;
    private final IDocumentDescriptorStore descriptorStore;
    private final IApiCallsStore apiCallsStore;
    private final ILlmStore llmStore;
    private final GlobalVariableResolver globalVariableResolver;
    private final DeployedConfigurations deployedConfigurations;

    @Inject
    public ApiCallVaultPlacementGuard(VaultDataPlacement placement, ISecretProvider secretProvider, IDocumentDescriptorStore descriptorStore,
            IApiCallsStore apiCallsStore, ILlmStore llmStore, GlobalVariableResolver globalVariableResolver,
            DeployedConfigurations deployedConfigurations) {
        this.placement = placement;
        this.secretProvider = secretProvider;
        this.descriptorStore = descriptorStore;
        this.apiCallsStore = apiCallsStore;
        this.llmStore = llmStore;
        this.globalVariableResolver = globalVariableResolver;
        this.deployedConfigurations = deployedConfigurations;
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
        List<String> problems = calls(configuration).stream()
                .flatMap(call -> certainUses(configuration.getTargetServerUrl(), call.getRequest()).stream().distinct().filter(this::refusedAtSave)
                        .map(use -> VaultDataPlacement.describe(use, "http call '" + call.getName() + "'")))
                .toList();
        if (problems.isEmpty()) {
            return;
        }
        String message = String.join(" ", problems);
        Map<String, Object> body = new LinkedHashMap<>(ErrorResponses.body(ErrorResponses.BAD_REQUEST, message));
        body.put("problems", problems);
        throw new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build());
    }

    private boolean refusedAtSave(DataUse use) {
        return SecretReference.DEFAULT_TENANT.equals(use.secret().tenantId()) && placement.isKnownUnsendable(use.secret());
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
            LOGGER.warnf("[SECURITY] Could not check the configurations for vault secrets sent as data: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Every httpcalls configuration, in its current version and in those deployed
     * agents run, with a reference that is refused, by resource URI. Variables are
     * expanded.
     */
    Map<String, Set<Placement>> scan() {
        Map<String, Set<Placement>> found = new LinkedHashMap<>();
        if (!collectStored(placed -> placement.isKnownUnsendable(placed.use().secret()), found)) {
            LOGGER.warn("[SECURITY] Not every httpcalls and LLM configuration could be read while looking for vault secrets sent as data "
                    + "(the debug log names them), so a list of them may be incomplete.");
        }
        return found;
    }

    /**
     * The stored calls that send one secret as data.
     *
     * @param calls
     *            one line per place, at most {@link #MAX_LISTED}
     * @param complete
     *            false when a configuration could not be read or the list was cut
     */
    public record PlacingCalls(List<String> calls, boolean complete) {
    }

    /**
     * Which stored calls (current and deployed versions, variables expanded) send
     * {@code secret} as data: for an edit of its grant after which they are
     * refused. Empty when the rule is {@code off}.
     */
    public PlacingCalls callsPlacing(SecretReference secret) {
        if (placement.mode() == Mode.OFF) {
            return new PlacingCalls(List.of(), true);
        }
        Map<String, Set<Placement>> found = new LinkedHashMap<>();
        boolean complete = collectStored(placed -> placed.use().secret().equals(secret), found);
        List<String> calls = new ArrayList<>();
        found.forEach((resource, placed) -> placed
                .forEach(place -> calls.add(resource + " " + place.where() + " in " + place.use().field())));
        return calls.size() > MAX_LISTED
                ? new PlacingCalls(List.copyOf(calls.subList(0, MAX_LISTED)), false)
                : new PlacingCalls(List.copyOf(calls), complete);
    }

    /** Whether every configuration was listed and read. */
    private boolean collectStored(Predicate<Placement> wanted, Map<String, Set<Placement>> sink) {
        Set<String> read = new HashSet<>();
        // An agent runs the version it pins, which need not be the current one.
        DeployedConfigurations.Found deployed = deployedConfigurations.find();
        boolean complete = deployed.complete();
        for (URI resource : deployed.resources()) {
            complete &= scanOne(resource, wanted, sink, read);
        }
        for (String type : List.of(API_CALLS_TYPE, LLM_TYPE)) {
            complete &= collectCurrent(type, wanted, sink, read);
        }
        return complete;
    }

    private boolean collectCurrent(String type, Predicate<Placement> wanted, Map<String, Set<Placement>> sink, Set<String> read) {
        boolean complete = true;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> descriptors;
            try {
                descriptors = descriptorStore.readDescriptors(type, "", page, IDescriptorStore.NO_LIMIT, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.debugf("Could not list the %s configurations: %s", type, sanitize(e.getMessage()));
                return false;
            }
            if (descriptors == null || descriptors.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                complete &= descriptor == null || scanOne(descriptor.getResource(), wanted, sink, read);
            }
        }
        return complete;
    }

    private boolean scanOne(URI uri, Predicate<Placement> wanted, Map<String, Set<Placement>> sink, Set<String> read) {
        if (uri == null) {
            return true;
        }
        String resource = uri.toString();
        try {
            IResourceStore.IResourceId id = RestUtilities.extractResourceId(uri);
            if (id == null || id.getId() == null || !read.add(id.getId() + "/" + id.getVersion())) {
                return true;
            }
            Set<Placement> found = new LinkedHashSet<>(LLM_TYPE.equals(uri.getHost())
                    ? placements(llmStore.read(id.getId(), id.getVersion()), this::expanded)
                    : placements(apiCallsStore.read(id.getId(), id.getVersion()), this::expanded));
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
        var text = new StringBuilder("[SECURITY] ").append(found.size()).append(" httpcalls or LLM configuration(s) send a vault secret that is "
                + "restricted to hosts as data, and the secret does not allow it (sendAsData). ");
        text.append(mode == Mode.ENFORCE
                ? "These requests are REFUSED (" + VaultDataPlacement.MODE_PROPERTY + "=enforce):"
                : "These requests are still sent (" + VaultDataPlacement.MODE_PROPERTY + "=warn) and would be refused under enforce:");
        int listed = 0;
        int total = 0;
        for (var entry : found.entrySet()) {
            for (Placement placement : entry.getValue()) {
                total++;
                if (listed < MAX_LISTED) {
                    listed++;
                    text.append("\n  - ").append(sanitize(entry.getKey())).append(" ").append(sanitize(placement.where())).append(": ")
                            .append(sanitize(placement.use().secret().tenantId() + "/" + placement.use().secret().keyName())).append(" in ")
                            .append(sanitize(placement.use().field()));
                }
            }
        }
        if (total > listed) {
            text.append("\n  … and ").append(total - listed).append(" more");
        }
        return text.append("\nWithout that permission, " + VaultDataPlacement.ALLOWED_PLACES + " Move the reference there, or allow it with PUT "
                + "/secretstore/secrets/{tenantId}/{keyName}/grant {\"allowedAgents\": [the secret's current list], \"sendAsData\": true}. Whoever "
                + "may write a configuration with that secret can then read it if an allowed host returns, stores or forwards what it is sent.")
                .toString();
    }

    // ─── Finding them ───

    private static List<ApiCall> calls(ApiCallsConfiguration configuration) {
        return configuration == null || configuration.getHttpCalls() == null
                ? List.of()
                : configuration.getHttpCalls().stream().filter(call -> call != null && call.getRequest() != null).toList();
    }

    /**
     * What the calls send as data, as far as it shows without rendering: variables
     * expanded, every expression taken for some value and every branch for one that
     * is rendered. For the inventories, which must not miss a call.
     */
    static List<Placement> placements(ApiCallsConfiguration configuration, UnaryOperator<String> expand) {
        List<Placement> found = new ArrayList<>();
        for (ApiCall call : calls(configuration)) {
            Request request = call.getRequest();
            List<DataUse> uses = new ArrayList<>();
            uses.addAll(CredentialPlacement.inBody(TemplatePlacement.rendered(TemplatePlacement.expanded(request.getBody(), expand))));
            uses.addAll(CredentialPlacement.inUrl(TemplatePlacement.rendered(TemplatePlacement
                    .expanded(ApiCallExecutor.targetDestination(configuration.getTargetServerUrl(), request.getPath()), expand))));
            entries(request.getHeaders())
                    .forEach((name, value) -> uses.addAll(TemplatePlacement.likelyHeader(name, value, expand, false)));
            entries(request.getQueryParams())
                    .forEach((name, value) -> uses.addAll(TemplatePlacement.likelyQueryParam(name, value, expand)));
            uses.stream().distinct().forEach(use -> found.add(new Placement("call '" + call.getName() + "'", use)));
        }
        return found;
    }

    /** The same for the custom headers and query parameters of each model. */
    static List<Placement> placements(LlmConfiguration configuration, UnaryOperator<String> expand) {
        List<Placement> found = new ArrayList<>();
        VaultReferencePlacementGuard.forEachModel(configuration, (path, type, parameters) -> TemplatePlacement.likelyInModel(parameters, expand)
                .stream().distinct().forEach(use -> found.add(new Placement(path, use))));
        return found;
    }

    /**
     * What a call sends as data whatever its variables and template data turn out
     * to be. For a save, which must not refuse a call that run time sends: where it
     * depends on a value, run time decides.
     */
    static List<DataUse> certainUses(String targetServerUrl, Request request) {
        List<DataUse> uses = new ArrayList<>();
        TemplateOutline body = TemplateOutline.of(request.getBody() == null ? "" : request.getBody());
        if (!body.sections()) {
            uses.addAll(CredentialPlacement.inBody(body.text()));
        }
        TemplateOutline url = TemplateOutline.of(ApiCallExecutor.targetDestination(targetServerUrl, request.getPath()));
        if (!url.sections()) {
            int query = url.text().indexOf('?');
            String path = query < 0 ? url.text() : url.text().substring(0, query);
            // A variable or an expression can bring the '?' that makes what follows it a
            // query.
            int variable = path.indexOf(VARIABLE);
            uses.addAll(CredentialPlacement.inUrl(url.mayAddQuery() ? "" : variable < 0 ? path : path.substring(0, variable)));
            if (query >= 0) {
                for (String pair : url.text().substring(query + 1).split("&")) {
                    if (!TemplatePlacement.dependsOnValue(pair)) {
                        uses.addAll(CredentialPlacement.inQueryPair(pair));
                    }
                }
            }
        }
        entries(request.getHeaders()).forEach((name, value) -> uses.addAll(TemplatePlacement.certainHeader(name, value, false)));
        entries(request.getQueryParams()).forEach((name, value) -> uses.addAll(TemplatePlacement.certainQueryParam(name, value)));
        return uses;
    }

    private static final String VARIABLE = "${vars:";

    /** Without the entries that have no name or no value. */
    private static Map<String, String> entries(Map<String, String> map) {
        Map<String, String> entries = new LinkedHashMap<>();
        if (map != null) {
            map.forEach((name, value) -> {
                if (name != null && value != null) {
                    entries.put(name, value);
                }
            });
        }
        return entries;
    }
}
