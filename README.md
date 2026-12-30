# Polyglot Android Companion — 0.4.0-dev source package

Independent Kotlin Android app plus authenticated MCP service for the Polyglot Senior Engineer integration. This project does not use CodeMobile or Termux MCP.

## Implemented in this increment

- One-use pairing code exchange (five-minute expiry, one successful enrollment).
- Per-device random secret, stored encrypted on Android using Android Keystore-backed AES-GCM.
- HMAC-SHA256 signed device requests with timestamp and unique nonce; server rejects stale/replayed requests.
- HTTPS-only app URL validation and server-side trusted-proxy enforcement.
- Narrow device poll/result/revoke HTTP endpoints and an in-memory command queue.
- MCP Streamable HTTP endpoint protected by a separate bearer token.
- No `android_*` MCP tools exposed yet. Screen capture frame delivery and AccessibilityService command execution have not passed implementation/testing, so the server intentionally advertises zero Android tools.

## Remaining before tool exposure

1. Complete bounded MediaProjection frame capture and consent/revocation lifecycle.
2. Implement AccessibilityService tap/swipe/text actions with strict bounds and sensitive-screen stops.
3. Add the Android authenticated poll/dispatch loop and command-result verification.
4. Add persistent encrypted server storage, durable replay protection, rate limiting, monitoring and tests.
5. Register the six MCP tools only after the complete path is implemented and tested.
6. Deploy behind TLS and connect the MCP endpoint to ChatGPT through a supported connector.

See `server/README.md` for deployment constraints. This package has not been deployed or connected to a device.

## Android queue agent (0.3.0 source stage)

After pairing, the user can explicitly start **Iniciar agente autenticado** in the Android app. A visible foreground notification indicates that the agent is active. It polls `/v1/device/poll` every five seconds over the existing HTTPS + per-device HMAC transport and submits signed results to `/v1/device/result`. The server keeps a command at the queue head until a result is acknowledged and makes it eligible for redelivery after a 30-second lease.

The current Android dispatcher deliberately accepts only two command names: `status` (returns Android API level and local capture/accessibility enabled state, without collecting screen content) and `stop` (stops the capture service and then the agent). It rejects unexpected arguments and unknown commands. Remote screen capture, taps, swipes and text entry are **not** implemented or exposed. The user must still grant MediaProjection consent and enable the accessibility service locally; the agent cannot grant either permission.

The agent is explicitly started by the user, runs as a visible foreground service, and is not restarted automatically by Android. Use **Parar agente / desconectar** to stop polling. Revoking the pairing invalidates the device credential on the server.

This stage is source implementation only. No Android SDK/Gradle executable is available in this environment, so an APK build and device-level verification have not been performed. The server still has in-memory device/queue/replay state and must not be treated as production durable storage.


## 0.4.0-dev — bounded screen capture and local-authorized UI actions

- `CaptureService` now creates a `MediaProjection` virtual display only after the Android system consent result is supplied, receives frames through `ImageReader`, downsizes to at most 1280×720, encodes JPEG in memory, and caps a frame at 280 KiB. It does not write frames to disk. Projection stop/revocation tears down the virtual display and reader.
- The queue agent accepts `capture`, `tap`, `swipe`, and `input_text` in addition to `status` and `stop`. All command names and argument keys are allowlisted on the server and Android client.
- Capture requires an active MediaProjection session granted by Android. UI gestures/text require both the user-enabled AccessibilityService and the separate **Ativar / desativar ações remotas (local)** switch in the app. That switch is off by default and is cleared when the agent is stopped or a remote stop command is received.
- Tap/swipe coordinates are checked against the current display bounds; swipe duration is limited to 100–1200 ms. Text is limited to 500 characters, is applied only to the currently focused editable non-password field, and the service does not collect accessibility event text or inspect screen contents.
- `capture` returns one bounded JPEG as base64. The server request body ceiling was raised to 512 KiB to accommodate that result. No MCP tools are registered yet; the admin queue endpoint is a development/test interface only.

## Verification status for 0.4.0-dev

Source changes have been inspected and packaged. This environment does not provide the Android SDK or Gradle executable, so Android compilation, APK creation, MediaProjection runtime behavior, AccessibilityService actions, and real-device tests remain unverified. The Node server has not been built or deployed in this step. The MCP endpoint continues to expose zero Android tools. Do not use this development server with sensitive data or expose it publicly: device state, queue and replay tracking are in-memory and production hardening remains outstanding.
