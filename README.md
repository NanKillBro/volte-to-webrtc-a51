# volte-to-webrtc

Private self-hosted cellular-to-WebRTC voice bridge allowing an unrooted **Xiaomi 14T Pro** (`:app-client`) to answer incoming calls and place outgoing calls (with live DTMF and call history) through the active cellular SIM on a wall-mounted, Magisk-rooted **Samsung Galaxy A51** (`:app-gateway`), relayed via a single self-hosted Go VPS container.

## Components
- **`server/`**: Single Go Docker container combining:
  - WebSocket Signaling Hub (per-device SHA-256 hashed Bearer tokens, live presence, 60s incoming-call offer/ICE buffer, persistent offline missed-call queue).
  - Pure-stdlib FCM HTTP v1 high-priority wake dispatcher (zero-PII `callId`-only push payload).
  - Embedded STUN/TURN server (`pion/turn/v4`) with ephemeral HMAC-SHA1 credentials, bounded UDP relay port range, and SSRF peer-IP filtering.
- **`android/`**: Multi-module Kotlin + Jetpack Compose (Material You) Gradle project (`compileSdk = 35`, `minSdk = 29`):
  - `:shared-core` — Wire/E2EE protocol schemas, `AES-256-GCM` payload encryption with AAD binding + `ReplayGuard`, OkHttp REST/WS client, `WebRtcPeerSession` (`stream-webrtc-android`), and 15s disconnect watchdog.
  - `:app-gateway` — Galaxy A51 APK: silent Default Dialer `InCallService`, persistent `su` `AudioParamDaemon` for Samsung Exynos 9611 `g_call_forwarding_enable`, 24/7 foreground service, out-of-band pairing QR generator.
  - `:app-client` — Xiaomi 14T Pro APK: self-managed Telecom `ConnectionService` (audio focus, Earpiece/Speaker/Bluetooth), Hybrid WS + FCM wake, FOSS CameraX+ZXing QR scanner, Dialer/Recents/Settings UI, optional local-only `READ_CONTACTS`, and lock-screen `CallActivity` with live DTMF keypad.
- **`magisk/volte-gateway-watchdog/`**: Optional thin Magisk module that exempts `dev.voltewebrtc.gateway` from Doze and revives the gateway service if killed.
- **`docker/` & `scripts/`**: Containerized Go and Android SDK 35 build/test workflow (`scripts/docker-dev.sh`).

## Security & Privacy Model
- **Per-device Bearer Auth**: Distinct `gateway` and `client` tokens stored SHA-256 hashed on the VPS; revoking a device immediately closes its WebSocket and removes its FCM token.
- **End-to-End Encrypted Signaling (`AES-256-GCM`)**: Caller ID, call control, and WebRTC SDP (including DTLS fingerprints) are encrypted between A51 and 14T Pro using a pairwise key transferred out-of-band via QR code (never uploaded to the VPS). Outer `event`, `callId`, and `fromRole` are bound into GCM AAD with replay protection.
- **End-to-End Encrypted Media**: Standard WebRTC DTLS-SRTP (P2P-first with automatic TURN fallback or optional **Relay-Only** mode).
- **Zero-PII FCM Wake**: High-priority FCM pushes carry only `{type: "incoming_call", callId, ts}` — never phone numbers or the VPS URL.
- **Local Contacts Only**: Optional `READ_CONTACTS` on `:app-client` resolves caller names strictly on-device.

## Build & Test (Docker)
All Go and Android builds/tests run inside Docker to keep the host clean:

```bash
# Go server unit & race tests
./scripts/docker-dev.sh server-test

# Build production Alpine server image
./scripts/docker-dev.sh server-build

# Build Android SDK 35 + Gradle builder image (once)
./scripts/docker-dev.sh android-image

# Run JVM unit tests across :shared-core, :app-gateway, :app-client
./scripts/docker-dev.sh android-test

# Assemble debug APKs
./scripts/docker-dev.sh android-apk-gateway   # android/app-gateway/build/outputs/apk/debug/app-gateway-debug.apk
./scripts/docker-dev.sh android-apk-client    # android/app-client/build/outputs/apk/debug/app-client-debug.apk
./scripts/docker-dev.sh android-apk-all       # both APKs
```

## VPS Deployment & Pairing

1. **Configure and run the server**:
   ```bash
   cd server
   cp .env.example .env
   # Edit .env: set VOLTE_ADMIN_SECRET, VOLTE_PUBLIC_WS_URL, VOLTE_TURN_SECRET,
   # VOLTE_TURN_PUBLIC_IP / VOLTE_TURN_PUBLIC_HOST, and optional VOLTE_FCM_CREDENTIALS.
   docker compose up -d --build
   ```
   - Reverse-proxy HTTPS/WSS (`https://<domain>/...` and `wss://<domain>/ws`) to `127.0.0.1:8085`.
   - Open UDP ports `3478/udp` and `49152-49252/udp` on the VPS firewall for embedded STUN/TURN.

2. **Issue one-time pairing codes on the VPS**:
   ```bash
   # Gateway (Galaxy A51)
   curl -s -X POST https://<domain>/api/v1/admin/pair \
     -H "Authorization: Bearer $VOLTE_ADMIN_SECRET" \
     -H "Content-Type: application/json" \
     -d '{"role":"gateway","deviceId":"a51-gw","label":"Galaxy A51"}'

   # Client (Xiaomi 14T Pro)
   curl -s -X POST https://<domain>/api/v1/admin/pair \
     -H "Authorization: Bearer $VOLTE_ADMIN_SECRET" \
     -H "Content-Type: application/json" \
     -d '{"role":"client","deviceId":"xiaomi-14t-pro","label":"Xiaomi 14T Pro"}'
   ```

3. **Pair Galaxy A51 (`:app-gateway`)**:
   - Keep **VoWiFi OFF** on the active SIM so calls terminate on the Exynos Modem CP (`call_forwarding_primary`).
   - Open **VoLTE Gateway** → tap **Set Default Dialer**, **Grant Perms**, **Disable Doze**, and **Test Root su** (grant Magisk root).
   - Enter `wss://<domain>/ws` and the Gateway `pairCode` → **Redeem & Pair**.
   - Paste the Client `pairCode` into **Pair Client** to render the out-of-band pairing QR.

4. **Pair Xiaomi 14T Pro (`:app-client`)**:
   - Open **VoLTE Bridge** → **Settings** → **Grant Core Perms** and **Allow Lock-Screen Full-Screen Calls**.
   - Tap **Scan Pairing QR** and scan the QR off the Galaxy A51 screen.
   - *(Optional FCM wake)*: Place `google-services.json` in `android/app-client/` at build time or tap **Import google-services.json** in **Settings**, then toggle **FCM High-Priority Wake**.

## License
Licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE). All versions of this project, including all prior commits, are licensed under GPLv3.
