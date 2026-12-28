/** A timestamp of the watch endpoints in the reader's locale; a dash when absent. */
export function formatWatchTime(value: string | null | undefined, locale: string): string {
  if (!value) return "—";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString(locale);
}
