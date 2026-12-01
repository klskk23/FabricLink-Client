import i18n from "i18next";
import { initReactI18next } from "react-i18next";
import en from "./locales/en.json";
import zhCN from "./locales/zh-CN.json";

/** The UI follows the system language: Chinese for zh*, else English. */
export function systemLanguage(lang: string | undefined): "zh-CN" | "en" {
  return lang?.toLowerCase().startsWith("zh") ? "zh-CN" : "en";
}

export const language = systemLanguage(typeof navigator === "undefined" ? undefined : navigator.language);

void i18n.use(initReactI18next).init({
  resources: { en: { translation: en }, "zh-CN": { translation: zhCN } },
  lng: language,
  fallbackLng: "en",
  interpolation: { escapeValue: false, prefix: "{", suffix: "}" },
  returnNull: false,
});

if (typeof document !== "undefined") document.documentElement.lang = language;

export default i18n;
