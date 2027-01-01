import { describe, it, expect, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { api } from "@eddi/app-kit/lib/api-client";
import { ChangeNotePrompt } from "@eddi/app-kit/components/shared/change-note-prompt";

// The dialog is a chunk of its own; here its load fails, as it does offline or
// after a deploy removed the file.
vi.mock("@eddi/app-kit/components/shared/change-note-dialog", () => {
  throw new TypeError("Failed to fetch dynamically imported module");
});

const REFUSAL =
  "This deployment requires a change note: send the X-EDDI-Change-Note header (percent-encoded UTF-8, at most 280 characters)";

describe("ChangeNotePrompt without its dialog", () => {
  it("fails the refused write with a message, sends it once, and asks nothing", async () => {
    let calls = 0;
    server.use(
      http.delete("*/llmstore/llms/:id", () => {
        calls += 1;
        return new HttpResponse(REFUSAL, { status: 400, headers: { "Content-Type": "text/plain" } });
      }),
    );
    render(<ChangeNotePrompt client="manager" />);
    // Twice: a failed load must not leave the next refusal waiting for ever.
    await expect(api.delete("/llmstore/llms/a?version=1")).rejects.toThrow("This change was not made");
    await expect(api.delete("/llmstore/llms/a?version=1")).rejects.toThrow("This change was not made");
    expect(calls).toBe(2);
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
  });
});
