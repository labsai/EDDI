import { getResourceType } from "@eddi/app-kit/lib/api/resources";

/**
 * References to an LLM configuration, as `documents.large.summary.llm` takes
 * them (`SummaryModel.parse` on the server): the configuration's URI, with
 * `?version=<n>` only to pin one version, or its bare id.
 */
const LLM = getResourceType("llm")!;

/** `eddi://ai.labs.llm/llmstore/llms/<id>` — no version: always the current one. */
export function buildLlmReference(id: string): string {
  return `eddi://${LLM.extension}/${LLM.store}/${LLM.plural}/${id}`;
}

/** The id and the pinned version (null for none) of a stored reference. Never throws. */
export function parseLlmReference(reference: string): { id: string; version: number | null } {
  const [path = "", query = ""] = reference.trim().split("?", 2);
  const id = path.split("/").filter(Boolean).pop() ?? "";
  const version = Number.parseInt(new URLSearchParams(query).get("version") ?? "", 10);
  return { id, version: Number.isFinite(version) && version > 0 ? version : null };
}
