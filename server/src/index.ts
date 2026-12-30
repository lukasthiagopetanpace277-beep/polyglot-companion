import { createServer, IncomingMessage, ServerResponse } from "node:http";
import { randomBytes, createHash, createHmac, timingSafeEqual } from "node:crypto";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";

const PORT = Number(process.env.PORT ?? 8787);
const HOST = process.env.HOST ?? "127.0.0.1";
const TRUSTED_PROXIES = new Set((process.env.TRUSTED_PROXY_IPS ?? "127.0.0.1,::1,::ffff:127.0.0.1").split(",").map(x => x.trim()));
const MCP_ACCESS_TOKEN = required("MCP_ACCESS_TOKEN");
const PAIRING_ADMIN_TOKEN = required("PAIRING_ADMIN_TOKEN");
const MAX_BODY = 512 * 1024;
const PAIR_TTL_MS = 5 * 60_000;
const REQUEST_TTL_MS = 60_000;

type Device = { id: string; label: string; secretHash: string; secret: string; createdAt: number; lastSeen: number; revoked: boolean };
type PairCode = { hash: string; expiresAt: number; used: boolean };
type Pending = { id: string; deviceId: string; command: string; args: unknown; createdAt: number; deliveredAt?: number; resolve: (v: unknown) => void; reject: (e: Error) => void };
const devices = new Map<string, Device>();
const pairCodes = new Map<string, PairCode>();
const nonces = new Map<string, number>();
const pending = new Map<string, Pending>();
const deviceQueues = new Map<string, string[]>();

function required(name: string): string { const v = process.env[name]; if (!v || v.length < 32) throw new Error(`${name} must be set to a random value of at least 32 characters`); return v; }
function sha(v: string) { return createHash("sha256").update(v).digest("hex"); }
function equal(a: string, b: string) { const aa = Buffer.from(a); const bb = Buffer.from(b); return aa.length === bb.length && timingSafeEqual(aa, bb); }
function json(res: ServerResponse, status: number, value: unknown) { res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" }); res.end(JSON.stringify(value)); }
async function body(req: IncomingMessage): Promise<any> { let s = ""; for await (const c of req) { s += c; if (s.length > MAX_BODY) throw new Error("body_too_large"); } return s ? JSON.parse(s) : {}; }
function secureTransport(req: IncomingMessage) {
  if ((req.socket as any).encrypted === true) return true;
  const peer = req.socket.remoteAddress ?? "";
  return TRUSTED_PROXIES.has(peer) && req.headers["x-forwarded-proto"] === "https";
}
function authDevice(req: IncomingMessage, rawBody: string): Device | null {
  const id = String(req.headers["x-device-id"] ?? ""); const ts = String(req.headers["x-device-ts"] ?? ""); const nonce = String(req.headers["x-device-nonce"] ?? ""); const sig = String(req.headers["x-device-signature"] ?? "");
  const d = devices.get(id); if (!d || d.revoked || !/^\d{13}$/.test(ts) || Math.abs(Date.now() - Number(ts)) > REQUEST_TTL_MS || !/^[a-f0-9]{32}$/.test(nonce)) return null;
  const nonceKey = `${id}:${nonce}`; if (nonces.has(nonceKey)) return null;
  const expected = createHmac("sha256", d.secret).update(`${req.method}\n${req.url}\n${ts}\n${nonce}\n${sha(rawBody)}`).digest("hex");
  if (!equal(expected, sig)) return null;
  nonces.set(nonceKey, Date.now() + REQUEST_TTL_MS); d.lastSeen = Date.now(); return d;
}
function enqueue(deviceId: string, command: string, args: unknown, timeoutMs = 120_000): { id: string; result: Promise<unknown> } {
  const id = randomBytes(16).toString("hex");
  let resolveResult!: (v: unknown) => void; let rejectResult!: (e: Error) => void;
  const result = new Promise<unknown>((resolve, reject) => { resolveResult = resolve; rejectResult = reject; });
  const p: Pending = { id, deviceId, command, args, createdAt: Date.now(), resolve: resolveResult, reject: rejectResult };
  pending.set(id, p);
  const q = deviceQueues.get(deviceId) ?? []; q.push(id); deviceQueues.set(deviceId, q);
  const timer = setTimeout(() => { if (pending.delete(id)) rejectResult(new Error("device_timeout")); }, timeoutMs); timer.unref();
  return { id, result };
}

const http = createServer(async (req, res) => {
  try {
    if (!secureTransport(req)) return json(res, 426, { error: "https_required" });
    const url = new URL(req.url ?? "/", "https://companion.invalid");
    if (req.method === "GET" && url.pathname === "/health") return json(res, 200, { ok: true, service: "polyglot-companion", version: "0.4.0-dev", mcpToolsExposed: 0 });

    if (req.method === "POST" && url.pathname === "/admin/pair-codes") {
      if (!equal(String(req.headers.authorization ?? "").replace(/^Bearer /, ""), PAIRING_ADMIN_TOKEN)) return json(res, 401, { error: "unauthorized" });
      const code = randomBytes(18).toString("base64url"); pairCodes.set(sha(code), { hash: sha(code), expiresAt: Date.now() + PAIR_TTL_MS, used: false });
      return json(res, 201, { pairingCode: code, expiresInSeconds: PAIR_TTL_MS / 1000, uses: 1 });
    }
    if (req.method === "POST" && url.pathname.startsWith("/admin/devices/") && url.pathname.endsWith("/commands")) {
      if (!equal(String(req.headers.authorization ?? "").replace(/^Bearer /, ""), PAIRING_ADMIN_TOKEN)) return json(res, 401, { error: "unauthorized" });
      const deviceId = url.pathname.slice("/admin/devices/".length, -"/commands".length);
      const device = devices.get(deviceId); if (!device || device.revoked) return json(res, 404, { error: "device_not_found" });
      const b = await body(req); const command = String(b.command ?? ""); const args = b.args ?? {};
      const shapes: Record<string, string[]> = {
        status: [], stop: [], capture: [], tap: ["x", "y"],
        swipe: ["x1", "y1", "x2", "y2", "durationMs"], input_text: ["text"]
      };
      const expected = shapes[command];
      if (!expected || !args || typeof args !== "object" || Array.isArray(args) ||
          Object.keys(args).sort().join(",") !== [...expected].sort().join(","))
        return json(res, 400, { error: "command_not_allowed_or_invalid_args" });
      if (command === "tap" && (![args.x, args.y].every(Number.isInteger) || args.x < 0 || args.y < 0 || args.x > 10000 || args.y > 10000)) return json(res, 400, { error: "invalid_coordinates" });
      if (command === "swipe" && (![args.x1, args.y1, args.x2, args.y2].every(Number.isInteger) || [args.x1,args.y1,args.x2,args.y2].some((n: number) => n < 0 || n > 10000) || !Number.isInteger(args.durationMs) || args.durationMs < 100 || args.durationMs > 1200)) return json(res, 400, { error: "invalid_swipe" });
      if (command === "input_text" && (typeof args.text !== "string" || args.text.length < 1 || args.text.length > 500)) return json(res, 400, { error: "invalid_text" });
      const queued = enqueue(deviceId, command, args);
      queued.result.catch(() => undefined);
      return json(res, 202, { queued: true, commandId: queued.id, command });
    }

    if (req.method === "POST" && url.pathname === "/v1/pair") {
      const b = await body(req); const code = String(b.pairingCode ?? ""); const label = String(b.deviceLabel ?? "Android Companion").slice(0, 80);
      const pc = pairCodes.get(sha(code)); if (!pc || pc.used || pc.expiresAt < Date.now()) return json(res, 401, { error: "invalid_or_expired_pairing_code" });
      pc.used = true; const id = randomBytes(12).toString("hex"); const secret = randomBytes(32).toString("base64url");
      devices.set(id, { id, label, secret, secretHash: sha(secret), createdAt: Date.now(), lastSeen: Date.now(), revoked: false });
      deviceQueues.set(id, []); return json(res, 201, { deviceId: id, deviceSecret: secret, warning: "Store this secret securely; it is shown once." });
    }

    if (["/v1/device/poll", "/v1/device/result", "/v1/device/revoke"].includes(url.pathname)) {
      const raw = await body(req); const rawBody = JSON.stringify(raw); const d = authDevice(req, rawBody);
      if (!d) return json(res, 401, { error: "device_auth_failed" });
      if (req.method === "POST" && url.pathname === "/v1/device/poll") {
        const q = deviceQueues.get(d.id) ?? [];
        // Keep the head queued until a result is acknowledged. Re-deliver after a 30s lease
        // so a transient Android/network failure does not silently lose a command.
        while (q.length && !pending.has(q[0])) q.shift();
        const id = q[0]; const p = id ? pending.get(id) : undefined;
        if (p && (!p.deliveredAt || Date.now() - p.deliveredAt > 30_000)) {
          p.deliveredAt = Date.now(); deviceQueues.set(d.id, q);
          return json(res, 200, { commandId: p.id, command: p.command, args: p.args });
        }
        deviceQueues.set(d.id, q); return json(res, 200, { command: null });
      }
      if (req.method === "POST" && url.pathname === "/v1/device/result") {
        const p = pending.get(String(raw.commandId ?? "")); if (!p || p.deviceId !== d.id) return json(res, 404, { error: "unknown_command" });
        pending.delete(p.id); deviceQueues.set(d.id, (deviceQueues.get(d.id) ?? []).filter(x => x !== p.id)); if (raw.ok === true) p.resolve(raw.result ?? {}); else p.reject(new Error("device_command_failed")); return json(res, 202, { accepted: true });
      }
      d.revoked = true; return json(res, 200, { revoked: true });
    }

    if (url.pathname === "/mcp") {
      const bearer = String(req.headers.authorization ?? "").replace(/^Bearer /, "");
      if (!equal(bearer, MCP_ACCESS_TOKEN)) return json(res, 401, { error: "mcp_auth_failed" });
      const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined });
      const mcp = new McpServer({ name: "polyglot-companion", version: "0.2.0" });
      // Deliberately no android_* tools until Android execution and consent gates pass.
      await mcp.connect(transport);
      const parsed = req.method === "POST" ? await body(req) : undefined;
      await transport.handleRequest(req, res, parsed); return;
    }
    return json(res, 404, { error: "not_found" });
  } catch (e) { if (!res.headersSent) json(res, 400, { error: e instanceof Error ? e.message : "request_failed" }); else res.end(); }
});
http.listen(PORT, HOST, () => console.log(`Polyglot Companion service listening on ${HOST}:${PORT}; HTTPS must terminate at a trusted proxy.`));
