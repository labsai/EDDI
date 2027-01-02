import { api } from "../api-client";
import type { AgentDescriptor } from "./agents";
import { getDescriptorVersions } from "./descriptors";
import { changeHeaders, type ChangeInfo } from "./change-note";
import { seg } from "./path-segment";

export { type AgentDescriptor as WorkflowDescriptor };

export interface WorkflowExtension {
  type: string;
  extensions: Record<string, unknown>;
  config: Record<string, unknown>;
}

export interface WorkflowConfiguration {
  workflowSteps: WorkflowExtension[];
  /** As on `Agent`: whether an author role saved this version. Set by the server. */
  callerTokenAuthor?: boolean;
}

// API functions
export function getWorkflowDescriptors(
  limit = 100,
  index = 0,
  filter = ""
): Promise<AgentDescriptor[]> {
  const params = new URLSearchParams({
    limit: String(limit),
    index: String(index),
  });
  if (filter) params.set("filter", filter);
  return api.get<AgentDescriptor[]>(
    `/workflowstore/workflows/descriptors?${params.toString()}`
  );
}

export function getWorkflow(
  id: string,
  version: number
): Promise<WorkflowConfiguration> {
  return api.get<WorkflowConfiguration>(
    `/workflowstore/workflows/${seg(id)}?version=${version}`
  );
}

export function createWorkflow(
  config: WorkflowConfiguration
): Promise<{ location: string }> {
  return api.post<{ location: string }>("/workflowstore/workflows", config);
}

/** The workflow's current version number — `GET /workflowstore/workflows/{id}/currentversion`. */
export function getWorkflowCurrentVersion(id: string): Promise<number> {
  return api.get<number>(`/workflowstore/workflows/${seg(id)}/currentversion`);
}

export function updateWorkflow(
  id: string,
  version: number,
  config: WorkflowConfiguration,
  change?: ChangeInfo
): Promise<{ location: string }> {
  return api.put(
    `/workflowstore/workflows/${seg(id)}?version=${version}`,
    config,
    changeHeaders(change)
  );
}

/**
 * Repoints the workflow's references to one resource, on the server
 * (`PUT /workflowstore/workflows/{id}/updateResourceUri`). For a workflow whose
 * read hides a credential: sending that read back is refused, while the server
 * changes the stored document and keeps what the caller cannot see.
 */
export function repointWorkflowResource(
  id: string,
  version: number,
  resourceUri: string,
  change?: ChangeInfo
): Promise<{ location: string }> {
  return api.put(
    `/workflowstore/workflows/${seg(id)}/updateResourceUri?version=${version}`,
    resourceUri,
    { ...changeHeaders(change), "Content-Type": "text/plain" }
  );
}

export function deleteWorkflow(
  id: string,
  version: number,
  options?: { cascade?: boolean; permanent?: boolean }
): Promise<void> {
  const params = new URLSearchParams({ version: String(version) });
  if (options?.cascade) params.set("cascade", "true");
  if (options?.permanent) params.set("permanent", "true");
  return api.delete(`/workflowstore/workflows/${seg(id)}?${params}`);
}

/**
 * Get all versions of a specific workflow (for version picker).
 *
 * Resolves the latest version via `currentversion`, then reads each version's
 * descriptor by id and version — see `getDescriptorVersions` for why the store
 * listing cannot answer this.
 */
export async function getWorkflowVersions(
  id: string
): Promise<AgentDescriptor[]> {
  const currentVersion = await api.get<number>(
    `/workflowstore/workflows/${seg(id)}/currentversion`
  );
  const flat = await getDescriptorVersions(id, currentVersion ?? 1);
  if (flat.length === 0) {
    return api.get<AgentDescriptor[]>(
      `/workflowstore/workflows/descriptors?filter=${encodeURIComponent(id)}`
    );
  }
  return flat;
}

/** Duplicate a workflow (with optional deep-copy of extension resources) */
export function duplicateWorkflow(
  id: string,
  version: number,
  deepCopy = false
): Promise<{ location: string }> {
  const params = new URLSearchParams({
    version: String(version),
    deepCopy: String(deepCopy),
  });
  return api.post<{ location: string }>(
    `/workflowstore/workflows/${seg(id)}?${params}`
  );
}
