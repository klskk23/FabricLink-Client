import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { LogOut } from "lucide-react";
import { api } from "../bridge";
import { Button, Card, CardTitle, ConfirmDialog, ErrorText, Switch } from "../components/ui";
import { Page } from "../components/Page";
import { describeError } from "../lib/errors";
import { useAppState, useView } from "../state/app";
import type { AppError } from "../types";

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-6 border-t border-outline-variant py-2.5 first:border-0">
      <dt className="text-sm text-on-surface-variant">{label}</dt>
      <dd className="min-w-0 truncate text-right text-sm font-medium">{children}</dd>
    </div>
  );
}

export default function SettingsPage() {
  const { t } = useTranslation();
  const view = useView();
  const { reload } = useAppState();
  const switchId = useId();
  const [autoPending, setAutoPending] = useState<boolean | null>(null);
  const [autoError, setAutoError] = useState<AppError | null>(null);
  const [confirm, setConfirm] = useState(false);
  const [signingOut, setSigningOut] = useState(false);
  const [signOutError, setSignOutError] = useState<AppError | null>(null);

  const setAuto = async (enabled: boolean) => {
    setAutoPending(enabled);
    setAutoError(null);
    try {
      await api.setAutoConnect(enabled);
    } catch (e) {
      setAutoError(e as AppError);
    } finally {
      setAutoPending(null);
    }
  };

  const signOut = async () => {
    setSigningOut(true);
    setSignOutError(null);
    try {
      await api.logout();
      setConfirm(false);
      // app://state brings back onboarding; reload in case it was missed.
      await reload();
    } catch (e) {
      setSignOutError(e as AppError);
    } finally {
      setSigningOut(false);
    }
  };

  const live = view.nodes.filter((n) => !n.offline).length;

  return (
    <Page title={t("nav.settings")}>
      <Card aria-labelledby="settings-account">
        <CardTitle id="settings-account" className="mb-2">
          {t("settings.account")}
        </CardTitle>
        <dl>
          <Row label={t("settings.enterprise")}>
            {view.enterprise} <span className="font-normal text-on-surface-variant">· {t("servers.count", { count: live })}</span>
          </Row>
          <Row label={t("settings.username")}>{view.username}</Row>
        </dl>
        <div className="mt-3 flex items-center justify-between gap-4 border-t border-outline-variant pt-4">
          <p className="text-xs text-on-surface-variant">{t("settings.signOutHint")}</p>
          <Button variant="outlined" className="border-error text-error" onClick={() => setConfirm(true)}>
            <LogOut aria-hidden="true" />
            {t("settings.signOut")}
          </Button>
        </div>
      </Card>

      <Card aria-labelledby="settings-connection">
        <CardTitle id="settings-connection" className="mb-3">
          {t("settings.connection")}
        </CardTitle>
        <div className="flex items-center justify-between gap-6">
          <div>
            <label htmlFor={switchId} className="text-sm font-medium">
              {t("settings.autoConnect")}
            </label>
            <p id={`${switchId}-hint`} className="text-xs text-on-surface-variant">
              {t("settings.autoConnectHint")}
            </p>
          </div>
          <Switch
            id={switchId}
            aria-describedby={`${switchId}-hint`}
            checked={autoPending ?? view.auto_connect}
            disabled={autoPending !== null}
            onCheckedChange={(v) => void setAuto(v)}
          />
        </div>
        <ErrorText className="mt-2" title={autoError?.message}>
          {autoError ? describeError(t, autoError) : null}
        </ErrorText>
      </Card>

      <Card aria-labelledby="settings-language">
        <CardTitle id="settings-language" className="mb-2">
          {t("settings.language")}
        </CardTitle>
        <p className="text-sm font-medium">{t("settings.languageValue")}</p>
        <p className="text-xs text-on-surface-variant">{t("settings.languageHint")}</p>
      </Card>

      <Card aria-labelledby="settings-about">
        <CardTitle id="settings-about" className="mb-2">
          {t("settings.about")}
        </CardTitle>
        <dl>
          <Row label={t("settings.version")}>
            <span className="font-mono" data-testid="version">
              FabricLink {view.version}
            </span>
          </Row>
          <Row label={t("settings.server")}>
            <span className="font-mono">{view.server}</span>
          </Row>
        </dl>
      </Card>

      <ConfirmDialog
        open={confirm}
        onOpenChange={(o) => {
          if (!signingOut) {
            setConfirm(o);
            setSignOutError(null);
          }
        }}
        title={t("settings.signOutTitle")}
        description={t("settings.signOutMessage")}
        confirmLabel={signingOut ? t("settings.signingOut") : t("settings.signOutConfirm")}
        cancelLabel={t("common.cancel")}
        onConfirm={() => void signOut()}
        busy={signingOut}
        error={signOutError ? describeError(t, signOutError) : undefined}
      />
    </Page>
  );
}
