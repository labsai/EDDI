/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproverCheck;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.PeerBinding;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import ai.labs.eddi.secrets.SecretAccess;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.service.tool.ToolExecutor;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Discovers A2A (agent-to-agent) tools for the task's configured peer agents
 * (R2 step 2). Extracted from the inline block at the top of {@code
 * AgentOrchestrator#buildToolSetup} — unlike HTTP/MCP discovery this was never
 * a separate named method, just a five-line config-gated call into
 * {@link A2AToolProviderManager#discoverTools}, so there is nothing to keep as
 * a reflected delegator. {@code buildToolSetup} assembles this provider through
 * {@code ToolSourceRegistry} (R2 step 2's rewiring, since completed) in phase 2
 * alongside the other externally-discovered sources, so a remote A2A tool can
 * never displace a governed built-in of the same name.
 * <p>
 * <b>Files (egress).</b> A peer's skill tools gain an {@code attachments}
 * argument — names of the conversation's files — only when all of these hold on
 * this turn: the peer's {@code files.allow} is true, the effective
 * tool-approval config has an active gate
 * ({@link EgressGate#approvalConfigured}), the turn is not a group member's
 * (whose pauses no human sees), and the peer is not reached in the pre-0.2
 * dialect (which carries no files from here). Otherwise the schema is exactly
 * what it was, and a call that passes {@code attachments} anyway is refused,
 * never sent as text only.
 * <p>
 * Every call of such a tool that carries a file is gated by the
 * {@link MandatoryApprovalRule} from {@link #mandatoryApprovals}, reason code
 * {@value #REASON_FILE_EGRESS}, {@link ApproverRule#ANY_PERMITTED_APPROVER}:
 * {@code exempt} and auto-approval do not apply. Its executor then hands the
 * names to {@link EgressGate#clear}, the only source of file bytes for a peer.
 * <p>
 * A per-turn object: built for one turn, bound to that turn's memory, never
 * cached. {@link #mandatoryApprovals} answers for the tools {@link #contribute}
 * offered on the same instance.
 */
class A2AToolsProvider implements ToolSourceProvider {

    /** Reason code of the mandatory approval of a file-carrying call. */
    static final String REASON_FILE_EGRESS = "file-egress";

    static final String ATTACHMENTS_DESCRIPTION = "Names of files from this conversation to send along, exactly as they are listed "
            + "(whole files only). A call that sends files waits for a human approval before anything leaves.";

    static final String REFUSED_CHANGED = "the files this call names, or the request itself, changed since the approval was asked, or could not be "
            + "checked then, so nothing was sent; make the call again to ask for a new approval";

    static final String REFUSED_NO_FILES = "Error: this tool does not send files; call it again without 'attachments'.";

    private final A2AToolProviderManager a2aToolProviderManager;
    private final EgressGate egressGate;

    /**
     * Tool name → the peer it calls, for the tools offered with an
     * {@code attachments} argument this turn. Written by {@link #contribute}.
     */
    private final Map<String, PeerBinding> fileTools = new LinkedHashMap<>();

    A2AToolsProvider(A2AToolProviderManager a2aToolProviderManager) {
        this(a2aToolProviderManager, null);
    }

    /**
     * @param egressGate
     *            the egress rule; {@code null} means no tool takes files
     */
    A2AToolsProvider(A2AToolProviderManager a2aToolProviderManager, EgressGate egressGate) {
        this.a2aToolProviderManager = a2aToolProviderManager;
        this.egressGate = egressGate;
    }

    @Override
    public String source() {
        return "a2a";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        List<A2AAgentConfig> a2aAgents = ctx.task().getA2aAgents();
        if (a2aAgents == null || a2aAgents.isEmpty()) {
            return ToolContribution.empty();
        }
        var result = a2aToolProviderManager.discoverTools(a2aAgents, SecretAccess.agent(ctx.agentId()));
        boolean approvalConfigured = egressGate != null && (ctx.groupConversationId() == null || ctx.groupConversationId().isBlank())
                && egressGate.approvalConfigured(ctx.memory(), ctx.task().getToolApprovals());

        List<ToolSpecification> specs = new ArrayList<>();
        Map<String, ToolExecutor> executors = new HashMap<>();
        Map<String, ToolRequestResolver> resolvers = new HashMap<>(result.requestResolvers());
        for (ToolSpecification spec : result.toolSpecs()) {
            String name = spec.name();
            ToolExecutor executor = name != null ? result.executors().get(name) : null;
            PeerBinding peer = name != null ? result.peers().get(name) : null;
            if (executor == null) {
                specs.add(spec); // the registry skips a spec without an executor, as before
                continue;
            }
            if (approvalConfigured && eligible(peer)) {
                specs.add(withAttachments(spec));
                var pinning = new FilePinningResolver(resolvers.get(name), peer, ctx.memory());
                resolvers.put(name, pinning);
                executors.put(name, fileExecutor(executor, peer, ctx.memory(), ctx.task(), pinning));
                fileTools.put(name, peer);
            } else {
                specs.add(spec);
                executors.put(name, textOnly(executor));
            }
        }
        // Resolvers, so a gated A2A call is pinnable. Passing Map.of() here — which
        // is what this did — is what left an approver looking at a tool name with no
        // peer URL and no fingerprint to re-check against.
        return new ToolContribution(specs, executors, Map.of(), Map.of(), List.of(), Map.of(), resolvers);
    }

    /**
     * One rule for the file tools this instance offered: a call whose
     * {@code attachments} is non-empty — or unreadable — needs a human approval
     * from whoever the agent's HITL config lets approve, whatever its
     * {@code exempt} patterns say.
     */
    @Override
    public List<MandatoryApprovalRule> mandatoryApprovals(ToolAssemblyContext ctx) {
        if (fileTools.isEmpty()) {
            return List.of();
        }
        Map<String, PeerBinding> gated = Map.copyOf(fileTools);
        return List.of(request -> fileEgressApproval(gated, request));
    }

    static Optional<MandatoryApproval> fileEgressApproval(Map<String, PeerBinding> gated, ToolExecutionRequest request) {
        PeerBinding peer = request == null ? null : gated.get(request.name());
        if (peer == null || !A2AFileArguments.carriesFiles(request.arguments())) {
            return Optional.empty();
        }
        int count;
        try {
            count = A2AFileArguments.names(request.arguments()).size();
        } catch (IllegalArgumentException e) {
            count = -1;
        }
        String files = count < 0 ? "files" : count == 1 ? "1 file" : count + " files";
        return Optional.of(new MandatoryApproval(REASON_FILE_EGRESS, ApproverRule.ANY_PERMITTED_APPROVER,
                "Sends " + files + " of this conversation out of this deployment to the A2A agent at " + hostOf(peer) + "."));
    }

    /** Whether a peer can be offered files at all. */
    private static boolean eligible(PeerBinding peer) {
        return peer != null && peer.config() != null && peer.config().getFiles() != null && peer.config().getFiles().allowed()
                && peer.endpoint() != null && peer.endpoint().dialect() != A2AToolProviderManager.RemoteDialect.LEGACY;
    }

    /** The spec with the {@code attachments} argument added. */
    static ToolSpecification withAttachments(ToolSpecification spec) {
        JsonObjectSchema params = spec.parameters();
        var builder = JsonObjectSchema.builder();
        if (params != null) {
            builder.addProperties(params.properties());
            if (params.required() != null) {
                builder.required(params.required());
            }
        }
        builder.addProperty(A2AFileArguments.ATTACHMENTS,
                JsonArraySchema.builder().items(new JsonStringSchema()).description(ATTACHMENTS_DESCRIPTION).build());
        return ToolSpecification.builder().name(spec.name()).description(spec.description()).parameters(builder.build()).build();
    }

    /**
     * A tool that takes no files: a call carrying any is refused, so nothing is
     * sent that the caller believed would carry them.
     */
    private static ToolExecutor textOnly(ToolExecutor delegate) {
        return keepingGrantCheck(delegate, (request, memoryId, target) -> {
            List<String> names;
            try {
                names = A2AFileArguments.names(request.arguments());
            } catch (IllegalArgumentException e) {
                // Unreadable arguments may still name files: refuse rather than send the
                // message without them.
                return REFUSED_NO_FILES;
            }
            if (names.stream().anyMatch(n -> n != null && !n.isBlank())) {
                return REFUSED_NO_FILES;
            }
            return target.execute(request, memoryId);
        });
    }

    /** What a wrapper does around the call it delegates to {@code target}. */
    @FunctionalInterface
    private interface Wrapping {
        String run(ToolExecutionRequest request, Object memoryId, ToolExecutor target);
    }

    /**
     * Wraps {@code delegate} without hiding its credential check: a plain
     * {@link ToolExecutor} reads to {@link ToolLoopRunner} as one with no
     * credential, so the tool-result cache would answer before the grant, or a
     * caller-supplied credential, is looked at (#1179). The wrapper forwards the
     * check, the cacheability and the checked-binding call to the delegate it
     * wraps.
     */
    private static ToolExecutor keepingGrantCheck(ToolExecutor delegate, Wrapping wrapping) {
        return keepingGrantCheck(delegate, wrapping, false);
    }

    /**
     * @param fileCapable
     *            true for a wrapper that can send files: a request with files never
     *            reaches the delegate's checked call (it goes to
     *            {@code executeWithFiles}, which carries no expected binding), so
     *            the call must stay out of the result cache.
     */
    private static ToolExecutor keepingGrantCheck(ToolExecutor delegate, Wrapping wrapping, boolean fileCapable) {
        if (!(delegate instanceof GrantCheckedToolExecutor gated)) {
            return (request, memoryId) -> wrapping.run(request, memoryId, delegate);
        }
        return new GrantCheckedToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return wrapping.run(request, memoryId, delegate);
            }

            @Override
            public String requireGrant() {
                return gated.requireGrant();
            }

            @Override
            public boolean cacheable(String checkedBinding) {
                return !fileCapable && gated.cacheable(checkedBinding);
            }

            @Override
            public String executeChecked(ToolExecutionRequest request, Object memoryId, String checkedBinding) {
                return wrapping.run(request, memoryId, (r, m) -> gated.executeChecked(r, m, checkedBinding));
            }
        };
    }

    /**
     * Pins a call that carries files to the files themselves, not their names: a
     * file can be deleted and another uploaded under its name while the call waits
     * for its approval. The resume refuses a call whose names stand for other files
     * now, and the executor asks {@link #stillApproved} again once it holds the
     * bytes. A call without files is pinned as before.
     */
    private final class FilePinningResolver implements RemoteToolRequestResolvers.Envelope {

        private final ToolRequestResolver request;
        private final IConversationMemory memory;

        FilePinningResolver(ToolRequestResolver request, PeerBinding peer, IConversationMemory memory) {
            this.request = request != null ? request : RemoteToolRequestResolvers.forA2A(peer.endpoint().url(), false);
            this.memory = memory;
        }

        @Override
        public ResolvedRequest resolve(ToolExecutionRequest call) throws LifecycleException {
            ResolvedRequest resolved = request.resolve(call);
            if (resolved == null || !A2AFileArguments.carriesFiles(call.arguments())) {
                return resolved;
            }
            try {
                return pinned(resolved, egressGate.filesNamed(memory, A2AFileArguments.names(call.arguments())));
            } catch (IllegalArgumentException e) {
                return pinned(resolved, List.of("unreadable"));
            }
        }

        private static ResolvedRequest pinned(ResolvedRequest resolved, List<String> files) {
            List<String> fields = new ArrayList<>(List.of("a2a-files", String.valueOf(resolved.fingerprint())));
            fields.addAll(files);
            return new ResolvedRequest(resolved.method(), resolved.uri(), resolved.queryParams(), resolved.headers(), resolved.body(),
                    LibraryToolsProvider.fingerprint(fields.toArray(String[]::new)));
        }

        @Override
        public String refusalReason(ToolExecutionRequest call) {
            return A2AFileArguments.carriesFiles(call.arguments()) ? REFUSED_CHANGED : request.refusalReason(call);
        }

        /**
         * Whether the files in {@code loaded} are the ones the approver was asked
         * about. The names are looked up once more, and that one answer has to match
         * both the approval and the files whose bytes are held: a name that stood for
         * another file only while the bytes were read, or for none when the approval
         * was given, sends nothing. The approver cannot amend such a call: the approval
         * is mandatory, and amended arguments are refused before the pause is used up
         * ({@link MandatoryApproverCheck#refuseAmendments}).
         */
        boolean stillApproved(ToolExecutionRequest call, EgressGate.Outcome loaded) {
            ApprovedCallScope.ApprovedCall approved = ApprovedCallScope.approvedCall(memory.getConversationId());
            if (approved == null || approved.requestFingerprint() == null) {
                return false;
            }
            try {
                ResolvedRequest now = request.resolve(call.toBuilder().arguments(approved.approvedArguments()).build());
                List<String> files = egressGate.filesNamed(memory, A2AFileArguments.names(approved.approvedArguments()));
                return now != null && approved.requestFingerprint().equals(pinned(now, files).fingerprint())
                        && EgressGate.holdsExactly(loaded, files);
            } catch (LifecycleException | RuntimeException e) {
                return false;
            }
        }
    }

    /**
     * A file tool's executor: without files, the plain call; with files, the names
     * go to {@link EgressGate#clear} and only what it clears, and the approval
     * covers, is sent.
     */
    private ToolExecutor fileExecutor(ToolExecutor delegate, PeerBinding peer, IConversationMemory memory, LlmConfiguration.Task task,
                                      FilePinningResolver pinning) {
        return keepingGrantCheck(delegate, (request, memoryId, target) -> {
            List<String> names;
            String message;
            try {
                names = A2AFileArguments.names(request.arguments());
                message = A2AFileArguments.message(request.arguments());
            } catch (IllegalArgumentException e) {
                return "Error: " + e.getMessage() + "; nothing was sent.";
            }
            if (names.stream().allMatch(n -> n == null || n.isBlank())) {
                return target.execute(request, memoryId);
            }
            EgressGate.Outcome outcome = egressGate.clear(memory, task.getToolApprovals(), names,
                    a2aToolProviderManager.filePolicy(peer.config()));
            if (!outcome.cleared()) {
                return "Error: no files were sent and the message was not delivered — " + outcome.refusalText();
            }
            // After the bytes were read, and against the very files they came from.
            if (!pinning.stillApproved(request, outcome)) {
                return "Error: " + REFUSED_CHANGED + ".";
            }
            A2AToolProviderManager.FileCallResult result = a2aToolProviderManager.executeWithFiles(peer, message, outcome.files());
            if (result.sent()) {
                egressGate.recordSent(memory, outcome, "a2a", destinationOf(peer));
                a2aToolProviderManager.countOutboundFiles(outcome.files().size());
            }
            return result.sent() ? ToolExecutionService.answerOfRemote(result.text()) : result.text();
        }, true);
    }

    /** The peer's configured URL without query or fragment, for the ledger. */
    static String destinationOf(PeerBinding peer) {
        String url = peer.endpoint() != null ? peer.endpoint().url() : peer.config().getUrl();
        try {
            URI uri = URI.create(url);
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString();
        } catch (Exception e) {
            return "(unparseable URL)";
        }
    }

    /** The host the designer configured for the peer, for the approver. */
    static String hostOf(PeerBinding peer) {
        String url = peer.config() != null && peer.config().getUrl() != null ? peer.config().getUrl() : peer.endpoint().url();
        try {
            String host = URI.create(url).getHost();
            return host != null ? host : "(unknown host)";
        } catch (IllegalArgumentException e) {
            return "(unknown host)";
        }
    }
}
