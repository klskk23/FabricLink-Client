// The only module that talks to Tauri. Everything else calls invoke(),
// listen() and copyText() from here.
//
// When window.__FABRICLINK_MOCK__ is set (Playwright tests, see e2e/mock.ts)
// it replaces Tauri: its invoke(cmd, args) gets the same command names and
// arguments, its listen(event, cb) calls cb with the event payload, and the
// clipboard is the "plugin:clipboard-manager|write_text" command.

import { invoke as tauriInvoke } from "@tauri-apps/api/core";
import { listen as tauriListen } from "@tauri-apps/api/event";
import { writeText } from "@tauri-apps/plugin-clipboard-manager";
import type { AppError } from "./types";

export type Unlisten = () => void;

export interface MockBackend {
  invoke(cmd: string, args?: Record<string, unknown>): Promise<unknown>;
  listen(event: string, cb: (payload: unknown) => void): Unlisten | Promise<Unlisten>;
}

declare global {
  interface Window {
    __FABRICLINK_MOCK__?: MockBackend;
  }
}

function mock(): MockBackend | undefined {
  return typeof window === "undefined" ? undefined : window.__FABRICLINK_MOCK__;
}

/** Turns anything a command rejects with into an AppError. */
export function toAppError(e: unknown): AppError {
  if (e && typeof e === "object" && typeof (e as AppError).code === "string") {
    const a = e as AppError;
    return { ...a, message: typeof a.message === "string" ? a.message : "" };
  }
  if (e instanceof Error) return { code: "internal", message: e.message };
  return { code: "internal", message: typeof e === "string" ? e : JSON.stringify(e) };
}

/** Calls a command; rejects with an AppError. */
export async function invoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  try {
    const m = mock();
    return (m ? await m.invoke(cmd, args) : await tauriInvoke(cmd, args)) as T;
  } catch (e) {
    throw toAppError(e);
  }
}

/** Subscribes to an event; the handler receives the payload. */
export async function listen<T>(event: string, handler: (payload: T) => void): Promise<Unlisten> {
  const m = mock();
  if (m) return await m.listen(event, (p) => handler(p as T));
  return await tauriListen<T>(event, (e) => handler(e.payload));
}

/** Writes text to the system clipboard. */
export async function copyText(text: string): Promise<void> {
  const m = mock();
  try {
    if (m) await m.invoke("plugin:clipboard-manager|write_text", { text });
    else await writeText(text);
  } catch (e) {
    throw toAppError(e);
  }
}

/** Typed wrappers for the commands of src-tauri/src/lib.rs. */
export const api = {
  getState: () => invoke<import("./types").AppView>("get_state"),
  onboardEnterprise: (code: string) => invoke<number>("onboard_enterprise", { code }),
  onboardCredentials: (username: string, password: string) =>
    invoke<void>("onboard_credentials", { username, password }),
  updatePassword: (password: string) => invoke<void>("update_password", { password }),
  switchAccount: (username: string, password: string) => invoke<void>("switch_account", { username, password }),
  refreshNodes: () => invoke<void>("refresh_nodes"),
  selectNode: (id: string) => invoke<void>("select_node", { id }),
  /** `force` skips the check for another device of the account on the node. */
  connect: (nodeId?: string, force?: boolean) =>
    invoke<unknown>("vpn_connect", { ...(nodeId ? { nodeId } : {}), ...(force ? { force } : {}) }),
  disconnect: () => invoke<unknown>("vpn_disconnect"),
  setAutoConnect: (enabled: boolean) => invoke<void>("set_auto_connect", { enabled }),
  logout: () => invoke<void>("logout"),
  checkUpdate: () => invoke<import("./types").UpdateInfo | null>("check_update"),
  /** Downloads, verifies and starts the installer; the app quits shortly after. */
  installUpdate: () => invoke<void>("install_update"),
  service: <T>(method: string, params?: unknown) =>
    invoke<T>("service_call", params === undefined ? { method } : { method, params }),
};
