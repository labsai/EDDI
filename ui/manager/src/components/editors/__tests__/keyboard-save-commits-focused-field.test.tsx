import { describe, it, expect, vi, afterEach } from "vitest";
import { useState } from "react";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { AgentDetailPage } from "@/pages/agent-detail";
import { openTab } from "@/pages/__tests__/open-tab";

vi.mock("@monaco-editor/react", () => ({
  default: ({ value }: { value: string }) => <textarea data-testid="mock-monaco" defaultValue={value} />,
}));

/**
 * Ctrl/Cmd+S pressed with the caret still in a field that commits on blur (the
 * tool-approval patterns, caps and timeout) saves what was typed there.
 */
afterEach(() => vi.restoreAllMocks());

/** A form field that, like ToolApprovalsEditor's, hands its draft over on blur only. */
function BlurCommittingField({ onCommit }: { onCommit: (v: string) => void }) {
  const [draft, setDraft] = useState("");
  return (
    <textarea
      data-testid="blur-field"
      value={draft}
      onChange={(e) => setDraft(e.target.value)}
      onBlur={() => onCommit(draft)}
    />
  );
}

describe("keyboard save commits the focused field first", () => {
  it("in a config editor", async () => {
    const onSave = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(
      <ConfigEditorLayout
        typeName="LLM"
        resourceId="abc-123"
        data={JSON.stringify({ tasks: [] }, null, 2)}
        versions={[{ version: 1 }]}
        currentVersion={1}
        onVersionChange={vi.fn()}
        onSave={onSave}
        renderFormEditor={(parsed, onChange) => (
          <BlurCommittingField onCommit={(v) => onChange({ ...(parsed as object), requireApproval: [v] })} />
        )}
      />,
    );
    const field = screen.getByTestId("blur-field");
    await user.click(field);
    await user.type(field, "transfer_funds");
    // The caret is still in the field.
    fireEvent.keyDown(field, { key: "s", ctrlKey: true });

    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    expect(JSON.parse(onSave.mock.calls[0]![0] as string)).toEqual({ tasks: [], requireApproval: ["transfer_funds"] });
    expect(field).toHaveFocus();
  });

  it("on the agent page, for an agent-level tool-approval pattern", async () => {
    const bodies: Record<string, unknown>[] = [];
    server.use(
      http.get("*/agentstore/agents/:id/currentversion", ({ params }) =>
        params.id === "agent1" ? HttpResponse.json(3) : undefined,
      ),
      http.get("*/agentstore/agents/:id", ({ params }) =>
        params.id === "agent1"
          ? HttpResponse.json({
              workflows: ["eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=2"],
              channels: [],
              description: "Payments agent",
              hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", approvalTimeout: null, toolApprovals: {} },
            })
          : undefined,
      ),
      http.put("*/agentstore/agents/:id", async ({ request }) => {
        bodies.push((await request.json()) as Record<string, unknown>);
        return new HttpResponse(null, {
          status: 200,
          headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=4" },
        });
      }),
    );
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");

    await openTab("Safety & approvals");
    const require = await screen.findByTestId("hitl-tool-require");
    await user.click(require);
    await user.type(require, "transfer_funds");
    // Nothing else was edited: the typed pattern is the whole change.
    fireEvent.keyDown(require, { key: "s", ctrlKey: true });

    await waitFor(() => expect(bodies).toHaveLength(1));
    const hitl = bodies[0]!.hitlConfig as { toolApprovals?: { requireApproval?: string[] } };
    expect(hitl.toolApprovals?.requireApproval).toEqual(["transfer_funds"]);
  });

  describe("on the agent page, a Ctrl+S meant for something else", () => {
    /** Renders the agent page with a dirty draft and counts the saves it sends. */
    async function dirtyAgentPage() {
      const bodies: unknown[] = [];
      server.use(
        http.get("*/agentstore/agents/:id/currentversion", ({ params }) =>
          params.id === "agent1" ? HttpResponse.json(3) : undefined,
        ),
        http.get("*/agentstore/agents/:id", ({ params }) =>
          params.id === "agent1"
            ? HttpResponse.json({
                workflows: ["eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=2"],
                channels: [],
                description: "Payments agent",
                hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", approvalTimeout: null, toolApprovals: {} },
              })
            : undefined,
        ),
        http.put("*/agentstore/agents/:id", async ({ request }) => {
          bodies.push(await request.json());
          return new HttpResponse(null, {
            status: 200,
            headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=4" },
          });
        }),
      );
      const user = userEvent.setup();
      renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
      await openTab("Safety & approvals");
      const require = await screen.findByTestId("hitl-tool-require");
      await user.click(require);
      await user.type(require, "transfer_funds");
      await user.tab();
      await screen.findByTestId("dirty-indicator");
      return { bodies, user };
    }

    /** Long enough for afterCommit's deferred save to have gone out, had it been scheduled. */
    const settle = () => new Promise((resolve) => setTimeout(resolve, 50));

    it("in one of the page's dialogs neither saves the agent nor moves the dialog's focus", async () => {
      const { bodies, user } = await dirtyAgentPage();
      await user.click(screen.getByTestId("dirty-indicator"));
      const dialog = await screen.findByTestId("review-changes-dialog");
      // The dialog takes focus on the next animation frame, not on mount.
      await waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));
      const focused = document.activeElement as HTMLElement;
      const onBlur = vi.fn();
      focused.addEventListener("blur", onBlur);

      const notPrevented = fireEvent.keyDown(focused, { key: "s", ctrlKey: true });

      await settle();
      expect(notPrevented).toBe(true);
      expect(onBlur).not.toHaveBeenCalled();
      expect(bodies).toHaveLength(0);
    });

    it("in a field outside the page (the chat drawer's composer) neither saves the agent nor blurs that field", async () => {
      const { bodies } = await dirtyAgentPage();
      // The chat drawer is mounted by the app layout, beside the page, not in it.
      const composer = document.createElement("textarea");
      composer.setAttribute("data-testid", "chat-input");
      document.body.appendChild(composer);
      try {
        composer.focus();
        const onBlur = vi.fn();
        composer.addEventListener("blur", onBlur);

        const notPrevented = fireEvent.keyDown(composer, { key: "s", ctrlKey: true });

        await settle();
        expect(notPrevented).toBe(true);
        expect(onBlur).not.toHaveBeenCalled();
        expect(composer).toHaveFocus();
        expect(bodies).toHaveLength(0);
      } finally {
        composer.remove();
      }
    });

    it("still saves from the page itself when nothing has focus", async () => {
      const { bodies } = await dirtyAgentPage();
      (document.activeElement as HTMLElement | null)?.blur();

      fireEvent.keyDown(document.body, { key: "s", ctrlKey: true });

      await waitFor(() => expect(bodies).toHaveLength(1));
    });
  });
});
