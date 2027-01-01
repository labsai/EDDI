/**
 * Templates and pinned teams an older version saved without a name: counted,
 * asked about, and only then added or removed.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { toast } from "sonner";
import { act, screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { setSessionPrincipal } from "@eddi/app-kit/lib/personal-storage";
import { TemplatesPanel } from "@/components/workforce/templates-panel";
import { OlderWorkNotice } from "@/components/workforce/older-work-notice";
import { usePinnedGroups } from "@/hooks/use-pinned-groups";

vi.mock("sonner", () => ({ toast: { success: vi.fn(), error: vi.fn(), info: vi.fn() } }));

const template = (id: string, name: string) => ({
  id, name, description: "", style: "DEBATE", members: [{ displayName: "Ana", role: "lead" }], maxRounds: 2, createdAt: "2026-01-01T00:00:00Z",
});
const put = (key: string, value: unknown) => localStorage.setItem(key, typeof value === "string" ? value : JSON.stringify(value));
const get = (key: string) => JSON.parse(localStorage.getItem(key) ?? "null") as unknown;

function Pins() {
  return <output data-testid="pins">{[...usePinnedGroups().pinned].join(",")}</output>;
}
const show = () =>
  renderWithProviders(
    <>
      <TemplatesPanel onUseTemplate={vi.fn()} />
      <Pins />
    </>,
  );

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  setSessionPrincipal("alice");
});
afterEach(() => {
  vi.restoreAllMocks();
  vi.clearAllMocks();
  act(() => setSessionPrincipal(null));
});

describe("older saved work", () => {
  it("is only counted until the person chooses, and leaving it open changes nothing", () => {
    put("workforce-templates", [template("t1", "Payroll cuts"), template("t2", "Retro")]);
    put("workforce-pinned-groups", ["g1"]);
    put("workforce-templates:alice", [template("own", "Mine")]);
    const { unmount } = show();
    expect(screen.getByTestId("older-work-notice")).toHaveTextContent(
      "2 templates and 1 pinned agent team were saved in this browser before saved items were kept per person. Are they yours?",
    );
    expect(document.body).not.toHaveTextContent("Payroll cuts");
    expect(screen.getByTestId("pins")).toBeEmptyDOMElement();
    expect(screen.getByText("Mine")).toBeInTheDocument();
    unmount();
    show();
    expect(screen.getByTestId("older-work-notice")).toBeInTheDocument();
    expect(get("workforce-templates")).toHaveLength(2);
  });

  it("is added to the person's own without duplicates or overwriting", async () => {
    put("workforce-templates", [template("t1", "Old one"), template("both", "Old version")]);
    put("workforce-pinned-groups", ["g1", "g2"]);
    put("workforce-templates:alice", [template("both", "My version")]);
    put("workforce-pinned-groups:alice", ["g2", "g3"]);
    show();
    await userEvent.click(screen.getByTestId("older-work-add"));
    expect(get("workforce-templates:alice")).toMatchObject([{ id: "both", name: "My version" }, { id: "t1", name: "Old one" }]);
    expect(get("workforce-pinned-groups:alice")).toEqual(["g2", "g3", "g1"]);
    expect(localStorage.getItem("workforce-templates")).toBeNull();
    expect(localStorage.getItem("workforce-pinned-groups")).toBeNull();
    // At once, on the page that is open.
    expect(screen.getByText("Old one")).toBeInTheDocument();
    expect(screen.getByTestId("pins")).toHaveTextContent("g2,g3,g1");
    expect(screen.queryByTestId("older-work-notice")).toBeNull();
  });

  it("is removed only after the confirmation, and the person's own stays", async () => {
    put("workforce-pinned-groups", ["g1"]);
    put("workforce-pinned-groups:alice", ["g3"]);
    renderWithProviders(<OlderWorkNotice />);
    expect(screen.getByTestId("older-work-notice")).toHaveTextContent("1 pinned agent team was saved");
    await userEvent.click(screen.getByTestId("older-work-remove"));
    const dialog = await screen.findByRole("dialog");
    expect(get("workforce-pinned-groups")).toEqual(["g1"]);
    await userEvent.click(within(dialog).getByTestId("alert-dialog-confirm"));
    expect(localStorage.getItem("workforce-pinned-groups")).toBeNull();
    expect(get("workforce-pinned-groups:alice")).toEqual(["g3"]);
    expect(screen.queryByTestId("older-work-notice")).toBeNull();
  });

  it.each(["{not json", "null", "{}", "7", "[]", '[null, 3, {"id":"x"}, {"id":"y","name":"n","style":"DEBATE","members":[null]}]'])(
    "does not break the page or ask when it is unreadable: %s",
    (raw) => {
      put("workforce-templates", raw);
      put("workforce-pinned-groups", raw.startsWith("[null") ? "[null, 3]" : raw);
      show();
      expect(screen.queryByTestId("older-work-notice")).toBeNull();
      expect(screen.getByText(/Save an agent team as a template/)).toBeInTheDocument();
    },
  );

  it("adds the readable items when others are not", async () => {
    put("workforce-templates", [null, template("t1", "Good"), { id: "broken" }]);
    show();
    expect(screen.getByTestId("older-work-notice")).toHaveTextContent("1 template was saved");
    await userEvent.click(screen.getByTestId("older-work-add"));
    expect(get("workforce-templates:alice")).toMatchObject([{ id: "t1" }]);
  });

  it("is kept when the browser cannot store it", async () => {
    put("workforce-templates", [template("t1", "Old one")]);
    show();
    vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("full", "QuotaExceededError");
    });
    await userEvent.click(screen.getByTestId("older-work-add"));
    expect(get("workforce-templates")).toHaveLength(1);
    expect(screen.getByTestId("older-work-notice")).toBeInTheDocument();
  });

  it.each(["add", "remove"])("%s touches nothing when more was saved since the question was asked, and asks again", async (action) => {
    put("workforce-templates", [template("t1", "Old one")]);
    show();
    const more = [template("t1", "Old one"), template("t2", "Later")];
    if (action === "remove") {
      await userEvent.click(screen.getByTestId("older-work-remove"));
      put("workforce-templates", more);
      await userEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    } else {
      put("workforce-templates", more);
      await userEvent.click(screen.getByTestId("older-work-add"));
    }
    expect(get("workforce-templates")).toEqual(more);
    expect(get("workforce-templates:alice")).toBeNull();
    expect(toast.success).not.toHaveBeenCalled();
    expect(toast.info).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("dialog")).toBeNull();
    expect(screen.getByTestId("older-work-notice")).toHaveTextContent("2 templates");
  });

  it.each(["add", "remove"])("%s says so when the items are already gone", async (action) => {
    put("workforce-pinned-groups", ["g1"]);
    show();
    localStorage.removeItem("workforce-pinned-groups");
    await userEvent.click(screen.getByTestId(`older-work-${action}`));
    if (action === "remove") await userEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    expect(toast.success).not.toHaveBeenCalled();
    expect(toast.info).toHaveBeenCalledTimes(1);
    expect(screen.queryByTestId("older-work-notice")).toBeNull();
  });

  it.each(["add", "remove"])("%s keeps a pin an older tab saves while it is carried out", async (action) => {
    put("workforce-pinned-groups", ["g1"]);
    show();
    if (action === "remove") await userEvent.click(screen.getByTestId("older-work-remove"));
    // The older tab writes right after the comparison read the entry.
    const read = Storage.prototype.getItem;
    let late = false;
    vi.spyOn(Storage.prototype, "getItem").mockImplementation(function (this: Storage, key: string) {
      const value = read.call(this, key);
      if (!late && key === "workforce-pinned-groups") {
        late = true;
        put(key, ["g1", "g2"]);
      }
      return value;
    });
    await userEvent.click(screen.getByTestId(action === "add" ? "older-work-add" : "alert-dialog-confirm"));
    expect(get("workforce-pinned-groups")).toEqual(["g2"]);
    expect(screen.getByTestId("older-work-notice")).toHaveTextContent("1 pinned agent team");
  });

  it.each(["add", "remove"])("%s leaves what it did not count", async (action) => {
    put("workforce-templates", "{not json");
    put("workforce-pinned-groups", ["g1", 7]);
    show();
    await userEvent.click(screen.getByTestId(`older-work-${action}`));
    if (action === "remove") await userEvent.click(await screen.findByTestId("alert-dialog-confirm"));
    expect(localStorage.getItem("workforce-templates")).toBe("{not json");
    expect(get("workforce-pinned-groups")).toEqual([7]);
    expect(screen.queryByTestId("older-work-notice")).toBeNull();
  });

  it("is taken over without a question where authentication is off", () => {
    setSessionPrincipal(null);
    put("workforce-templates", [template("t1", "Old one")]);
    put("workforce-pinned-groups", ["g1"]);
    show();
    expect(screen.getByText("Old one")).toBeInTheDocument();
    expect(screen.getByTestId("pins")).toHaveTextContent("g1");
    expect(screen.queryByTestId("older-work-notice")).toBeNull();
    expect(localStorage.getItem("workforce-templates")).toBeNull();
  });
});
