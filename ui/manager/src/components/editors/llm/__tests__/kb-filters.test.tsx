import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen } from "@testing-library/react";
import { useState } from "react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import type { KnowledgeBaseReference } from "@eddi/app-kit/components/editors/llm/types";
import { KbFilters } from "@/components/editors/llm/kb-filters";
import { filterProblem } from "@/lib/kb-filters";

function Editor({ initial, onChange }: { initial: KnowledgeBaseReference; onChange: (next: KnowledgeBaseReference) => void }) {
  const [reference, setReference] = useState(initial);
  return (
    <KbFilters
      reference={reference}
      onChange={(next) => {
        setReference(next);
        onChange(next);
      }}
    />
  );
}

describe("knowledge base filters", () => {
  it("states the two traps", () => {
    renderWithProviders(<Editor initial={{ name: "kb" }} onChange={() => {}} />);
    const text = screen.getByTestId("kb-filters").textContent;
    expect(text).toContain("not the publication date");
    expect(text).toContain("never returned");
  });

  it("switches operators with the field and keeps one per condition", async () => {
    const onChange = vi.fn();
    renderWithProviders(<Editor initial={{ name: "kb", maxResults: 3 }} onChange={onChange} />);
    const user = userEvent.setup();
    await user.click(screen.getByTestId("kb-filter-add"));
    expect(onChange.mock.lastCall![0].filters).toEqual([{ key: "sourceName", equals: "" }]);
    expect(screen.getByTestId("kb-filter-problem-0")).toBeInTheDocument();
    await user.selectOptions(screen.getByTestId("kb-filter-field"), "ingestedAt");
    expect(onChange.mock.lastCall![0].filters).toEqual([{ key: "ingestedAt", since: "" }]);
    await user.selectOptions(screen.getByTestId("kb-filter-operator"), "maxAgeDays");
    fireEvent.change(screen.getByTestId("kb-filter-value"), { target: { value: "7" } });
    expect(onChange.mock.lastCall![0]).toEqual({ name: "kb", maxResults: 3, filters: [{ key: "ingestedAt", maxAgeDays: 7 }] });
  });

  it("takes oneOf one per line and removes the block with the last condition", async () => {
    const onChange = vi.fn();
    renderWithProviders(<Editor initial={{ name: "kb", filters: [{ key: "title", oneOf: ["a, b"] }] }} onChange={onChange} />);
    const user = userEvent.setup();
    await user.type(screen.getByTestId("kb-filter-values"), "{Enter}c");
    expect(onChange.mock.lastCall![0].filters).toEqual([{ key: "title", oneOf: ["a, b", "c"] }]);
    await user.selectOptions(screen.getByTestId("kb-filter-on-empty"), "skipCondition");
    expect(onChange.mock.lastCall![0].onEmptyFilterValue).toBe("skipCondition");
    await user.click(screen.getByTestId("kb-filter-remove-0"));
    expect(onChange.mock.lastCall![0]).toEqual({ name: "kb", onEmptyFilterValue: "skipCondition" });
  });

  it("shows the next reference's own values when the one above it is removed", async () => {
    // As the list in the task editor does it: by position.
    function List() {
      const [references, setReferences] = useState<KnowledgeBaseReference[]>([
        { name: "a", filters: [{ key: "title", oneOf: ["from a"] }] },
        { name: "b", filters: [{ key: "title", oneOf: ["from b"] }] },
      ]);
      return (
        <>
          <button type="button" data-testid="drop-first" onClick={() => setReferences(references.slice(1))} />
          {references.map((reference, index) => (
            <KbFilters
              key={index}
              reference={reference}
              onChange={(next) => setReferences(references.map((r, i) => (i === index ? next : r)))}
            />
          ))}
        </>
      );
    }
    renderWithProviders(<List />);
    const user = userEvent.setup();
    await user.click(screen.getByTestId("drop-first"));
    expect(screen.getByTestId("kb-filter-values")).toHaveValue("from b");
    await user.type(screen.getByTestId("kb-filter-values"), "{Enter}");
    expect(screen.getByTestId("kb-filter-values")).toHaveValue("from b\n");
  });

  it("mirrors the server's rules", () => {
    expect(filterProblem({ key: "language", equals: "de" })).toBe("key");
    expect(filterProblem({ key: "title", equals: "a", oneOf: ["b"] })).toBe("operator");
    expect(filterProblem({ key: "title", since: "2026-01-01" })).toBe("keyOperator");
    expect(filterProblem({ key: "title", oneOf: [] })).toBe("oneOf");
    expect(filterProblem({ key: "ingestedAt", maxAgeDays: 36501 })).toBe("maxAgeDays");
    expect(filterProblem({ key: "ingestedAt", before: "01/02/2026" })).toBe("date");
    expect(filterProblem({ key: "ingestedAt", before: "{context.day}" })).toBeNull();
    expect(filterProblem({ key: "ingestedAt", after: "2026-03-01T09:00:00+01:00" })).toBeNull();
  });
});
