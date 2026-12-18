import { describe, it, expect } from "vitest";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { documentsFieldErrors, documentsValue, withDocumentsValue } from "../documents-config";

const base: LlmTask = { id: "t", type: "openai" };

describe("withDocumentsValue", () => {
  it("creates only the objects on the path it sets", () => {
    expect(withDocumentsValue(base, "split.maxUnits", 40)).toEqual({ ...base, documents: { split: { maxUnits: 40 } } });
  });

  it("does not mutate the task it was given", () => {
    const task: LlmTask = { ...base, documents: { split: { maxUnits: 40 } } };
    withDocumentsValue(task, "split.maxUnits", 50);
    expect(task.documents).toEqual({ split: { maxUnits: 40 } });
  });

  it("removing prunes the objects it emptied, up to the block", () => {
    const task: LlmTask = { ...base, documents: { split: { maxUnits: 40 } } };
    const next = withDocumentsValue(task, "split.maxUnits", undefined);
    expect(next).toEqual(base);
    expect("documents" in next).toBe(false);
  });

  it("removing keeps siblings and empty objects elsewhere in the block", () => {
    const task: LlmTask = {
      ...base,
      documents: { split: { maxUnits: 40, strategy: "PAGES" }, sharing: {}, images: { mode: "EMBEDDED" } },
    };
    expect(withDocumentsValue(task, "split.maxUnits", undefined).documents).toEqual({
      split: { strategy: "PAGES" },
      sharing: {},
      images: { mode: "EMBEDDED" },
    });
  });

  it("removing an absent key changes nothing", () => {
    const task: LlmTask = { ...base, documents: { structure: "OFF" } };
    expect(withDocumentsValue(task, "sharing.maxDepth", undefined)).toEqual(task);
    expect(withDocumentsValue(base, "structure", undefined)).toEqual(base);
  });

  it("writes false rather than dropping it", () => {
    expect(withDocumentsValue(base, "sharing.delegation", false).documents).toEqual({ sharing: { delegation: false } });
  });
});

describe("documentsValue", () => {
  it("reads nested values and tolerates missing parents", () => {
    expect(documentsValue({ split: { maxUnits: 3 } }, "split.maxUnits")).toBe(3);
    expect(documentsValue({}, "split.maxUnits")).toBeUndefined();
    expect(documentsValue(undefined, "structure")).toBeUndefined();
  });
});

describe("documentsFieldErrors", () => {
  it("splits several refusals of one save", () => {
    const error =
      "Not saved: langchain.task[0].documents.split.strategy has unknown value 'X' (known: [AUTO]); " +
      "langchain.task[2].documents.sharing.maxDepth must not be negative (was -1) (HTTP 400)";
    expect(documentsFieldErrors(error, 0)).toEqual([
      { path: "split.strategy", message: "langchain.task[0].documents.split.strategy has unknown value 'X' (known: [AUTO])" },
    ]);
    expect(documentsFieldErrors(error, 2)).toEqual([
      { path: "sharing.maxDepth", message: "langchain.task[2].documents.sharing.maxDepth must not be negative (was -1)" },
    ]);
  });

  it("ignores errors that name no documents field", () => {
    expect(documentsFieldErrors("Not saved: langchain.task[0].toolQuotas is invalid (HTTP 400)", 0)).toEqual([]);
    expect(documentsFieldErrors(undefined, 0)).toEqual([]);
  });

  it("does not read task[10] as task[1]", () => {
    expect(
      documentsFieldErrors("Not saved: langchain.task[10].documents.structure is not available in this version", 1),
    ).toEqual([]);
  });
});
