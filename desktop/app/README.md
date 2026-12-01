# FabricLink desktop app

Tauri 2 shell (`src-tauri/`, Rust) and React UI (`src/`). The Rust side owns
the client API, the keychain, settings, the tray and the connection to the
background service (`../service`); the UI talks to it only through
`src/bridge.ts`.

| Command | |
|---|---|
| `npm run build` | type-check and build the UI |
| `npm run lint` / `npm test` | oxlint / unit tests |
| `npm run e2e` | Playwright against the dev server with a mock backend (`e2e/mock.ts`) |
| `npm run licenses` | regenerate `licenses/third-party.json and licenses/THIRD-PARTY-NOTICES.txt` (third-party licences shown in Settings → About) after dependency changes; needs `cargo` (or Docker: `CARGO_DOCKER_IMAGE`, `CARGO_HOME`) and the Go module cache (`GOMODCACHE`, or `go`) |
| `cargo test` (in `src-tauri`) | Rust tests; `FABRICLINK_TEST_SERVER` + `FABRICLINK_TEST_ENTERPRISE` add a live API check |

Build-time `FABRICLINK_DEFAULT_SERVER` sets the client API address; at run
time `FABRICLINK_SERVER` overrides it (testing).
