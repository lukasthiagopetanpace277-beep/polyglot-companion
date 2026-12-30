# Polyglot Companion MCP integration service

Node.js 22+ / TypeScript. HTTPS must terminate on the service itself or on a reverse proxy whose peer IP is explicitly listed in `TRUSTED_PROXY_IPS`. Keep `HOST=127.0.0.1` behind a local TLS proxy where possible.

## Environment

Copy `.env.example` to `.env` and set independent random values (at least 32 characters) for `MCP_ACCESS_TOKEN` and `PAIRING_ADMIN_TOKEN`. Never commit `.env` or expose either token in an APK.

## Pairing

`POST /admin/pair-codes` with `Authorization: Bearer <PAIRING_ADMIN_TOKEN>` creates a single-use code expiring in five minutes. `POST /v1/pair` exchanges it for a per-device secret, which Android stores encrypted with an Android Keystore AES-GCM key. Device requests use HMAC-SHA256 over method, path, timestamp, nonce and body digest. Requests outside the 60-second clock window and reused nonces are rejected.

## Android queue agent

The Android app's user-started foreground agent polls `POST /v1/device/poll` and acknowledges work with `POST /v1/device/result`. A queued command remains at the queue head until acknowledged and can be redelivered after a 30-second lease. The Android dispatcher currently accepts only `status` (non-content permission/status report) and `stop` (local capture stop + agent stop). No MCP tools enqueue commands yet; no `android_*` MCP tools are registered. Unknown command names and non-empty arguments are rejected by the Android dispatcher.

`POST /v1/device/revoke` revokes the device credential. `/health` reports service health and the current zero-tool state. `/mcp` requires the separate MCP bearer token.

## Limitations before production

Device, pairing, nonce and queue state are in-memory and are lost on restart. Add encrypted durable storage, distributed atomic nonce handling, bounded queue admission, per-device authorization policy, observability and operational key rotation before production. Configure a real HTTPS endpoint and register the MCP server through a supported ChatGPT integration path. Do not expose tools until every command path is implemented and tested on real devices.

For controlled integration testing before MCP tools exist, an administrator can enqueue only `status` or `stop` using `POST /admin/devices/{deviceId}/commands` with the pairing-admin bearer token and JSON such as `{"command":"status"}`. The route returns `202` and a command ID; the agent result is accepted through the authenticated device result endpoint. Do not expose the admin token to the Android app or ChatGPT.


## Development command queue (0.4.0-dev)

The admin-only `POST /admin/devices/{deviceId}/commands` endpoint now validates a narrow allowlist: `status`, `stop`, `capture`, `tap`, `swipe`, and `input_text`. `args` must contain exactly the documented keys for each command. `tap`/`swipe` coordinates are bounded to 0–10000 at the server and validated against the actual display on Android; swipe duration is 100–1200 ms. Text is limited to 500 characters. Capture result payloads are bounded on Android and the HTTP body limit is 512 KiB. This is a development queue interface, not a public API. No MCP tools are exposed in this release.
