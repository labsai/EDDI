import { describe, expect, it } from "vitest";
import { render, screen, within } from "@testing-library/react";
import { createInstance } from "i18next";
import { I18nextProvider, initReactI18next } from "react-i18next";
import type { ReactNode } from "react";
import type { SharedTaskList, TaskItem } from "@eddi/core/groups";
import { TEAM_ENGLISH } from "./i18n";
import { PersistedTaskBoard } from "./task-board";

const i18n = createInstance();
void i18n.use(initReactI18next).init({
  lng: "en",
  resources: { en: { translation: TEAM_ENGLISH } },
  interpolation: { escapeValue: false },
});
const wrap = (ui: ReactNode) => render(<I18nextProvider i18n={i18n}>{ui}</I18nextProvider>);

/** A task as SharedTaskList serialises it. */
const task = (id: string, over: Partial<TaskItem>): TaskItem => ({
  id,
  subject: `Task ${id}`,
  description: "",
  status: "PENDING",
  assignedAgentId: "a1",
  assignedDisplayName: "Ana",
  dependsOnIds: [],
  result: null,
  verificationNote: null,
  verified: false,
  priority: 0,
  createdAt: "2026-11-01T10:00:00Z",
  completedAt: null,
  ...over,
});

const column = (key: string) => screen.getByTestId(`task-column-${key}`);

/**
 * A reviewer's RETRY stores its feedback in verificationNote with verified=false
 * (SharedTaskList.resetFromAnyToAssigned), and every later step keeps the note.
 * The column a persisted task lands in follows its status.
 */
describe("PersistedTaskBoard: a task sent back for rework", () => {
  const feedback = "Rejected by human reviewer";

  it.each([
    ["ASSIGNED", "pending"],
    ["IN_PROGRESS", "in-progress"],
    ["AWAITING_APPROVAL", "awaiting-approval"],
    ["COMPLETED", "completed"],
  ] as const)("sits in its own column while %s, not under Verified", (status, columnKey) => {
    const list: SharedTaskList = { tasks: [task("t1", { status, verificationNote: feedback, verified: false })] };
    wrap(<PersistedTaskBoard taskList={list} />);
    expect(within(column(columnKey)).getByTestId("task-card-t1")).toBeInTheDocument();
    expect(within(column("verified")).queryByTestId("task-card-t1")).toBeNull();
  });

  it("still shows a verified task, and a task that failed verification, under Verified", () => {
    const list: SharedTaskList = {
      tasks: [
        task("ok", { status: "VERIFIED", verified: true, verificationNote: "Looks right" }),
        task("no", { status: "FAILED", verified: false, verificationNote: "Numbers do not add up" }),
      ],
    };
    wrap(<PersistedTaskBoard taskList={list} />);
    expect(within(column("verified")).getByTestId("task-card-ok")).toBeInTheDocument();
    expect(within(column("verified")).getByTestId("task-card-no")).toBeInTheDocument();
  });
});
