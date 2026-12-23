/** The units a size is typed in, largest first. 1 MB is 1024 × 1024 bytes, as `formatBytes` shows it. */
export const BYTE_UNITS = ["GB", "MB", "bytes"] as const;
export type ByteUnit = (typeof BYTE_UNITS)[number];

const FACTOR: Record<ByteUnit, number> = { GB: 1024 ** 3, MB: 1024 ** 2, bytes: 1 };

/** A stored size in the largest unit that shows it exactly, so saving it again changes nothing. */
export function splitBytes(bytes: number | null | undefined): { amount: string; unit: ByteUnit } {
  if (bytes == null) return { amount: "", unit: "GB" };
  const unit = BYTE_UNITS.find((u) => bytes >= FACTOR[u] && bytes % FACTOR[u] === 0) ?? "bytes";
  return { amount: String(bytes / FACTOR[unit]), unit };
}

/** The whole number of bytes, or undefined when `amount` is not a size. */
export function toBytes(amount: string, unit: ByteUnit): number | undefined {
  const value = Number(amount.trim());
  if (!amount.trim() || !Number.isFinite(value)) return undefined;
  const bytes = Math.round(value * FACTOR[unit]);
  return Number.isSafeInteger(bytes) ? bytes : undefined;
}
