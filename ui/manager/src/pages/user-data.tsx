import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useSearchParams } from "react-router-dom";
import { NotebookPen, Tags, MessagesSquare, UserRoundSearch } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { useCan } from "@eddi/app-kit/hooks/use-auth";
import { UserMemoryPage } from "./user-memory";
import { PropertiesPage } from "./properties";
import { UserConversationsPage } from "./user-conversations";

const TABS = ["memories", "properties", "conversations"] as const;
type Tab = (typeof TABS)[number];

const TAB_ICONS: Record<Tab, React.ElementType> = {
  memories: NotebookPen,
  properties: Tags,
  conversations: MessagesSquare,
};

const TAB_COLORS: Record<Tab, string> = {
  memories: "text-teal-500",
  properties: "text-indigo-500",
  conversations: "text-blue-500",
};

export function UserDataPage() {
  const { t } = useTranslation();
  const [searchParams, setSearchParams] = useSearchParams();
  // The user-conversations store is admin-only; an eddi-user gets the other two tabs.
  const mayListConversations = useCan("userdata.conversations");
  const tabs = TABS.filter((tab) => tab !== "conversations" || mayListConversations);
  const requestedTab = searchParams.get("tab") as Tab | null;
  const [selectedTab, setActiveTab] = useState<Tab>(
    requestedTab && TABS.includes(requestedTab) ? requestedTab : "memories",
  );
  // Derived on every render, not only at mount: when the permission changes
  // (a refreshed token) the Conversations tab disappears, and its panel must go
  // with it rather than stay mounted without a tab.
  const activeTab: Tab = tabs.includes(selectedTab) ? selectedTab : "memories";

  // One user id for all three tabs, kept in the URL: switching tabs (or
  // reloading) used to drop it and make the admin retype it.
  const userId = searchParams.get("user") ?? "";
  const setUserId = (next: string) =>
    setSearchParams(
      (prev) => {
        const params = new URLSearchParams(prev);
        if (next) params.set("user", next);
        else params.delete("user");
        return params;
      },
      { replace: true },
    );

  const handleTabChange = (tab: Tab) => {
    setActiveTab(tab);
    setSearchParams(
      (prev) => {
        const params = new URLSearchParams(prev);
        params.set("tab", tab);
        return params;
      },
      { replace: true },
    );
  };

  const tabLabels: Record<Tab, string> = {
    memories: t("memories.title", "Memories"),
    properties: t("properties.title", "Properties"),
    conversations: t("userConversations.title", "Conversations"),
  };

  return (
    <div className="space-y-6" data-testid="user-data-page">
      {/* Header */}
      <div>
        <h1 className="flex items-center gap-3 text-2xl font-bold text-foreground">
          <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-violet-500/10">
            <UserRoundSearch className="h-5 w-5 text-violet-500" />
          </div>
          {t("userData.title", "User Data")}
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          {t(
            "userData.subtitle",
            "Manage per-user memories, properties, and conversation bindings",
          )}
        </p>
      </div>

      {/* Tab bar */}
      <div
        className="flex gap-1 rounded-xl border border-border bg-card p-1"
        role="tablist"
        aria-label={t("userData.tabs", "User data sections")}
      >
        {tabs.map((tab) => {
          const Icon = TAB_ICONS[tab];
          const isActive = activeTab === tab;
          return (
            <button
              key={tab}
              role="tab"
              id={`tab-${tab}`}
              // The visible label is hidden on narrow screens, so name the tab.
              aria-label={tabLabels[tab]}
              aria-selected={isActive}
              aria-controls={`panel-${tab}`}
              onClick={() => handleTabChange(tab)}
              className={cn(
                "flex flex-1 items-center justify-center gap-2 rounded-lg px-4 py-2.5 text-sm font-medium transition-all",
                isActive
                  ? "bg-background text-foreground shadow-sm"
                  : "text-muted-foreground hover:text-foreground hover:bg-background/50",
              )}
              data-testid={`tab-${tab}`}
            >
              <Icon
                className={cn("h-4 w-4", isActive ? TAB_COLORS[tab] : "")}
                aria-hidden="true"
              />
              <span className="hidden sm:inline">{tabLabels[tab]}</span>
            </button>
          );
        })}
      </div>

      {/* Tab panels */}
      <div
        role="tabpanel"
        id={`panel-${activeTab}`}
        aria-labelledby={`tab-${activeTab}`}
      >
        {activeTab === "memories" && (
          <UserMemoryPage embedded userId={userId} onUserIdChange={setUserId} />
        )}
        {activeTab === "properties" && (
          <PropertiesPage embedded userId={userId} onUserIdChange={setUserId} />
        )}
        {activeTab === "conversations" && (
          <UserConversationsPage
            embedded
            userId={userId}
            onUserIdChange={setUserId}
          />
        )}
      </div>
    </div>
  );
}
