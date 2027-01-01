/**
 * What the Manager sends when it creates a resource before the author has
 * filled it in.
 *
 * Most stores accept an empty document (`{}`) and let the editor complete it
 * afterwards. A store that validates on create does not: `mcpcallsstore`
 * refuses a configuration without an http(s) `mcpServerUrl`
 * (`McpCallsConfiguration.validate()`, run by `RestMcpCallsStore` on create),
 * so an empty create there is always a 400 and the resource never exists to
 * be opened in its editor. Both create paths (the resource list's dialog and
 * the workflow's "Add Task → Create new") build their body here, so a store
 * that grows a create-time rule is fixed in one place.
 */

/** The resource type whose create needs a server address up front. */
const MCP_CALLS_SLUG = "mcpcalls";

/** Does creating this resource type need the MCP server's address first? */
export function needsServerUrl(typeSlug: string): boolean {
  return typeSlug === MCP_CALLS_SLUG;
}

/**
 * Why an MCP server address would be refused, or `null` when the backend
 * accepts it. Mirrors `McpCallsConfiguration.validate()`: required, and
 * http or https only (the MCP client speaks StreamableHTTP).
 */
export function serverUrlProblem(url: string): "required" | "scheme" | null {
  const trimmed = url.trim();
  if (!trimmed) return "required";
  const lower = trimmed.toLowerCase();
  if (!lower.startsWith("http://") && !lower.startsWith("https://")) return "scheme";
  return null;
}

export interface InitialResourceFields {
  name?: string;
  description?: string;
  /** Only read for a type that `needsServerUrl`. */
  mcpServerUrl?: string;
  /** Only read for a knowledge base: one that answers nobody but its creator. */
  ownerOnly?: boolean;
}

/** The body of the create request for a resource of this type. */
export function initialResourceBody(
  typeSlug: string,
  fields: InitialResourceFields
): Record<string, unknown> {
  if (typeSlug === "snippets" || typeSlug === "testsuite") {
    // Both stores require a name in the document itself.
    return {
      name: fields.name?.trim() ?? "",
      description: fields.description?.trim() || undefined,
    };
  }
  if (needsServerUrl(typeSlug)) {
    return { mcpServerUrl: fields.mcpServerUrl?.trim() ?? "" };
  }
  if (typeSlug === "rag" && fields.ownerOnly) {
    return { audience: "OWNER" };
  }
  return {};
}
