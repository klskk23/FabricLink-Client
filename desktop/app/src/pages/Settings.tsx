import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Eye, EyeOff, LogOut, RefreshCw, UserRoundPen } from "lucide-react";
import { api, toAppError } from "../bridge";
import { Button, Card, CardTitle, ConfirmDialog, ErrorText, IconButton, Switch, TextField } from "../components/ui";
import { Page } from "../components/Page";
import { UpdateDialog, describeUpdateError } from "../components/Update";
import { describeError } from "../lib/errors";
import { useAppState, useView } from "../state/app";
import type { AppError, UpdateInfo } from "../types";

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-6 border-t border-outline-variant py-2.5 first:border-0">
      <dt className="text-sm text-on-surface-variant">{label}</dt>
      <dd className="min-w-0 truncate text-right text-sm font-medium">{children}</dd>
    </div>
  );
}

/**
 * Switches the VPN account (username and password) without leaving the
 * enterprise; a connected tunnel of this user is reconnected with it.
 */
function SwitchAccountDialog({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  const { view, status } = useAppState();
  // Mounted on opening, so the fields start from the current account.
  const [username, setUsername] = useState(view?.username ?? "");
  const [password, setPassword] = useState("");
  const [show, setShow] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<AppError | null>(null);
  const reconnect = status.is_owner && ["connecting", "connected", "reconnecting"].includes(status.state);

  const save = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.switchAccount(username.trim(), password);
      setBusy(false);
      onClose();
    } catch (e) {
      setError(toAppError(e));
      setBusy(false);
    }
  };
  return (
    <ConfirmDialog
      open
      onOpenChange={(o) => !o && !busy && onClose()}
      title={t("settings.switchTitle")}
      description={reconnect ? `${t("settings.switchMessage")} ${t("settings.switchReconnect")}` : t("settings.switchMessage")}
      confirmLabel={busy ? t("settings.switching") : reconnect ? t("settings.switchSaveReconnect") : t("settings.switchSave")}
      cancelLabel={t("common.cancel")}
      confirmVariant="filled"
      busy={busy}
      error={error ? describeError(t, error) : undefined}
      confirmDisabled={!username.trim() || !password}
      onConfirm={() => void save()}
    >
      <div className="mt-4 flex flex-col gap-4">
        <TextField label={t("onboarding.username")} value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" disabled={busy} />
        <TextField
          label={t("onboarding.password")}
          type={show ? "text" : "password"}
          value={password}
          onChange={(e) => setPassword(e.target.value)}
          autoComplete="current-password"
          disabled={busy}
          trailing={
            <IconButton label={show ? t("onboarding.hidePassword") : t("onboarding.showPassword")} aria-pressed={show} onClick={() => setShow((v) => !v)}>
              {show ? <EyeOff aria-hidden="true" /> : <Eye aria-hidden="true" />}
            </IconButton>
          }
        />
      </div>
    </ConfirmDialog>
  );
}

/** "Check for updates" with its outcome; only an explanation in builds without updates. */
function UpdateCheck() {
  const { t } = useTranslation();
  const view = useView();
  const [checking, setChecking] = useState(false);
  const [result, setResult] = useState<{ found: UpdateInfo | null } | null>(null);
  const [error, setError] = useState<AppError | null>(null);
  const [dialog, setDialog] = useState(false);

  if (!view.updates_enabled) {
    return (
      <p className="mt-3 border-t border-outline-variant pt-4 text-xs text-on-surface-variant" data-testid="update-status">
        {t("settings.updatesDisabled")}
      </p>
    );
  }

  const check = async () => {
    setChecking(true);
    setError(null);
    try {
      setResult({ found: await api.checkUpdate() });
    } catch (e) {
      setResult(null);
      setError(toAppError(e));
    } finally {
      setChecking(false);
    }
  };

  // The latest check's answer, else what the periodic check found.
  const found = result ? result.found : view.update;
  return (
    <div className="mt-3 flex items-center justify-between gap-4 border-t border-outline-variant pt-4">
      <div className="min-w-0 text-xs" aria-live="polite" data-testid="update-status">
        {error ? (
          <ErrorText title={error.message}>{describeUpdateError(t, error)}</ErrorText>
        ) : found ? (
          <span className="text-sm font-medium">{t("updates.available", { version: found.version })}</span>
        ) : result ? (
          <span className="text-sm">{t("settings.upToDate")}</span>
        ) : (
          <span className="text-on-surface-variant">{t("settings.autoCheckHint")}</span>
        )}
      </div>
      <div className="flex shrink-0 gap-2">
        {found && !checking && (
          <Button size="sm" onClick={() => setDialog(true)}>
            {t("updates.update")}
          </Button>
        )}
        <Button variant="outlined" size="sm" busy={checking} disabled={checking} onClick={() => void check()}>
          {!checking && <RefreshCw aria-hidden="true" />}
          {checking ? t("settings.checking") : t("settings.checkUpdates")}
        </Button>
      </div>
      {found && <UpdateDialog update={found} open={dialog} onOpenChange={setDialog} />}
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

  const [switching, setSwitching] = useState(false);
  const live = view.nodes.filter((n) => !n.offline).length;

  return (
    <>
      <div className="h-full">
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
              <p className="text-xs text-on-surface-variant">{t("settings.switchHint")}</p>
              <Button variant="outlined" onClick={() => setSwitching(true)}>
                <UserRoundPen aria-hidden="true" />
                {t("settings.switchAccount")}
              </Button>
            </div>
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
            </dl>
            <UpdateCheck />
          </Card>

          {switching && <SwitchAccountDialog onClose={() => setSwitching(false)} />}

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
      </div>
    </>
  );
}
