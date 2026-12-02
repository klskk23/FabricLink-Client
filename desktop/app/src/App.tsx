import { useCallback, useState, type ComponentType } from "react";
import { useTranslation } from "react-i18next";
import { Activity, AlertTriangle, LoaderCircle, ScrollText, Settings as SettingsIcon, Shield } from "lucide-react";
import { AppProvider, inUseByOther, useAppState, useView } from "./state/app";
import { Button } from "./components/ui";
import { ConnectConflictDialog } from "./components/ConnectConflict";
import { Logo } from "./components/Logo";
import { UpdateBanner } from "./components/Update";
import { describeError } from "./lib/errors";
import { cn } from "./lib/utils";
import Onboarding from "./pages/Onboarding";
import ConnectionPage from "./pages/Connection";
import DiagnosticsPage from "./pages/Diagnostics";
import LogsPage from "./pages/Logs";
import SettingsPage from "./pages/Settings";
import type { StatusView } from "./types";

export default function App() {
  return (
    <AppProvider>
      <Root />
    </AppProvider>
  );
}

function Root() {
  const { t } = useTranslation();
  const { view, loadError, reload } = useAppState();
  if (!view) {
    return (
      <div className="flex h-full flex-col items-center justify-center gap-4 p-8 text-center">
        <Logo className="size-12" />
        {loadError ? (
          <>
            <p role="alert" className="max-w-sm text-on-surface-variant">
              {describeError(t, loadError)}
            </p>
            <Button onClick={() => void reload()}>{t("common.retry")}</Button>
          </>
        ) : (
          <p role="status" className="flex items-center gap-2 text-on-surface-variant">
            <LoaderCircle className="size-4 animate-spin" aria-hidden="true" />
            {t("app.loading")}
          </p>
        )}
      </div>
    );
  }
  return view.onboarded ? <Shell /> : <Onboarding />;
}

type PageId = "connection" | "diagnostics" | "logs" | "settings";

const PAGES: { id: PageId; icon: ComponentType<{ className?: string }>; Component: ComponentType<{ active: boolean }> }[] = [
  { id: "connection", icon: Shield, Component: ConnectionPage },
  { id: "diagnostics", icon: Activity, Component: DiagnosticsPage },
  { id: "logs", icon: ScrollText, Component: LogsPage },
  { id: "settings", icon: SettingsIcon, Component: SettingsPage },
];

function statusDot(s: StatusView): string | null {
  if (inUseByOther(s)) return "bg-outline";
  switch (s.state) {
    case "connected":
      return "bg-success";
    case "connecting":
    case "reconnecting":
    case "disconnecting":
      return "bg-warning";
    case "failed":
      return s.owner && !s.is_owner ? null : "bg-error";
    default:
      return null;
  }
}

function Shell() {
  const { t } = useTranslation();
  const { status } = useAppState();
  const [page, setPage] = useState<PageId>("connection");
  // Pages stay mounted once visited so running tests and scroll positions survive.
  const [visited, setVisited] = useState<Set<PageId>>(() => new Set(["connection"]));
  const go = (id: PageId) => {
    setPage(id);
    setVisited((v) => (v.has(id) ? v : new Set(v).add(id)));
  };
  const dot = statusDot(status);
  const showConnection = useCallback(() => setPage("connection"), []);

  return (
    <div className="flex h-full">
      <ConnectConflictDialog onShow={showConnection} />
      <nav aria-label={t("nav.label")} className="flex w-[88px] shrink-0 flex-col items-center gap-3 bg-surface-container py-4">
        <Logo className="mb-3 size-9" />
        {PAGES.map(({ id, icon: Icon }) => {
          const active = page === id;
          return (
            <button
              key={id}
              type="button"
              aria-current={active ? "page" : undefined}
              onClick={() => go(id)}
              className="group flex w-full flex-col items-center gap-1 text-xs font-medium text-on-surface-variant aria-[current=page]:text-on-surface"
            >
              <span
                className={cn(
                  "state-layer relative flex h-8 w-14 items-center justify-center rounded-full transition-colors",
                  active && "bg-secondary-container text-on-secondary-container",
                )}
              >
                <Icon className="size-5" aria-hidden="true" />
                {id === "connection" && dot && (
                  <span aria-hidden="true" className={cn("absolute top-1 right-3 size-2 rounded-full ring-2 ring-surface-container", dot)} />
                )}
              </span>
              {t(`nav.${id}`)}
            </button>
          );
        })}
      </nav>
      <div className="flex min-w-0 flex-1 flex-col">
        <ServiceBanner />
        <UpdateBanner />
        {PAGES.map(({ id, Component }) =>
          visited.has(id) ? (
            <div key={id} hidden={page !== id} className="min-h-0 flex-1" data-page={id}>
              <Component active={page === id} />
            </div>
          ) : null,
        )}
      </div>
    </div>
  );
}

function ServiceBanner() {
  const { t } = useTranslation();
  const view = useView();
  if (view.service_up) return null;
  const code = view.service_error?.code;
  const text =
    code === "forbidden"
      ? t("service.forbidden")
      : code === "service_version"
        ? t("service.version")
        : code
          ? t("service.unavailable")
          : t("service.starting");
  return (
    <div
      role={code ? "alert" : "status"}
      data-testid="service-banner"
      title={view.service_error?.message}
      className={cn(
        "flex items-center gap-3 px-5 py-2.5 text-[13px]",
        code ? "bg-warning-container text-on-warning-container" : "bg-surface-container-high text-on-surface-variant",
      )}
    >
      {code ? <AlertTriangle className="size-4 shrink-0" aria-hidden="true" /> : <LoaderCircle className="size-4 shrink-0 animate-spin" aria-hidden="true" />}
      <span>{text}</span>
    </div>
  );
}
