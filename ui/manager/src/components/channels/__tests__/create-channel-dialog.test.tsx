import { describe, it, expect, vi } from "vitest";
import { screen, fireEvent, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { CreateChannelDialog } from "@/components/channels/create-channel-dialog";

describe("CreateChannelDialog", () => {
  it("renders nothing when open is false", () => {
    const { container } = renderWithProviders(
      <CreateChannelDialog open={false} onOpenChange={vi.fn()} />
    );
    // No dialog rendered
    expect(container.querySelector("[role='dialog']")).toBeNull();
  });

  it("renders dialog when open is true", () => {
    const { container } = renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    expect(container.querySelector("[role='dialog']")).not.toBeNull();
    expect(screen.getByText("Create Channel Integration")).toBeInTheDocument();
  });

  it("shows step 1 with name and channel type fields", () => {
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    expect(screen.getByTestId("create-channel-name")).toBeInTheDocument();
    expect(screen.getByTestId("create-channel-type")).toBeInTheDocument();
    expect(screen.getByText("Name")).toBeInTheDocument();
    expect(screen.getByText("Channel Type")).toBeInTheDocument();
  });

  it("disables Next button when name is empty", () => {
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    const nextBtn = screen.getByTestId("create-channel-next");
    expect(nextBtn).toBeDisabled();
  });

  it("enables Next button when name is entered", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    const nextBtn = screen.getByTestId("create-channel-next");
    expect(nextBtn).not.toBeDisabled();
  });

  it("navigates to step 2 (credentials) when Next is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));

    // Step 2 shows channel ID field
    expect(screen.getByTestId("create-channel-id")).toBeInTheDocument();
    expect(screen.getByText("Slack Channel ID")).toBeInTheDocument();
  });

  it("navigates to step 3 (target) from step 2", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );

    // Step 1: enter name
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));

    // Step 2: enter channel ID
    await user.type(screen.getByTestId("create-channel-id"), "C0123ABC");
    await user.click(screen.getByTestId("create-channel-next"));

    // Step 3: target
    expect(screen.getByTestId("create-target-agent")).toBeInTheDocument();
    expect(screen.getByText("Default Agent ID")).toBeInTheDocument();
  });

  it("shows Back button on step 2", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.getByText("Back")).toBeInTheDocument();
  });

  it("navigates back from step 2 to step 1", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));

    // Click back
    await user.click(screen.getByText("Back"));
    expect(screen.getByTestId("create-channel-name")).toBeInTheDocument();
  });

  it("shows Create Channel button on step 3", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );

    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));
    await user.type(screen.getByTestId("create-channel-id"), "C0123ABC");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.getByTestId("create-channel-submit")).toBeInTheDocument();
    expect(screen.getByText("Create Channel")).toBeInTheDocument();
  });

  it("uses defaultAgentId when provided", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog
        open={true}
        onOpenChange={vi.fn()}
        defaultAgentId="agent-xyz"
      />
    );

    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));
    await user.type(screen.getByTestId("create-channel-id"), "C0123ABC");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.getByTestId("create-target-agent")).toHaveValue("agent-xyz");
  });

  it("shows step progress dots", () => {
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    // 3 step dots
    const dots = document.querySelectorAll(".rounded-full.h-2.w-2");
    expect(dots.length).toBe(3);
  });

  it("shows hint text for channel ID field", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <CreateChannelDialog open={true} onOpenChange={vi.fn()} />
    );
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(
      screen.getByText(
        "Right-click a Slack channel → View channel details → copy the Channel ID"
      )
    ).toBeInTheDocument();
  });
  it("asks a webhook integration for its signing secret instead of Slack credentials", async () => {
    const user = userEvent.setup();
    renderWithProviders(<CreateChannelDialog open={true} onOpenChange={vi.fn()} />);
    await user.type(screen.getByTestId("create-channel-name"), "GitHub events");
    await user.selectOptions(screen.getByTestId("create-channel-type"), "webhook");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.queryByTestId("create-channel-id")).toBeNull();
    expect(screen.getByTestId("create-webhook-scheme")).toBeInTheDocument();
    // The secret is required for a webhook: no secret, no next step.
    expect(screen.getByTestId("create-channel-next")).toBeDisabled();

    fireEvent.change(screen.getByTestId("create-webhook-signing-secret-input"), { target: { value: "${vault:hook}" } });
    expect(screen.getByTestId("create-channel-next")).not.toBeDisabled();
  });

  it("labels the webhook signing-secret field and names the generic-hmac default header", async () => {
    const user = userEvent.setup();
    renderWithProviders(<CreateChannelDialog open={true} onOpenChange={vi.fn()} />);
    await user.type(screen.getByTestId("create-channel-name"), "Hooks");
    await user.selectOptions(screen.getByTestId("create-channel-type"), "webhook");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.getByLabelText("Signing Secret")).toBe(screen.getByTestId("create-webhook-signing-secret-input"));
    await user.selectOptions(screen.getByTestId("create-webhook-scheme"), "generic-hmac");
    const hint = screen.getByTestId("create-webhook-scheme-hint").textContent ?? "";
    expect(hint).toContain("X-Signature");
    expect(hint).not.toContain("below");
  });
});

describe("CreateChannelDialog — Slack workspace ID", () => {
  async function fillIn(user: ReturnType<typeof userEvent.setup>, teamId?: string) {
    await user.type(screen.getByTestId("create-channel-name"), "My Channel");
    await user.click(screen.getByTestId("create-channel-next"));
    await user.type(screen.getByTestId("create-channel-id"), "C0123ABC");
    if (teamId) await user.type(screen.getByTestId("create-channel-workspace-id"), teamId);
    await user.click(screen.getByTestId("create-channel-next"));
    await user.type(screen.getByTestId("create-target-agent"), "agent1");
  }

  it("is optional, and asked for at its field with everything entered kept when the server needs it", async () => {
    const sent: { platformConfig: Record<string, string> }[] = [];
    server.use(
      http.post("*/channelstore/channels", async ({ request }) => {
        const config = (await request.json()) as { platformConfig: Record<string, string> };
        sent.push(config);
        return config.platformConfig.teamId
          ? new HttpResponse(null, { status: 201, headers: { Location: "/channelstore/channels/new1?version=1" } })
          : HttpResponse.json({ error: "SLACK_TEAM_ID_NEEDED", message: "Please enter it as platformConfig.teamId." }, { status: 400 });
      }),
    );
    const onOpenChange = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<CreateChannelDialog open={true} onOpenChange={onOpenChange} />);
    await fillIn(user);
    await user.click(screen.getByTestId("create-channel-submit"));

    expect(await screen.findByTestId("create-channel-workspace-id-needed")).toBeInTheDocument();
    const field = screen.getByTestId("create-channel-workspace-id");
    expect(field).toHaveFocus();
    expect(field).toHaveAttribute("aria-invalid", "true");
    expect(screen.getByTestId("create-channel-id")).toHaveValue("C0123ABC");
    expect(document.body.textContent).not.toContain("platformConfig");
    expect(sent[0]!.platformConfig).not.toHaveProperty("teamId");
    expect(onOpenChange).not.toHaveBeenCalled();

    await user.type(field, "T0123XYZ");
    expect(screen.queryByTestId("create-channel-workspace-id-needed")).toBeNull();
    await user.click(screen.getByTestId("create-channel-next"));
    expect(screen.getByTestId("create-target-agent")).toHaveValue("agent1");
    await user.click(screen.getByTestId("create-channel-submit"));

    await waitFor(() => expect(onOpenChange).toHaveBeenCalledWith(false));
    expect(sent[1]!.platformConfig).toMatchObject({ channelId: "C0123ABC", teamId: "T0123XYZ" });
  });
});
