import type { TFunction } from "i18next";
import { toast } from "sonner";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ApiClientError } from "@eddi/app-kit/lib/api-client";
import { channelErrorMessage, isSlackWorkspaceNeeded, toastChannelWarnings } from "../email-channel-messages";

vi.mock("sonner", () => ({ toast: { info: vi.fn(), warning: vi.fn() } }));

const t = ((_key: string, fallback: string) => fallback) as unknown as TFunction;

describe("refused Slack saves", () => {
  const refused = (code?: string) => new ApiClientError(400, "server text with platformConfig.botToken", "/channelstore/channels", code);

  it("translates the refusal of a workspace or credential that belongs to somebody else", () => {
    const text = channelErrorMessage(refused("SLACK_IDENTITY_NOT_YOURS"), t);
    expect(text).toContain("may not edit");
    expect(text).not.toContain("platformConfig");
  });

  it("keeps the server's text for every other refusal", () => {
    expect(channelErrorMessage(refused(), t)).toContain("server text");
  });

  it("knows the refusal that asks for the workspace ID by its code", () => {
    expect(isSlackWorkspaceNeeded(refused("SLACK_TEAM_ID_NEEDED"))).toBe(true);
    expect(isSlackWorkspaceNeeded(refused())).toBe(false);
    expect(isSlackWorkspaceNeeded(new Error("SLACK_TEAM_ID_NEEDED"))).toBe(false);
  });
});

describe("toastChannelWarnings", () => {
  beforeEach(() => vi.clearAllMocks());

  it("shows where a Slack workspace is taken from as a hint, not as a warning", () => {
    toastChannelWarnings(["slack-workspace-from-token"], t);

    expect(toast.info).toHaveBeenCalledWith(expect.stringContaining("taken from the bot token"), expect.anything());
    expect(toast.warning).not.toHaveBeenCalled();
  });

  it("shows an unconfirmed Slack workspace as a warning", () => {
    toastChannelWarnings(["slack-workspace-unconfirmed"], t);

    expect(toast.warning).toHaveBeenCalledWith(expect.stringContaining("Slack did not confirm"), expect.anything());
    expect(toast.info).not.toHaveBeenCalled();
  });
});
