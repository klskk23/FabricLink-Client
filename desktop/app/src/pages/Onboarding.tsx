import { useState, type FormEvent } from "react";
import { useTranslation } from "react-i18next";
import { ArrowLeft, Building2, Eye, EyeOff } from "lucide-react";
import { api } from "../bridge";
import { Button, ErrorText, IconButton, TextField } from "../components/ui";
import { Logo } from "../components/Logo";
import { describeError } from "../lib/errors";
import { useAppState } from "../state/app";
import type { AppError } from "../types";

/** Two steps: the enterprise code, then the VPN username and password. */
export default function Onboarding() {
  const { t } = useTranslation();
  const { reload } = useAppState();
  const [step, setStep] = useState<1 | 2>(1);
  const [code, setCode] = useState("");
  const [count, setCount] = useState(0);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<AppError | null>(null);

  const submitEnterprise = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      setCount(await api.onboardEnterprise(code.trim()));
      setCode(code.trim());
      setStep(2);
    } catch (err) {
      setError(err as AppError);
    } finally {
      setBusy(false);
    }
  };

  const submitCredentials = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await api.onboardCredentials(username.trim(), password);
      // app://state switches to the main window; reload in case it was missed.
      await reload();
    } catch (err) {
      setError(err as AppError);
      setBusy(false);
    }
  };

  const back = () => {
    setStep(1);
    setError(null);
    setPassword("");
  };

  return (
    <main className="flex min-h-full items-center justify-center bg-surface-container p-6">
      <div className="w-full max-w-[400px] rounded-[28px] bg-surface-container-lowest p-8 shadow-sm">
        <div className="mb-6 flex items-center gap-3">
          <Logo className="size-10" />
          <div>
            <p className="text-base font-semibold">{t("onboarding.welcome")}</p>
            <p className="text-xs text-on-surface-variant">{t("onboarding.step", { step, total: 2 })}</p>
          </div>
        </div>

        {step === 1 ? (
          <form onSubmit={submitEnterprise} className="flex flex-col gap-5" noValidate>
            <div>
              <h1 className="text-xl font-semibold">{t("onboarding.enterpriseTitle")}</h1>
              <p className="mt-1 text-sm text-on-surface-variant">{t("onboarding.enterpriseHint")}</p>
            </div>
            <TextField
              label={t("onboarding.enterprise")}
              value={code}
              onChange={(e) => setCode(e.target.value)}
              autoFocus
              autoComplete="organization"
              autoCapitalize="off"
              spellCheck={false}
              error={error ? describeError(t, error) : undefined}
              detail={error?.message}
            />
            <Button type="submit" size="lg" className="self-end" busy={busy} disabled={busy || !code.trim()}>
              {busy ? t("onboarding.checking") : t("onboarding.next")}
            </Button>
          </form>
        ) : (
          <form onSubmit={submitCredentials} className="flex flex-col gap-5" noValidate>
            <div>
              <h1 className="text-xl font-semibold">{t("onboarding.accountTitle")}</h1>
              <p className="mt-2 inline-flex items-center gap-2 rounded-lg bg-secondary-container px-3 py-1.5 text-sm text-on-secondary-container" data-testid="enterprise-summary">
                <Building2 className="size-4" aria-hidden="true" />
                {t("onboarding.enterpriseSummary", { enterprise: code, count })}
              </p>
            </div>
            <TextField
              label={t("onboarding.username")}
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              autoFocus
              autoComplete="username"
              autoCapitalize="off"
              spellCheck={false}
            />
            <TextField
              label={t("onboarding.password")}
              type={showPassword ? "text" : "password"}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete="current-password"
              trailing={
                <IconButton
                  label={showPassword ? t("onboarding.hidePassword") : t("onboarding.showPassword")}
                  aria-pressed={showPassword}
                  onClick={() => setShowPassword((v) => !v)}
                >
                  {showPassword ? <EyeOff aria-hidden="true" /> : <Eye aria-hidden="true" />}
                </IconButton>
              }
            />
            <ErrorText title={error?.message}>{error ? describeError(t, error) : null}</ErrorText>
            <div className="flex items-center justify-between gap-3">
              <Button variant="text" onClick={back} disabled={busy}>
                <ArrowLeft aria-hidden="true" />
                {t("common.back")}
              </Button>
              <Button type="submit" size="lg" busy={busy} disabled={busy || !username.trim() || !password}>
                {busy ? t("onboarding.signingIn") : t("onboarding.finish")}
              </Button>
            </div>
          </form>
        )}
      </div>
    </main>
  );
}
