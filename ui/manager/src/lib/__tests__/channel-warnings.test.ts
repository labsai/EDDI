import type { TFunction } from "i18next";
import { toast } from "sonner";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { toastChannelWarnings } from "../email-channel-messages";

vi.mock("sonner", () => ({ toast: { info: vi.fn(), warning: vi.fn() } }));

const t = ((_key: string, fallback: string) => fallback) as unknown as TFunction;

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
