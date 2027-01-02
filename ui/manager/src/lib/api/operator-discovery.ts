import { api } from "@eddi/app-kit/lib/api-client";
import {
  getAgent,
  getAgentCurrentVersion,
  getAgentDescriptors,
  getDeploymentStatus,
  parseResourceUri,
  undeployAgent,
  deleteAgent,
  type Agent,
  type DeploymentFailure,
  type DeploymentStatus,
} from "@eddi/app-kit/lib/api/agents";
import { getDescriptor } from "@eddi/app-kit/lib/api/descriptors";
import { hasOperatorMarker, markOperatorDescriptor, OPERATOR_MARKER_SINCE_REVISION } from "./operator-marker";
import { getWorkflow } from "@eddi/app-kit/lib/api/workflows";
import {
  fetchPlatformSelfUrl,
  gateLooksInstalled,
  normalizeBaseUrl,
  reportOperatorGateStatus,
  verifyGateInstalled,
  writeOperatorConfig,
  type OperatorAuthMode,
  type OperatorConfig,
} from "./operator";
import { extractVaultKeyName } from "@/lib/operator/vault-ref";
import type { OperatorScope } from "@/lib/operator/tool-scopes";

/* ─── Discovery ─── */

/** The listing filter. Case-sensitive substring of name OR description on the backend. */
const DISCOVERY_FILTER = "perator";
/** How many descriptors the one listing reads. */
const DISCOVERY_LIMIT = 100;
/** How many marker-less candidates get their configuration read — the expensive half. */
const HEURISTIC_READ_LIMIT = 10;

/** An operator agent on this deployment that the operator config does not point at. */
export interface DiscoveredOperator {
  agentId: string;
  version: number;
  name: string;
  /** `marker`: the descriptor says so. `heuristic`: an approval gate plus tools aimed at this instance. */
  recognisedBy: "marker" | "heuristic";
  status: DeploymentStatus["status"];
  failure?: DeploymentFailure;
  /** Who last saved it — see {@link readSavedBy}. */
  savedBy: OperatorSavedBy;
}

/**
 * Whether the version on the list was saved by somebody the server lets author
 * operators (`eddi.caller-identity.author-roles`, `eddi-admin` unless widened).
 *
 * The marker cannot answer that: it is text in a descriptor every editor may
 * write. This comes from a mark the server sets on each write and no body can.
 */
export type OperatorSavedBy = "administrator" | "not-administrator" | "unknown";

/**
 * The agent's own mark and that of every workflow it runs: an administrator may
 * have saved an agent around a workflow an editor wrote. `unknown` covers a
 * version from before the server kept the mark (6.8) and one that could not be
 * read. With authorization off the server marks every version `false`, so the
 * caller must not read anything into the answer there.
 */
async function readSavedBy(agent: Agent): Promise<OperatorSavedBy> {
  if (agent.callerTokenAuthor === false) return "not-administrator";
  let unknown = agent.callerTokenAuthor !== true;
  for (const uri of agent.workflows ?? []) {
    try {
      const { id, version } = parseResourceUri(uri);
      const mark = (await getWorkflow(id, version)).callerTokenAuthor;
      if (mark === false) return "not-administrator";
      if (mark !== true) unknown = true;
    } catch {
      unknown = true;
    }
  }
  return unknown ? "unknown" : "administrator";
}

/**
 * Operator agents the Manager did not register — set up through the setup API
 * or MCP, imported, kept by an activation whose grant was refused, or simply
 * orphaned when the `platform.operator` variable was deleted. The operator
 * screen used to decide "is there an operator" from that variable alone, so
 * every one of them was invisible and unmanageable.
 *
 * The recognition rule, cheapest first:
 * 1. ONE descriptor listing, `filter=perator` — name or description.
 * 2. A descriptor whose description carries `OPERATOR_DESCRIPTOR_MARKER`
 *    is an operator. Every operator provisioned from this Manager on carries it.
 * 3. Otherwise only a name containing "operator" makes it a candidate, and only
 *    then is its configuration read: it counts when its stored approval gate
 *    passes `gateLooksInstalled` AND one of its HTTP-call toolsets targets this
 *    instance. That is what an older operator (pre-marker) looks like, and what
 *    no ordinary agent that happens to be called "operator" does.
 *
 * The agent the config points at is excluded — it is the registered one. Each
 * agent found is then read once more, with its workflows, for who saved it.
 */
export async function findUnregisteredOperators(
  config: OperatorConfig | null | undefined,
): Promise<DiscoveredOperator[]> {
  const descriptors = await getAgentDescriptors(DISCOVERY_LIMIT, 0, DISCOVERY_FILTER);
  const environment = config?.environment ?? "production";
  const seen = new Set<string>();
  const found: Omit<DiscoveredOperator, "status" | "failure" | "savedBy">[] = [];
  let heuristicReads = 0;
  let selfUrls: Set<string> | null = null;

  for (const descriptor of descriptors) {
    const { id, version } = parseResourceUri(descriptor.resource);
    if (!id || seen.has(id) || id === config?.agentId) continue;
    seen.add(id);
    if (hasOperatorMarker(descriptor.description)) {
      found.push({ agentId: id, version, name: descriptor.name, recognisedBy: "marker" });
      continue;
    }
    if (!/operator/i.test(descriptor.name ?? "") || heuristicReads >= HEURISTIC_READ_LIMIT) continue;
    heuristicReads += 1;
    try {
      const agent = await getAgent(id, version);
      if (!gateLooksInstalled(agent).ok) continue;
      selfUrls ??= await selfAddresses(config);
      if (await targetsThisInstance(agent, selfUrls)) {
        found.push({ agentId: id, version, name: descriptor.name, recognisedBy: "heuristic" });
      }
    } catch {
      // Unreadable: not provably an operator, so not listed.
    }
  }

  return Promise.all(
    found.map(async (candidate) => {
      const savedBy = await getAgent(candidate.agentId, candidate.version)
        .then(readSavedBy)
        .catch(() => "unknown" as const);
      try {
        const status = await getDeploymentStatus(environment, candidate.agentId, candidate.version, { detailed: true });
        return { ...candidate, savedBy, status: status.status, failure: status.failure };
      } catch {
        return { ...candidate, savedBy, status: "NOT_FOUND" as const };
      }
    }),
  );
}

/**
 * Whether the agent `platform.operator` names is an operator set up before the
 * Manager stamped the marker (EDDI 6.5 and earlier), so that it can be upgraded.
 *
 * The same recognition the listing above applies to a marker-less candidate, at
 * the agent's CURRENT version, with two differences. The recorded revision must
 * predate the marker: a later operator without it is not one this Manager set up.
 * And the tools must target an address the platform or this page reports, never
 * the config's own `apiBaseUrl`: that value sits in the variable whose agent id
 * is being checked, so it cannot vouch for it. An operator pointed at some other
 * address by hand is therefore not recognised, and is replaced with Reconfigure.
 */
export async function isPreMarkerOperator(
  config: Pick<OperatorConfig, "agentId" | "provisionedRevision">,
): Promise<boolean> {
  const { agentId } = config;
  if (!agentId || (config.provisionedRevision ?? 0) >= OPERATOR_MARKER_SINCE_REVISION) return false;
  const version = await getAgentCurrentVersion(agentId);
  if (version == null) return false;
  const descriptor = await getDescriptor(agentId, version);
  if (!/operator/i.test(descriptor.name ?? "")) return false;
  const agent = await getAgent(agentId, version);
  if (!gateLooksInstalled(agent).ok) return false;
  return targetsThisInstance(agent, await selfAddresses(null));
}

/** Every address this instance answers on that an operator's tools could have been pointed at. */
async function selfAddresses(config: OperatorConfig | null | undefined): Promise<Set<string>> {
  const urls = new Set<string>();
  const add = (value: string | null | undefined) => {
    const normalised = normalizeBaseUrl(value).toLowerCase();
    if (!normalised) return;
    urls.add(normalised);
    // Loopback is loopback whichever way it is spelled.
    for (const [a, b] of [["localhost", "127.0.0.1"], ["127.0.0.1", "localhost"]] as const) {
      if (normalised.includes(`//${a}`)) urls.add(normalised.replace(`//${a}`, `//${b}`));
    }
  };
  add(config?.apiBaseUrl);
  try {
    add((await fetchPlatformSelfUrl())?.baseUrl);
  } catch {
    // The listing still works with the addresses we have.
  }
  if (typeof window !== "undefined") add(window.location.origin);
  return urls;
}

interface ApiCallsDocument {
  targetServerUrl?: string;
  httpCalls?: { request?: { method?: string; headers?: Record<string, string> } }[];
}

interface LlmDocument {
  tasks?: { type?: string; parameters?: Record<string, string> }[];
}

/** The resource URIs of one kind of step across the agent's workflows. */
async function stepUris(agent: Agent, kind: "httpcalls" | "llm"): Promise<string[]> {
  const uris: string[] = [];
  for (const workflowUri of agent.workflows ?? []) {
    const { id, version } = parseResourceUri(workflowUri);
    const workflow = await getWorkflow(id, version);
    for (const step of workflow.workflowSteps ?? []) {
      if (!String(step.type ?? "").includes(`ai.labs.${kind}`)) continue;
      const uri = (step.config as { uri?: unknown } | undefined)?.uri;
      if (typeof uri === "string") uris.push(uri);
    }
  }
  return uris;
}

async function readApiCalls(uri: string): Promise<ApiCallsDocument> {
  const { id, version } = parseResourceUri(uri);
  return api.get<ApiCallsDocument>(`/apicallstore/apicalls/${encodeURIComponent(id)}?version=${version}`);
}

async function targetsThisInstance(agent: Agent, selfUrls: Set<string>): Promise<boolean> {
  for (const uri of await stepUris(agent, "httpcalls")) {
    const doc = await readApiCalls(uri);
    if (selfUrls.has(normalizeBaseUrl(doc.targetServerUrl).toLowerCase())) return true;
  }
  return false;
}

/* ─── Adopt ─── */

/**
 * What adopting an agent would store, and whose agent it is. Read for the
 * administrator to check; nothing is written by reading it.
 */
export interface OperatorAdoptionReview {
  /** Exactly what {@link adoptOperatorAgent} writes. */
  config: OperatorConfig;
  /** Model endpoints of the agent's further LLM tasks, which the config has no field for. */
  otherModelEndpoints: string[];
  /** The owner as the descriptor names them, or null when it records none. */
  owner: string | null;
  savedBy: OperatorSavedBy;
}

/**
 * Rebuild an operator config from what an agent's own documents say.
 *
 * Read back "as best it can": provider, model, credential key and model-server
 * address from the LLM config; base URL, scope and auth mode from the HTTP-call
 * toolsets. The prompt body cannot be split from the safety preamble it was
 * built with, so the default body for the scope is recorded and no
 * provisioning revision — which makes the operator screen offer an upgrade,
 * the one path that rebuilds every Manager-derived part.
 *
 * Every one of these values is something an editor can write into an agent of
 * their own, and `platform.operator` is a variable only administrators may
 * write. So they reach it only through a dialog that lists them.
 */
export async function reviewOperatorAdoption(
  candidate: Pick<DiscoveredOperator, "agentId" | "version" | "status">,
  environment = "production",
): Promise<OperatorAdoptionReview> {
  // Loaded on demand: the prompt text is not part of the first load.
  const { defaultOperatorPromptBody } = await import("@/lib/operator/system-prompt");
  const [agent, descriptor] = await Promise.all([
    getAgent(candidate.agentId, candidate.version),
    getDescriptor(candidate.agentId, candidate.version),
  ]);

  const tasks: NonNullable<LlmDocument["tasks"]> = [];
  for (const uri of await stepUris(agent, "llm")) {
    const { id, version } = parseResourceUri(uri);
    const doc = await api.get<LlmDocument>(`/llmstore/llms/${encodeURIComponent(id)}?version=${version}`);
    tasks.push(...(doc.tasks ?? []));
  }
  const endpointOf = (task: (typeof tasks)[number]) => task.parameters?.baseUrl || task.parameters?.endpoint || null;
  const first = tasks[0];
  const p = first?.parameters ?? {};
  const key = p.apiKey ?? p.authToken ?? p.accessToken;
  const llmBaseUrl = first ? endpointOf(first) : null;
  const otherModelEndpoints = [
    ...new Set(tasks.slice(1).map(endpointOf).filter((url): url is string => url !== null && url !== llmBaseUrl)),
  ];

  let apiBaseUrl: string | null = null;
  let writes = false;
  let authMode: OperatorAuthMode = "none";
  for (const uri of await stepUris(agent, "httpcalls")) {
    const doc = await readApiCalls(uri);
    apiBaseUrl ??= normalizeBaseUrl(doc.targetServerUrl) || null;
    for (const call of doc.httpCalls ?? []) {
      const method = (call.request?.method ?? "get").toLowerCase();
      if (method !== "get") writes = true;
      const auth = Object.entries(call.request?.headers ?? {}).find(([k]) => k.toLowerCase() === "authorization")?.[1];
      if (auth?.includes("${caller:token}")) authMode = "caller-identity";
    }
  }
  const scope: OperatorScope = writes ? "read_write" : "read_only";

  return {
    config: {
      enabled: candidate.status === "READY",
      agentId: candidate.agentId,
      version: candidate.version,
      environment,
      provider: first?.type ?? "",
      model: p.model ?? p.modelName ?? p.modelId ?? p.deploymentName ?? "",
      credentialKey: key ? extractVaultKeyName(key) : null,
      apiBaseUrl,
      llmBaseUrl,
      scope,
      authMode,
      promptBody: defaultOperatorPromptBody(scope),
      adopted: true,
    },
    otherModelEndpoints,
    owner: descriptor.ownerName || descriptor.ownerId || descriptor.createdBy || null,
    savedBy: await readSavedBy(agent),
  };
}

/**
 * Whether an agent may be adopted at all. With sign-in on, one the server says
 * was not saved by an administrator may not: a new operator costs one
 * activation, and nothing of the old one is worth taking an editor's settings
 * for. An administrator who wants that agent can read it and save it.
 */
export function isAdoptable(savedBy: OperatorSavedBy, authEnabled: boolean): boolean {
  return !authEnabled || savedBy !== "not-administrator";
}

/**
 * Register an existing operator agent as THE operator: verify its gate, and
 * write `platform.operator` with the settings the administrator was shown.
 *
 * Takes the review rather than the agent, so what is stored is what was on
 * screen. An agent that has a newer version since then is refused.
 *
 * A write-capable agent whose gate does not verify is refused: adopting it would
 * put write tools behind an unverified gate on the operator screen.
 */
export async function adoptOperatorAgent(
  { config, savedBy }: Pick<OperatorAdoptionReview, "config" | "savedBy">,
  authEnabled: boolean,
): Promise<OperatorConfig> {
  const { agentId, version } = config;
  if (!agentId || version == null) throw new Error("There is no agent to adopt.");
  if (!isAdoptable(savedBy, authEnabled)) {
    throw new Error("This agent was not saved by an administrator, so it cannot be adopted as the operator.");
  }
  if ((await getAgentCurrentVersion(agentId)) !== version) {
    throw new Error("This agent was changed after you opened it, so nothing was adopted. Open it again and check its settings.");
  }

  const gate = await verifyGateInstalled(agentId);
  await reportOperatorGateStatus(gate.verified);
  if (config.scope === "read_write" && !gate.verified) {
    throw new Error(
      `This agent has write tools but its approval gate could not be verified${gate.reason ? ` (${gate.reason})` : ""}, so it cannot be adopted as the operator. Remove it, and activate the operator from this screen instead.`,
    );
  }

  await writeOperatorConfig(config);
  // Adopted from now on — mark it, so the next listing recognises it cheaply.
  try {
    const descriptor = await getDescriptor(agentId, version);
    if (!hasOperatorMarker(descriptor.description)) await markOperatorDescriptor(agentId, version);
  } catch {
    // Best-effort, as at provisioning.
  }
  return config;
}

/* ─── Remove ─── */

/** Undeploy (ending its conversations) and permanently delete an operator agent the config does not own. */
export async function removeOperatorAgent(
  candidate: Pick<DiscoveredOperator, "agentId" | "version">,
  environment = "production",
): Promise<void> {
  try {
    await undeployAgent(environment, candidate.agentId, candidate.version, { endAllActiveConversations: true });
  } catch {
    // Not deployed (the usual case for a refused one) — the delete is what matters.
  }
  await deleteAgent(candidate.agentId, candidate.version, { cascade: true, permanent: true });
}
