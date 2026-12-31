# volte-to-webrtc

Private self-hosted cellular-to-WebRTC voice bridge between a wall-mounted rooted **Samsung Galaxy A51** (SIM gateway) and an unrooted **Xiaomi 14T Pro** (client), relayed via a self-hosted Go VPS server.

## Components
- `server/`: Single Go Docker container combining WebSocket Signaling, FCM HTTP v1 wake, and embedded STUN/TURN (`pion/turn`).
- `android/`: Multi-module Kotlin/Gradle project producing two APKs:
  - `:shared-core` — Shared signaling protocol, E2EE (`AES-256-GCM`) payload crypto, and WebRTC wrapper.
  - `:app-gateway` — Galaxy A51 gateway APK (`InCallService` Default Dialer + root helper for Samsung Exynos 9611 `g_call_forwarding_enable`).
  - `:app-client` — Xiaomi 14T Pro client APK (Jetpack Compose Material You, Jetpack Telecom `ConnectionService`, Hybrid WS + FCM wake, numpad & DTMF, local call history).
- `docker/` & `scripts/`: Containerized Go & Android build/test workflow (`scripts/docker-dev.sh`).

## Security Model
- Per-device Bearer authentication against the self-hosted VPS.
- End-to-end encrypted (`AES-256-GCM`) signaling payloads between gateway and client (protecting caller ID and WebRTC SDP fingerprints from MITM).
- End-to-end encrypted WebRTC media (DTLS-SRTP).
- Zero-PII FCM wake pushes (payload carries only `callId`; no phone numbers or VPS URLs sent through Google).
