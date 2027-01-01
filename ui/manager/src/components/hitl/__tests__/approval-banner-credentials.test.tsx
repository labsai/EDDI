import { describe, expect, it, vi } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { AuthContext, GUEST_CONTEXT, type AuthContextValue } from "@eddi/app-kit/components/auth/auth-context";
import { ApprovalBanner } from "@/components/hitl/approval-banner";
import type { ToolCallPauseDetails } from "@eddi/app-kit/lib/api/hitl";

/**
 * An approved call of somebody else's conversation runs with the approver's
 * credentials (docs/hitl.md). The card says whose conversation it is, and that.
 *
 * The server hides `Authorization` by name, so the Platform Operator's own calls
 * arrive as `<REDACTED>` and never as `${caller:token}`.
 */
const SIGNED_IN: AuthContextValue = {
  ...GUEST_CONTEXT,
  method: "keycloak",
  roles: ["eddi-admin"],
  user: { sub: "sub-admin", username: "admin", firstName: "", lastName: "", email: "", fullName: "" },
};

function pause(headers: Record<string, string>, args = "{}"): ToolCallPauseDetails {
  return {
    type: "TOOL_CALL",
    calls: [
      {
        callId: "c1",
        toolName: "deployAgent",
        source: "http",
        arguments: args,
        argsTruncated: false,
        requestPinned: true,
        requestPreview: {
          method: "POST",
          uri: "http://127.0.0.1:7070/administration/production/deploy/a1",
          queryParams: {},
          headers,
          body: null,
          bodyTruncated: false,
        },
      },
    ],
    executedUngatedCalls: [],
    outcomeUnknown: [],
  };
}

function renderCard(
  conversationUser: string | null | undefined,
  headers: Record<string, string>,
  auth: AuthContextValue = SIGNED_IN,
) {
  renderWithProviders(
    <AuthContext.Provider value={auth}>
      <ApprovalBanner
        surface="regular"
        conversationUser={conversationUser}
        pauseDetails={pause(headers)}
        onDecide={vi.fn()}
      />
    </AuthContext.Provider>,
  );
}

const REDACTED = { Authorization: "<REDACTED>" };

describe("ApprovalBanner — whose credentials", () => {
  it("names the conversation's user and warns when the sign-in header is redacted", () => {
    renderCard("editor", REDACTED);
    expect(screen.getByTestId("approval-conversation-user")).toHaveTextContent("editor");
    expect(screen.getByTestId("approval-your-credentials")).toHaveAttribute("data-certainty", "maybe");
  });

  it("says so outright when a header shows the caller-token reference", () => {
    renderCard("editor", { "X-Forwarded-Auth": "${caller:token}" });
    expect(screen.getByTestId("approval-your-credentials")).toHaveAttribute("data-certainty", "yes");
  });

  it("warns when the server records no user for the conversation", () => {
    renderCard(null, REDACTED);
    expect(screen.getByTestId("approval-your-credentials")).toBeInTheDocument();
    expect(screen.queryByTestId("approval-conversation-user")).not.toBeInTheDocument();
  });

  it.each(["admin", "sub-admin"])("says nothing on the approver's own conversation (%s)", (user) => {
    renderCard(user, REDACTED);
    expect(screen.queryByTestId("approval-your-credentials")).not.toBeInTheDocument();
  });

  it("says nothing for a request without credentials, with sign-in off, or where no user is given", () => {
    renderCard("editor", { Accept: "application/json" });
    renderCard("editor", REDACTED, GUEST_CONTEXT);
    renderCard(undefined, REDACTED);
    expect(screen.queryByTestId("approval-your-credentials")).not.toBeInTheDocument();
  });
});

describe("ApprovalBanner — hidden characters", () => {
  it("shows a bidi override as its escape in every view of the arguments", async () => {
    renderWithProviders(
      <ApprovalBanner
        surface="regular"
        pauseDetails={pause({}, JSON.stringify({ body: '{"url":"https://good.example/\u202Elive"}' }))}
        onDecide={vi.fn()}
      />,
    );
    expect(screen.getByTestId("tool-args-fields-c1")).toHaveTextContent("https://good.example/\\u202Elive");
    for (const view of ["formatted", "raw"]) {
      await userEvent.click(screen.getByTestId(`tool-args-view-${view}-c1`));
      expect(screen.getByTestId("tool-args-c1")).toHaveTextContent("\\u202Elive");
      expect(screen.getByTestId("tool-args-c1").textContent).not.toContain("\u202E");
    }
  });
});
