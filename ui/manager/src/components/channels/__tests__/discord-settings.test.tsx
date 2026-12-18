import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { CreateChannelDialog } from "@/components/channels/create-channel-dialog";
import { DiscordPlatformFields, DiscordSetup } from "@/components/channels/discord-settings";
import { discordConfigProblems, discordInstallUrl, DISCORD_BOT_PERMISSIONS } from "@/lib/discord-channel";
import { platformConfigForType } from "@/lib/channel-platform-config";

const toastMock = vi.hoisted(() => ({ error: vi.fn(), warning: vi.fn(), success: vi.fn() }));
vi.mock("sonner", () => ({ toast: toastMock }));

const APP = "111222333444555666";
const GUILD = "123456789012345678";
const CHANNEL = "987654321098765432";
const KEY = "ab".repeat(32);

const valid = (): Record<string, string> => ({
  applicationId: APP,
  publicKey: KEY,
  connection: "discord-bot",
  allowedGuildIds: GUILD,
  channelId: CHANNEL,
});

describe("discordConfigProblems", () => {
  it("accepts a complete configuration", () => {
    expect(discordConfigProblems(valid())).toEqual([]);
  });

  it("requires allowedGuildIds and fails closed on a malformed list", () => {
    expect(discordConfigProblems({ ...valid(), allowedGuildIds: "" })).toContain("allowedGuildIds");
    expect(discordConfigProblems({ ...valid(), allowedGuildIds: `${GUILD},x` })).toContain("allowedGuildIds");
    expect(discordConfigProblems({ ...valid(), allowedGuildIds: `${GUILD}, 223456789012345678` })).toEqual([]);
  });

  it("checks every id, the key and the command name", () => {
    expect(discordConfigProblems({ ...valid(), applicationId: "123" })).toContain("applicationId");
    expect(discordConfigProblems({ ...valid(), publicKey: "ab" })).toContain("publicKey");
    expect(discordConfigProblems({ ...valid(), channelId: "" })).toContain("channelId");
    expect(discordConfigProblems({ ...valid(), connection: " " })).toContain("connection");
    expect(discordConfigProblems({ ...valid(), commandName: "Eddi" })).toContain("commandName");
    expect(discordConfigProblems({ ...valid(), commandName: "ask-bot" })).toEqual([]);
  });
});

describe("DiscordPlatformFields — required fields and hints", () => {
  it("marks the five mandatory inputs required and leaves the optional ones optional", () => {
    renderWithProviders(<DiscordPlatformFields platformConfig={valid()} onChange={vi.fn()} />);
    for (const key of ["applicationId", "publicKey", "connection", "allowedGuildIds", "channelId"]) {
      expect(screen.getByTestId(`discord-${key}`)).toBeRequired();
      expect(screen.getByTestId(`discord-${key}`)).toHaveAttribute("aria-required", "true");
    }
    for (const key of ["commandName", "hitlApproverUserIds"]) {
      expect(screen.getByTestId(`discord-${key}`)).not.toBeRequired();
      expect(screen.getByTestId(`discord-${key}`)).not.toHaveAttribute("aria-required");
    }
  });

  it("describes every input by its hint, and by its error as well when there is one", () => {
    renderWithProviders(<DiscordPlatformFields platformConfig={{ ...valid(), hitlApproverUserIds: "x" }} onChange={vi.fn()} />);
    const plain = screen.getByTestId("discord-applicationId");
    expect(plain.getAttribute("aria-describedby")).toMatch(/-applicationId-hint$/);
    expect(document.getElementById(plain.getAttribute("aria-describedby") as string)).toHaveTextContent("Application ID");
    const invalid = screen.getByTestId("discord-hitlApproverUserIds");
    const ids = (invalid.getAttribute("aria-describedby") ?? "").split(" ");
    expect(ids).toHaveLength(2);
    expect(document.getElementById(ids[0]!)).toHaveTextContent("Optional, comma-separated");
    expect(document.getElementById(ids[1]!)).toBe(screen.getByTestId("discord-hitlApproverUserIds-invalid"));
  });
});

describe("DiscordPlatformFields — approver user ids", () => {
  const USER = "223456789012345678";

  it("is optional: empty is valid and shows no error", () => {
    expect(discordConfigProblems(valid())).toEqual([]);
    renderWithProviders(<DiscordPlatformFields platformConfig={valid()} onChange={vi.fn()} />);
    expect(screen.getByTestId("discord-hitlApproverUserIds")).toHaveValue("");
    expect(screen.queryByTestId("discord-hitlApproverUserIds-invalid")).not.toBeInTheDocument();
  });

  it("accepts a comma-separated list of snowflakes", () => {
    const config = { ...valid(), hitlApproverUserIds: `${USER}, 323456789012345678` };
    expect(discordConfigProblems(config)).toEqual([]);
    renderWithProviders(<DiscordPlatformFields platformConfig={config} onChange={vi.fn()} />);
    expect(screen.queryByTestId("discord-hitlApproverUserIds-invalid")).not.toBeInTheDocument();
  });

  it("flags a list with one bad entry", () => {
    const config = { ...valid(), hitlApproverUserIds: `${USER},123` };
    expect(discordConfigProblems(config)).toContain("hitlApproverUserIds");
    renderWithProviders(<DiscordPlatformFields platformConfig={config} onChange={vi.fn()} />);
    expect(screen.getByTestId("discord-hitlApproverUserIds-invalid")).toBeInTheDocument();
    expect(screen.getByTestId("discord-hitlApproverUserIds")).toHaveAttribute("aria-invalid", "true");
  });

  it("writes the typed list to the platformConfig key", async () => {
    const onChange = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<DiscordPlatformFields platformConfig={valid()} onChange={onChange} />);
    await user.type(screen.getByTestId("discord-hitlApproverUserIds"), "1");
    expect(onChange).toHaveBeenLastCalledWith({ ...valid(), hitlApproverUserIds: "1" });
  });
});

describe("discordInstallUrl", () => {
  it("asks for the bot and applications.commands scopes and the thread permissions, as a guild install", () => {
    expect(DISCORD_BOT_PERMISSIONS).toBe("309237713920");
    const url = new URL(discordInstallUrl(APP));
    expect(url.origin).toBe("https://discord.com");
    expect(url.searchParams.get("client_id")).toBe(APP);
    expect(url.searchParams.get("scope")).toBe("bot applications.commands");
    expect(url.searchParams.get("permissions")).toBe("309237713920");
    expect(url.searchParams.get("integration_type")).toBe("0");
  });
});

describe("platformConfigForType — discord", () => {
  it("keeps the Discord keys and drops Slack credentials when switching type", () => {
    const next = platformConfigForType("discord", "slack", { channelId: "C1", botToken: "${vault:x}", signingSecret: "${vault:y}" });
    expect(next).toEqual({});
  });
});

describe("CreateChannelDialog — discord", () => {
  beforeEach(() => {
    toastMock.error.mockClear();
  });

  it("creates a discord integration with ids only", async () => {
    let body: Record<string, unknown> | undefined;
    server.use(
      http.post("*/channelstore/channels", async ({ request }) => {
        body = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 201, headers: { Location: "/channelstore/channels/dc1?version=1" } });
      }),
    );
    const user = userEvent.setup();
    const onCreated = vi.fn();
    renderWithProviders(<CreateChannelDialog open onOpenChange={vi.fn()} onCreated={onCreated} />);

    await user.type(screen.getByTestId("create-channel-name"), "Dev community");
    await user.selectOptions(screen.getByTestId("create-channel-type"), "discord");
    await user.click(screen.getByTestId("create-channel-next"));

    expect(screen.getByTestId("create-channel-next")).toBeDisabled();
    await user.type(screen.getByTestId("discord-applicationId"), APP);
    await user.type(screen.getByTestId("discord-publicKey"), KEY);
    await user.type(screen.getByTestId("discord-connection"), "discord-bot");
    await user.type(screen.getByTestId("discord-channelId"), CHANNEL);
    expect(screen.getByTestId("create-channel-next")).toBeDisabled();
    await user.type(screen.getByTestId("discord-allowedGuildIds"), GUILD);
    await user.click(screen.getByTestId("create-channel-next"));

    await user.type(screen.getByTestId("create-target-agent"), "agent1");
    await user.click(screen.getByTestId("create-channel-submit"));

    await waitFor(() => expect(onCreated).toHaveBeenCalledWith("dc1"));
    expect(body?.channelType).toBe("discord");
    expect(body?.platformConfig).toEqual(valid());
  });
});

describe("DiscordSetup", () => {
  beforeEach(() => {
    toastMock.error.mockClear();
    toastMock.success.mockClear();
  });

  it("shows both endpoint URLs and the install link for the application", () => {
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty={false} />);
    expect(screen.getByTestId("discord-interactions-url")).toHaveTextContent(`/integrations/discord/interactions/${APP}`);
    expect(screen.getByTestId("discord-events-url")).toHaveTextContent(`/integrations/discord/events/${APP}`);
    expect(screen.getByTestId("discord-install-link")).toHaveAttribute("href", discordInstallUrl(APP));
  });

  it("registers the command and lists the result per server", async () => {
    let called = "";
    server.use(
      http.post("*/channelstore/discord/:id/commands", ({ params }) => {
        called = String(params.id);
        return HttpResponse.json({
          commandName: "eddi",
          guilds: [
            { guildId: GUILD, status: 201, commandId: "9", error: null },
            { guildId: "223456789012345678", status: 403, commandId: null, error: "Missing access" },
          ],
        });
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty={false} />);
    await user.click(screen.getByTestId("discord-register-commands"));
    await waitFor(() => expect(screen.getByTestId("discord-register-result")).toBeInTheDocument());
    expect(called).toBe("dc1");
    expect(screen.getByTestId("discord-register-223456789012345678")).toHaveTextContent("Missing access");
    expect(toastMock.error).toHaveBeenCalled();
  });

  it("shows no endpoint preview for a malformed application id, and does not throw", () => {
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={{ ...valid(), applicationId: "123/" }} dirty={false} />);
    expect(screen.getByTestId("discord-setup")).toBeInTheDocument();
    expect(screen.queryByTestId("discord-interactions-url")).not.toBeInTheDocument();
    expect(screen.queryByTestId("discord-events-url")).not.toBeInTheDocument();
    expect(screen.queryByTestId("discord-install-link")).not.toBeInTheDocument();
  });

  it("cannot register while there are unsaved edits", () => {
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty />);
    expect(screen.getByTestId("discord-register-commands")).toBeDisabled();
  });

  it("refuses to register from an older version and offers the current one", async () => {
    let registered = false;
    server.use(
      http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(2)),
      http.post("*/channelstore/discord/:id/commands", () => {
        registered = true;
        return HttpResponse.json({ commandName: "eddi", guilds: [] });
      }),
    );
    const open = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty={false} version={1} onOpenVersion={open} />);
    await user.click(screen.getByTestId("discord-register-commands"));
    await waitFor(() => expect(screen.getByTestId("discord-register-stale")).toBeInTheDocument());
    expect(registered).toBe(false);
    await user.click(screen.getByTestId("discord-open-current"));
    expect(open).toHaveBeenCalledWith(2);
  });

  it("sends the displayed version, and a save between the check and the request is refused, not registered", async () => {
    let current = 2;
    let sentVersion: string | null = null;
    server.use(
      http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(current)),
      http.post("*/channelstore/discord/:id/commands", ({ request }) => {
        sentVersion = new URL(request.url).searchParams.get("version");
        // Another admin saved version 3 after the page's own check.
        current = 3;
        return HttpResponse.json({ message: "Version 2 is not the current version" }, { status: 409 });
      }),
    );
    const open = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty={false} version={2} onOpenVersion={open} />);
    await user.click(screen.getByTestId("discord-register-commands"));
    await waitFor(() => expect(screen.getByTestId("discord-register-stale")).toBeInTheDocument());
    expect(sentVersion).toBe("2");
    await user.click(screen.getByTestId("discord-open-current"));
    expect(open).toHaveBeenCalledWith(3);
  });

  it("registers from the current version", async () => {
    let registered = false;
    server.use(
      http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(2)),
      http.post("*/channelstore/discord/:id/commands", () => {
        registered = true;
        return HttpResponse.json({ commandName: "eddi", guilds: [{ guildId: GUILD, status: 201, commandId: "9", error: null }] });
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(<DiscordSetup integrationId="dc1" platformConfig={valid()} dirty={false} version={2} />);
    await user.click(screen.getByTestId("discord-register-commands"));
    await waitFor(() => expect(registered).toBe(true));
    expect(screen.queryByTestId("discord-register-stale")).not.toBeInTheDocument();
  });
});
