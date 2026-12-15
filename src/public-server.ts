import { createHmac, randomBytes, timingSafeEqual } from "node:crypto";
import { isIP } from "node:net";
import type { IncomingMessage, ServerResponse } from "node:http";
import { envStatus, SOURCE_CATALOG } from "./registry.ts";

export interface PublicServerConfig {
  publicMode: boolean;
  instanceUrl: string;
  version: string;
  startTime: number;
  trustProxy: boolean;
  clientIpHeader: string;
  authRequired: boolean;
  apiKeys: readonly string[];
  turnstileSitekey: string;
  turnstileSecret: string;
  jwtSecret: string;
  jwtLifetimeSeconds: number;
  rateLimitWindowSeconds: number;
  rateLimitMax: number;
  sessionRateLimitWindowSeconds: number;
  sessionRateLimitMax: number;
}

export interface RateLimitResult {
  allowed: boolean;
  limit: number;
  remaining: number;
  resetSeconds: number;
}

export interface TurnstileVerifier {
  (token: string, remoteIp: string, secret: string): Promise<boolean>;
}

const DEFAULT_VERSION = "1.0.0";
const TRUTHY_RE = /^(1|true|yes|on)$/i;
const API_KEY_HEADER_RE = /^Api-Key\s+([^\s]+)$/i;
const BEARER_HEADER_RE = /^Bearer\s+([^\s]+)$/i;
const JWT_HEADER_B64 = Buffer.from('{"alg":"HS256","typ":"JWT"}').toString("base64url");
const MAX_RATE_LIMIT_BUCKETS = 50_000;

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  const parsed = Number.parseInt((raw ?? "").trim(), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function parseBool(raw: string | undefined, fallback: boolean): boolean {
  if (raw === undefined || raw.trim() === "") return fallback;
  return TRUTHY_RE.test(raw.trim());
}

export function loadPublicServerConfig(
  overrides: Partial<PublicServerConfig> = {},
  env: NodeJS.ProcessEnv = process.env,
): PublicServerConfig {
  const publicMode = overrides.publicMode ?? parseBool(env.PUBLIC_MODE ?? env.STICKER_FIESTA_PUBLIC_MODE, false);
  const rawKeys = (env.API_KEYS ?? "").split(",").map((k) => k.trim()).filter(Boolean);
  const turnstileSitekey = overrides.turnstileSitekey ?? (env.TURNSTILE_SITEKEY ?? "").trim();
  const turnstileSecret = overrides.turnstileSecret ?? (env.TURNSTILE_SECRET ?? "").trim();
  const rawJwtSecret = (env.JWT_SECRET ?? "").trim();

  return {
    publicMode,
    instanceUrl: (overrides.instanceUrl ?? env.API_URL ?? env.STICKER_FIESTA_URL ?? "").trim().replace(/\/+$/, ""),
    version: overrides.version ?? DEFAULT_VERSION,
    startTime: overrides.startTime ?? Date.now(),
    trustProxy: overrides.trustProxy ?? parseBool(env.TRUST_PROXY, false),
    clientIpHeader: (overrides.clientIpHeader ?? env.CLIENT_IP_HEADER ?? "x-forwarded-for").trim().toLowerCase(),
    authRequired: overrides.authRequired ?? parseBool(env.API_AUTH_REQUIRED, false),
    apiKeys: overrides.apiKeys ?? rawKeys,
    turnstileSitekey,
    turnstileSecret,
    jwtSecret: overrides.jwtSecret ?? (rawJwtSecret || randomBytes(32).toString("hex")),
    jwtLifetimeSeconds: overrides.jwtLifetimeSeconds ?? parsePositiveInt(env.JWT_LIFETIME, 120),
    rateLimitWindowSeconds: overrides.rateLimitWindowSeconds ?? parsePositiveInt(env.RATELIMIT_WINDOW, 60),
    rateLimitMax: overrides.rateLimitMax ?? parsePositiveInt(env.RATELIMIT_MAX, 120),
    sessionRateLimitWindowSeconds: overrides.sessionRateLimitWindowSeconds ?? parsePositiveInt(env.SESSION_RATELIMIT_WINDOW, 60),
    sessionRateLimitMax: overrides.sessionRateLimitMax ?? parsePositiveInt(env.SESSION_RATELIMIT_MAX, 10),
  };
}

export function extractClientIp(request: IncomingMessage, { trustProxy, clientIpHeader }: PublicServerConfig): string {
  if (trustProxy) {
    const forwarded = request.headers[clientIpHeader];
    if (typeof forwarded === "string") {
      const lastComma = forwarded.lastIndexOf(",");
      const clientIp = (lastComma === -1 ? forwarded : forwarded.slice(lastComma + 1)).trim();
      if (clientIp && isIP(clientIp)) return clientIp;
    }
  }
  return request.socket.remoteAddress || "unknown";
}

interface BucketEntry {
  count: number;
  resetAt: number;
}

export class SlidingRateLimiter {
  private readonly buckets = new Map<string, BucketEntry>();
  private lastCleanup = Date.now();

  check(key: string, limit: number, windowSeconds: number, now = Date.now()): RateLimitResult {
    const windowMs = windowSeconds * 1000;
    if (this.buckets.size > 0 && (now - this.lastCleanup > windowMs || this.buckets.size >= MAX_RATE_LIMIT_BUCKETS)) {
      for (const [k, entry] of this.buckets) {
        if (entry.resetAt <= now) this.buckets.delete(k);
      }
      this.lastCleanup = now;
      if (this.buckets.size >= MAX_RATE_LIMIT_BUCKETS) {
        const oldestKey = this.buckets.keys().next().value;
        if (oldestKey !== undefined) this.buckets.delete(oldestKey);
      }
    }

    let entry = this.buckets.get(key);
    if (!entry) {
      entry = { count: 1, resetAt: now + windowMs };
      this.buckets.set(key, entry);
    } else if (entry.resetAt <= now) {
      entry.count = 1;
      entry.resetAt = now + windowMs;
    } else {
      entry.count += 1;
    }

    const allowed = entry.count <= limit;
    const remaining = allowed ? limit - entry.count : 0;
    const resetSeconds = Math.max(1, Math.ceil((entry.resetAt - now) / 1000));
    return { allowed, limit, remaining, resetSeconds };
  }
}

export function applyRateLimitHeaders(response: ServerResponse, result: RateLimitResult): void {
  response.setHeader("RateLimit-Limit", String(result.limit));
  response.setHeader("RateLimit-Remaining", String(result.remaining));
  response.setHeader("RateLimit-Reset", String(result.resetSeconds));
  if (!result.allowed) {
    response.setHeader("Retry-After", String(result.resetSeconds));
  }
}

function base64UrlEncode(input: string | Buffer): string {
  return Buffer.from(input).toString("base64url");
}

function base64UrlDecode(input: string): string {
  return Buffer.from(input, "base64url").toString("utf8");
}

export function signPublicJwt(secret: string, lifetimeSeconds: number, nowSeconds = Math.floor(Date.now() / 1000)): { token: string; exp: number } {
  const exp = nowSeconds + lifetimeSeconds;
  const payload = base64UrlEncode(`{"iat":${nowSeconds},"exp":${exp},"scope":"public"}`);
  const signingInput = `${JWT_HEADER_B64}.${payload}`;
  const sig = createHmac("sha256", secret).update(signingInput).digest("base64url");
  return { token: `${signingInput}.${sig}`, exp };
}

export function verifyPublicJwt(token: string, secret: string, nowSeconds = Math.floor(Date.now() / 1000)): boolean {
  const firstDot = token.indexOf(".");
  if (firstDot <= 0) return false;
  const secondDot = token.indexOf(".", firstDot + 1);
  if (secondDot <= firstDot + 1 || secondDot === token.length - 1) return false;
  if (token.indexOf(".", secondDot + 1) !== -1) return false;

  const signingInput = token.slice(0, secondDot);
  const sig = token.slice(secondDot + 1);
  const expected = createHmac("sha256", secret).update(signingInput).digest("base64url");
  if (sig.length !== expected.length) return false;
  const sigBuf = Buffer.from(sig);
  const expBuf = Buffer.from(expected);
  if (sigBuf.length !== expBuf.length || !timingSafeEqual(sigBuf, expBuf)) return false;
  try {
    const payload = token.slice(firstDot + 1, secondDot);
    const decoded = JSON.parse(base64UrlDecode(payload)) as { exp?: unknown; scope?: unknown };
    return decoded.scope === "public" && typeof decoded.exp === "number" && decoded.exp > nowSeconds;
  } catch {
    return false;
  }
}

export function verifyApiKey(header: string | undefined, keys: readonly string[]): boolean {
  if (!header || !keys.length) return false;
  const match = API_KEY_HEADER_RE.exec(header.trim());
  if (!match?.[1]) return false;
  const provided = Buffer.from(match[1]);
  for (let i = 0; i < keys.length; i += 1) {
    const key = keys[i];
    if (Buffer.byteLength(key) !== provided.length) continue;
    const candidate = Buffer.from(key);
    if (timingSafeEqual(provided, candidate)) {
      return true;
    }
  }
  return false;
}

export function verifyPublicAuthorization(request: IncomingMessage, config: PublicServerConfig): boolean {
  if (!config.authRequired) return true;
  const header = request.headers.authorization;
  if (typeof header !== "string") return false;
  const trimmed = header.trim();
  if (!trimmed) return false;
  if (verifyApiKey(trimmed, config.apiKeys)) return true;
  const bearer = BEARER_HEADER_RE.exec(trimmed);
  if (bearer?.[1] && verifyPublicJwt(bearer[1], config.jwtSecret)) return true;
  return false;
}

export async function defaultTurnstileVerifier(token: string, remoteIp: string, secret: string): Promise<boolean> {
  const body = new URLSearchParams({ secret, response: token });
  if (remoteIp && remoteIp !== "unknown") body.set("remoteip", remoteIp);
  const res = await fetch("https://challenges.cloudflare.com/turnstile/v0/siteverify", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body,
  });
  if (!res.ok) return false;
  const data = (await res.json()) as { success?: unknown };
  return data.success === true;
}

export function buildInstanceInfo(config: PublicServerConfig) {
  const env = envStatus();
  const services = SOURCE_CATALOG
    .filter((entry) => entry.env_vars.every((name) => env[name]))
    .map((entry) => entry.id);

  const methods: string[] = [];
  if (!config.authRequired) methods.push("none");
  if (config.apiKeys.length > 0) methods.push("api-key");
  if (config.turnstileSitekey && config.turnstileSecret) methods.push("turnstile-jwt");

  return {
    sticker_fiesta: {
      version: config.version,
      url: config.instanceUrl || null,
      mode: config.publicMode ? "public" : "self-hosted",
      startTime: String(config.startTime),
      services,
      auth: {
        required: config.authRequired,
        methods,
        turnstileSitekey: config.turnstileSitekey || null,
      },
      rateLimit: {
        window: config.rateLimitWindowSeconds,
        max: config.rateLimitMax,
      },
    },
  };
}
