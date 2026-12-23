import { describe, expect, it } from "vitest";
import { splitBytes, toBytes } from "@/lib/byte-units";

describe("byte units", () => {
  it.each([1, 1023, 1024 ** 2, 1024 ** 2 + 1, 512 * 1024 ** 2, 5 * 1024 ** 3])("round-trips %d bytes exactly", (bytes) => {
    const { amount, unit } = splitBytes(bytes);
    expect(toBytes(amount, unit)).toBe(bytes);
  });

  it("uses the largest unit that is exact", () => {
    expect(splitBytes(5 * 1024 ** 3)).toEqual({ amount: "5", unit: "GB" });
    expect(splitBytes(1536 * 1024 ** 2)).toEqual({ amount: "1536", unit: "MB" });
    expect(splitBytes(null)).toEqual({ amount: "", unit: "GB" });
  });

  it("takes a fraction, and refuses what is no size", () => {
    expect(toBytes("1.5", "GB")).toBe(1_610_612_736);
    expect(toBytes("", "GB")).toBeUndefined();
    expect(toBytes("x", "MB")).toBeUndefined();
  });
});
