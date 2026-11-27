## Unreleased

### Fixes
- **Login stuck at "waiting for login link" behind a fake-IP proxy** (Clash / mihomo /
  FlClash / sing-box). tailscaled resolved `controlplane.tailscale.com` to a fake IP from
  `198.18.0.0/15`, then VPN coexistence sent that connection out of Wi-Fi / mobile data,
  where the address does not exist. tailscaled's traffic to the fake-IP range now goes into
  the proxy VPN instead (rule 9490, `TS_FAKEIP_VIA_VPN`, `TS_FAKEIP_RANGE`), so the proxy maps
  it back to the real host. Adding `+.tailscale.com` / `+.tailscale.io` to the proxy's
  `fake-ip-filter` remains the cleanest fix.
- **`tailscale up` / `login` dead end on stale settings.** `ExitNodeAllowLANAccess` left on
  without an exit node made the CLI demand `--exit-node-allow-lan-access`, which it then
  rejects without `--exit-node`. The app now connects with a bare `tailscale up` (any flag,
  even `--timeout`, re-checks every non-default setting), clears stale exit-node settings
  before logging in, passes the settings it manages explicitly, and falls back to `--reset`
  if another non-default setting still blocks the login.
- **No feedback when login or connect fails.** CLI errors are shown in full (the `Error:`
  line, or the whole output in a dialog) instead of the last line. If no login link appears
  within 10 s, the app checks the control server (fake-IP DNS, daemon state, last control
  error in `tailscaled.log`) and shows what to do; it also picks the login URL from
  `tailscale status` when the CLI does not print it. A timed-out connect runs the same check.

### Other
- New `tailscaled.service check [control-url]`, also part of `diag`.

## v3.2.1.0

- Detect Android's VPN ingress isolation (`IIF_MATCH`), the usual reason the tailnet stops
  working while another VPN app is on: shown in `tailscaled.service info` / `diag`, logged
  by the daemon, and explained with fixes on the app's VPN card. See README.
- App 1.2.1.

## v3.2.0.0

### Fixes
- **Wi-Fi showed "no internet" while tailscaled ran.** The Android build redirects all DNS
  to quad-100 (100.100.100.100), but never told quad-100 which servers to forward normal
  names to, so every lookup outside the tailnet failed with SERVFAIL (including Android's
  connectivity check). tailscaled now reads the DNS servers of the current network
  (`dumpsys connectivity`, re-read on network changes), only redirects DNS when it has
  them, and no longer redirects its own upstream queries back to itself.
  Patch: `tailscaled/patches/`, built by `tailscaled/build.sh`.
- **Tailnet unreachable while another VPN is on** (e.g. SSH to/from the device). VPN
  coexistence now keeps every tailnet route (peers, quad-100, subnet routes) on Tailscale
  with rules ahead of all Android network rules (priority 9510), and pins tailscaled's own
  WireGuard / DERP traffic to the physical network (9500), also with VPN lockdown.

### Other
- New `tailscaled.service diag` (and "Diagnostics" in the app) collects routing, DNS and logs.
- tailscaled and jq are now built from source in CI; the lightweight zip downloads them from
  this repository's release instead of upstream.
- App 1.2.0.

## v3.1.0.0

### VPN coexistence
- Accepted subnet routes now stay on Tailscale while another VPN app is active: `routes.sh`
  mirrors them into ip rules at priority 12510 (ahead of Android's VPN rules), follows route
  changes and removes its rules when tailscaled stops. Toggle with `TS_VPN_COEXIST`.
- New `tailscaled.service routes`; `info` shows VPN coexistence and active VPN interfaces.
- App 1.1.0: detects other VPNs and Private DNS, explains what is affected, and adds a
  "VPN coexistence" switch.

## v3.0.0.0

### New: Tailscaled Manager app
- Material 3 root app (`android/`) to connect, log in (browser / auth key / Headscale), view status,
  browse tailnet devices, pick exit nodes and change preferences. Bundles and installs the module.

### Rewrite: Android 16 / 17 and KernelSU
- Supports Android 8 (API 26) through Android 17 (API 37).
- Works on Magisk, KernelSU (incl. KernelSU Next / SukiSU) and APatch.
- KernelSU without a metamodule: command wrappers are also installed into the
  `su` PATH (`/data/adb/ksu/bin`, `/data/adb/ap/bin`), so nothing depends on `system/` being mounted.
- `system/bin` now holds small wrapper scripts instead of symlinks into `/data`.
- New **Action** button: toggles tailscaled and shows its status.
- Enabling / disabling the module starts / stops tailscaled instantly
  (busybox `inotifyd` when available, polling fallback otherwise).
- Daemon tracked by PID file + `/proc`, no busybox `pgrep`/`pkill`/`less` needed;
  graceful SIGTERM with configurable timeout before SIGKILL.
- Daemon started detached (`setsid`) so it survives the installer / su shell.
- Installer verifies `tailscaled` actually runs on the device (wrong ABI / 16 KB page size)
  and that `jq` is usable; `status` falls back to plain output without jq.
- User settings moved to `/data/adb/tailscale/settings.conf` and preserved on update.
- Updates keep node state in place instead of moving files into `backups/`.
- Removed the volume-key prompt and the `/data/adb/service.d` general script (cleaned up on update).
- New `tailscaled.service info` command for bug reports.
- Logs are trimmed automatically.

## v2.0.0.1

- 429e1b0 build: fix version bump and add pre-release for build version
- 75834b4 fix: path order

## v2.0.0.0

### ⚠️ Important Notice
This build may be unstable. Please test thoroughly and report any issues you encounter.

**Exit Node Warning**: Using exit nodes may cause battery drain. Not recommended for 24/7 use.

**Testing Your Connection**:
- Check IP: https://browserleaks.com/ip
- Check DNS leaks: https://browserleaks.com/dns

### Major Rewrite
This is a complete rewrite of the module with significant improvements.

### What's New
- **Better DNS handling** - Improved DNS configuration and compatibility
- **SSH support** - Enhanced SSH functionality
- **Exit node support** - Better exit node handling
- **Hotspot client support** - Works with Android hotspot clients
- **VPN compatibility** - Can now run alongside other VPN apps
- **Root & Non-root mode** - Works in both root and non-root environments

### Technical Changes
- Removed all wrapper scripts for better performance
- Now uses tailscaled binaries from [tailscale-android-cli](https://github.com/anasfanani/tailscale-android-cli)
- Simplified module structure
- Improved stability and reliability

### Breaking Changes
This is a major version update. Please backup your configuration before upgrading.
