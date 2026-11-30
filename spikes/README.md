# M0 spikes

Throwaway feasibility checks for FabricLink. Not product code; never merged to `main`.

- `linux-ovpn/` — OpenVPN 2.6 vs OpenVPN3 Core (`ovpncli`) connectivity against a real profile.
  Build: `docker build -f Dockerfile.ovpn3 -t fabriclink-spike/ovpn3 spikes/linux-ovpn`.
  Profiles and credentials are mounted from a local directory outside the repository; none are committed.
- `android-ovpn3/` — OpenVPN3 Core as a JNI library (SWIG bindings, vcpkg deps, NDK 27) and a headless
  VpnService app driven by `adb`. `build-jni.sh` builds `libovpn3.so`; `e2e-emulator.sh` runs connect → probe →
  disconnect on an API 35 x86_64 emulator. Toolchain image: `Dockerfile.build`.
- `desktop/` — Go service (`fabriclink-service`: Windows named pipe with interactive-user DACL + token check,
  macOS Unix socket with LOCAL_PEERCRED; runs OpenVPN 2.x, macOS DNS hooks), `flctl` test CLI, a minimal Tauri
  caller (`ui/`), and the macOS pkg scripts. Exercised by `.github/workflows/spike-desktop.yml` (manual dispatch).
  The workflow expects secrets `SPIKE_OVPN_PROFILE`, `SPIKE_VPN_USER`, `SPIKE_VPN_PASSWORD`.
