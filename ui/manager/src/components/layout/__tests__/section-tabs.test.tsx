import { beforeEach, describe, expect, it } from "vitest";
import { screen } from "@testing-library/react";
import { renderAs } from "@eddi/app-kit/test/test-utils";
import { Sidebar } from "@/components/layout/sidebar";
import { SectionTabs } from "@/components/layout/section-tabs";
import { useSectionTabs } from "@/components/layout/use-section-tabs";

function Strip() {
  const data = useSectionTabs();
  return data && <SectionTabs {...data} />;
}

/** Sidebar and tab strip together, as the layout shows them on `path`. */
function at(roles: string[], path: string) {
  return renderAs(roles, path, [
    [
      "*",
      <>
        <Sidebar collapsed={false} onToggle={() => {}} />
        <Strip />
      </>,
    ],
  ]);
}

const nav = () => screen.getByTestId("sidebar");
const link = (id: string) => screen.queryByTestId(`nav-${id}`);
const tabs = () => screen.queryByTestId("section-tabs");

describe("sidebar entries with tabs", () => {
  beforeEach(() => {
    localStorage.clear();
    localStorage.setItem("eddi-sidebar-sections", JSON.stringify({ v: 2, collapsed: [] }));
  });

  it("shows both tabs to an admin, with the current one marked", () => {
    at(["eddi-admin"], "/manage/capabilities");

    const links = [...tabs()!.querySelectorAll("a")];
    expect(links.map((a) => a.getAttribute("href"))).toEqual([
      "/manage/agents",
      "/manage/capabilities",
    ]);
    expect(links[1]).toHaveAttribute("aria-current", "page");
    expect(links[0]).not.toHaveAttribute("aria-current");
    expect(link("agents")).toHaveAttribute("aria-current", "page");
  });

  it("has no strip on a detail route, and keeps the entry active", () => {
    at(["eddi-admin"], "/manage/workflowview/w1");

    expect(tabs()).not.toBeInTheDocument();
    expect(link("building-blocks")).toHaveAttribute("aria-current", "page");
  });

  it("links an editor to Model prices, the only tab of Usage & costs they may open", () => {
    at(["eddi-editor"], "/manage/model-prices");

    expect(link("usage")).toHaveAttribute("href", "/manage/model-prices");
    expect(tabs()).not.toBeInTheDocument();
  });

  it("offers an admin Privacy as a tab beside User data", () => {
    at(["eddi-admin"], "/manage/userdata");

    expect(screen.getByTestId("section-tab-gdpr")).toHaveAttribute("href", "/manage/gdpr");
  });

  it("does not offer Privacy to a plain user who reaches their own data", () => {
    at(["eddi-user"], "/manage/userdata");

    expect(link("user-data")).toHaveAttribute("href", "/manage/userdata");
    expect(tabs()).not.toBeInTheDocument();
  });

  it("offers Updates to a viewer but not to an approver, who cannot read the update check", () => {
    at(["eddi-approver"], "/manage/approvals");
    expect(link("updates")).not.toBeInTheDocument();
  });

  it("offers Updates to an approver who is also a user", () => {
    at(["eddi-approver", "eddi-user"], "/manage/approvals");
    expect(link("updates")).toBeInTheDocument();
  });

  it("offers a viewer Cluster but not Quotas", () => {
    at(["eddi-viewer"], "/manage/coordinator");

    expect(link("cluster")).toHaveAttribute("aria-current", "page");
    expect(link("usage")).not.toBeInTheDocument();
    const system = [...nav().querySelectorAll("#sidebar-section-system a")].map((l) => l.getAttribute("href"));
    // Updates has no role restriction, so it sits beside Cluster.
    expect(system).toEqual(["/manage/coordinator", "/manage/updates"]);
  });
});
