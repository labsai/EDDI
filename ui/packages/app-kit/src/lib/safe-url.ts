/**
 * The href for a URL that someone else wrote (a feed, an evidence source): only
 * absolute `http`/`https` addresses. Anything else (`javascript:`, `data:`,
 * relative) is not linked at all.
 */
export function safeHttpUrl(value: unknown): string | null {
  if (typeof value !== "string") return null;
  try {
    const url = new URL(value.trim());
    return url.protocol === "http:" || url.protocol === "https:" ? url.href : null;
  } catch {
    return null;
  }
}
