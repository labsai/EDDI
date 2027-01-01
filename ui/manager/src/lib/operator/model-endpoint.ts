import { getDefaultBaseUrl, getProviderRegions } from "@eddi/app-kit/lib/llm-provider-catalog";
import { isBaseUrlRequired } from "@eddi/app-kit/lib/model-suggestions";

function comparable(url: string): string {
  return url.trim().replace(/\/+$/, "").toLowerCase();
}

/**
 * Whether a stored model endpoint is one the provider would not normally need: a
 * provider with a fixed address of its own, pointed somewhere that is neither
 * that address nor one of its regions.
 *
 * It can be right (a company proxy). It is also how an operator ends up sending
 * every message and every tool result to somebody else's server, so the operator
 * screens say so wherever they show it.
 */
export function isUnusualModelEndpoint(provider: string, endpoint: string | null | undefined): boolean {
  const url = comparable(endpoint ?? "");
  if (!url || isBaseUrlRequired(provider)) return false;
  const known = [getDefaultBaseUrl(provider), ...getProviderRegions(provider).map((region) => region.baseUrl)];
  return !known.some((candidate) => candidate !== undefined && comparable(candidate) === url);
}
