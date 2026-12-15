import { describe, it, expect } from "vitest";
import { screen } from "@testing-library/react";
import { MemoryRouter, Routes, Route, useLocation } from "react-router-dom";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";
import { renderAs } from "@eddi/app-kit/test/test-utils";
import { RouteGate } from "../route-gate";

const page = <RouteGate><div data-testid="page">page</div></RouteGate>;
const routes: Array<[string, React.ReactElement]> = [["/manage/*", page]];

describe("RouteGate", () => {
  it("renders the page for a role that may use it", () => {
    renderAs(["eddi-editor"], "/manage/agents", routes);
    expect(screen.getByTestId("page")).toBeInTheDocument();
    expect(screen.queryByTestId("no-access")).not.toBeInTheDocument();
  });

  it("replaces an admin-only page with the no-access page for an editor, naming both roles", () => {
    renderAs(["eddi-editor"], "/manage/gdpr", routes);
    expect(screen.queryByTestId("page")).not.toBeInTheDocument();
    expect(screen.getByTestId("no-access")).toBeInTheDocument();
    const text = screen.getByTestId("no-access-roles").textContent ?? "";
    expect(text).toContain("editor");
    expect(text).toContain("administrator");
  });

  it("shows a viewer no-access on the authoring pages but lets it open the cluster console", () => {
    renderAs(["eddi-viewer"], "/manage/agents", routes);
    expect(screen.getByTestId("no-access")).toBeInTheDocument();
  });

  it("opens the cluster console for a viewer", () => {
    renderAs(["eddi-viewer"], "/manage/coordinator", routes);
    expect(screen.getByTestId("page")).toBeInTheDocument();
  });

  it("explains the guided setup to an editor and points at Quick Create", () => {
    renderAs(["eddi-editor"], "/manage/agents/wizard", routes);
    expect(screen.getByTestId("no-access-guided-setup")).toBeInTheDocument();
    expect(screen.getByTestId("no-access-quick-create")).toHaveAttribute("href", "/manage/agents");
  });

  it("does not offer Quick Create to a role that cannot open the Agents page; it offers the way home", () => {
    renderAs(["eddi-viewer"], "/manage/agents/wizard", routes);
    expect(screen.queryByTestId("no-access-quick-create")).not.toBeInTheDocument();
    expect(screen.getByTestId("no-access-home")).toHaveAttribute("href", "/manage/coordinator");
  });

  it("moves focus to the heading of the no-access page", () => {
    renderAs(["eddi-editor"], "/manage/gdpr", routes);
    expect(screen.getByTestId("no-access-title")).toHaveFocus();
  });

  it("gates a differently spelled path the same way", () => {
    renderAs(["eddi-editor"], "/manage/GDPR", routes);
    expect(screen.getByTestId("no-access")).toBeInTheDocument();
  });

  it("gates a percent-encoded path the router decodes to the same screen", () => {
    renderAs(["eddi-editor"], "/manage/%67dpr", routes);
    expect(screen.queryByTestId("page")).not.toBeInTheDocument();
    expect(screen.getByTestId("no-access")).toBeInTheDocument();
  });

  it("sends a viewer-and-user token (the realistic realm viewer) to the cluster console, not Workforce", () => {
    renderAs(["eddi-viewer", "eddi-user", "default-roles-eddi"], "/manage/gdpr", routes);
    expect(screen.getByTestId("no-access-home")).toHaveAttribute("href", "/manage/coordinator");
    expect(screen.getByTestId("no-access-workforce")).toBeInTheDocument();
  });

  it("re-evaluates the current route when the roles change (a refreshed token)", () => {
    const { rerender } = renderAs(["eddi-editor"], "/manage/gdpr", routes);
    expect(screen.getByTestId("no-access")).toBeInTheDocument();
    rerender(
      <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles: ["eddi-editor", "eddi-admin"] }}>
        <MemoryRouter initialEntries={["/manage/gdpr"]}>
          <Routes>
            <Route path="/manage/*" element={page} />
          </Routes>
        </MemoryRouter>
      </AuthContext.Provider>,
    );
    expect(screen.getByTestId("page")).toBeInTheDocument();
  });

  describe("the /manage entry point", () => {
    function Probe() {
      return <div data-testid="at">{useLocation().pathname}</div>;
    }
    const probed: Array<[string, React.ReactElement]> = [
      ["/manage/*", <RouteGate><Probe /></RouteGate>],
    ];

    it("sends a viewer from /manage to its own home instead of a dead end", () => {
      renderAs(["eddi-viewer", "eddi-user"], "/manage", probed);
      expect(screen.queryByTestId("no-access")).not.toBeInTheDocument();
      expect(screen.getByTestId("at")).toHaveTextContent("/manage/coordinator");
    });

    it("sends an approver from /manage to the approvals inbox", () => {
      renderAs(["eddi-approver", "eddi-user"], "/manage/", probed);
      expect(screen.queryByTestId("no-access")).not.toBeInTheDocument();
      expect(screen.getByTestId("at")).toHaveTextContent("/manage/approvals");
    });

    it("still explains the refusal on any other denied page", () => {
      renderAs(["eddi-viewer", "eddi-user"], "/manage/agents", probed);
      expect(screen.getByTestId("no-access")).toBeInTheDocument();
    });

    it("keeps an editor on the dashboard", () => {
      renderAs(["eddi-editor"], "/manage", probed);
      expect(screen.getByTestId("at")).toHaveTextContent("/manage");
    });
  });

  it("shows nothing different for an admin", () => {
    renderAs(["eddi-admin"], "/manage/agents/wizard", routes);
    expect(screen.getByTestId("page")).toBeInTheDocument();
  });

  it("renders every page with auth off (no gate at all)", async () => {
    const { render } = await import("@testing-library/react");
    const { MemoryRouter, Routes, Route } = await import("react-router-dom");
    render(
      <MemoryRouter initialEntries={["/manage/gdpr"]}>
        <Routes>
          <Route path="/manage/*" element={page} />
        </Routes>
      </MemoryRouter>,
    );
    expect(screen.getByTestId("page")).toBeInTheDocument();
  });
});
