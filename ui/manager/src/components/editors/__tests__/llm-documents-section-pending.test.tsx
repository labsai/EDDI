import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { LlmDocumentsSection } from "@/components/editors/llm-documents-section";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

/**
 * The page-rendering and table-image controls are built now but hidden until
 * WP-2b.4 appends `images.pageRender`, `images.renderDpi` and `tables.image` to
 * `live-keys.ts`. This file makes those keys live through a mock, so the
 * controls are tested before the day they are switched on.
 */
vi.mock("@/lib/documents/live-keys", async (importOriginal) => {
  const real = await importOriginal<typeof import("@/lib/documents/live-keys")>();
  const pending = new Set(["images.pageRender", "images.renderDpi", "tables.image"]);
  return {
    ...real,
    isLiveDocumentsKey: (path: string, value?: string) => pending.has(path) || real.isLiveDocumentsKey(path, value),
  };
});

function Harness({ initial, onChangeSpy }: { initial: LlmTask; onChangeSpy?: (t: LlmTask) => void }) {
  const [task, setTask] = useState<LlmTask>(initial);
  return (
    <LlmDocumentsSection
      task={task}
      taskIndex={0}
      onChange={(t) => {
        setTask(t);
        onChangeSpy?.(t);
      }}
    />
  );
}

const base: LlmTask = { id: "t", type: "openai", actions: ["chat"], parameters: { systemMessage: "hi" } };

async function openAdvanced(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole("button", { name: /Documents \(PDF\)/ }));
  await user.click(screen.getByTestId("documents-advanced-toggle"));
}

describe("LlmDocumentsSection — controls waiting for WP-2b.4", () => {
  it("renders page rendering, render DPI and tables-as-images once their keys are live", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await openAdvanced(user);
    const group = screen.getByTestId("documents-images-group");
    const pageRender = within(group).getByTestId("documents-images-page-render");
    expect([...pageRender.querySelectorAll("option")].map((o) => o.value)).toEqual([
      "",
      "NEVER",
      "SCANNED",
      "VECTOR",
      "ALWAYS",
    ]);
    const tables = within(group).getByTestId("documents-tables-image");
    expect([...tables.querySelectorAll("option")].map((o) => o.value)).toEqual(["", "NEVER", "LOW_CONFIDENCE", "ALWAYS"]);
    expect(within(group).getByTestId("documents-field-images.renderDpi")).toHaveAttribute("placeholder", "110");
  });

  it("writes each at its own path, and nothing for the default", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await openAdvanced(user);
    expect(spy).not.toHaveBeenCalled();
    await user.selectOptions(screen.getByTestId("documents-images-page-render"), "VECTOR");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { images: { pageRender: "VECTOR" } } });
    await user.selectOptions(screen.getByTestId("documents-tables-image"), "LOW_CONFIDENCE");
    await user.type(screen.getByTestId("documents-field-images.renderDpi"), "150");
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { images: { pageRender: "VECTOR", renderDpi: 150 }, tables: { image: "LOW_CONFIDENCE" } },
    });
    await user.selectOptions(screen.getByTestId("documents-images-page-render"), "");
    await user.selectOptions(screen.getByTestId("documents-tables-image"), "");
    await user.clear(screen.getByTestId("documents-field-images.renderDpi"));
    expect(spy.mock.lastCall?.[0]).toEqual(base);
  });
});
