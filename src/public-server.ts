import { createHmac, randomBytes, timingSafeEqual } from "node:crypto";
import type { IncomingMessage, ServerResponse } from "node:http";
import { envStatus, SOURCE_CATALOG } from "./registry.ts";

export interface PublicServerConfig {
  publicMode: boolean;
  instanceUrl: string;
  version: string;
  startTime: number;
  trustProxy: boolean;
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

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  const parsed = Number.parseInt((raw ?? "").trim(), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function parseBool(raw: string | undefined, fallback: boolean): boolean {
  if (raw === undefined || raw.trim() === "") return fallback;
  return /^(1|true|yes|on)$/i.test(raw.trim());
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
    trustProxy: overrides.trustProxy ?? parseBool(env.TRUST_PROXY, publicMode),
    authRequired: overrides.authRequired ?? parseBool(env.API_AUTH_REQUIRED, false),
    apiKeys: overrides.apiKeys ?? rawKeys,
    turnstileSitekey,
    turnstileSecret,
    jwtSecret: overrides.jwtSecret ?? (rawJwtSecret || randomBytes(32).toString("hex")),
    jwtLifetimeSeconds: overrides.jwtLifetimeSeconds ?? parsePositiveInt(env.JWT_LIFETIME, 120),
    rateLimitWindowSeconds: overrides.rateLimitWindowSeconds ?? parsePositiveInt(env.RATELIMIT_WINDOW, 60),
    rateLimitMax: overrides.rateLimitMax ?? parsePositiveInt(env.RATELIMIT_MAX, 20),
    sessionRateLimitWindowSeconds: overrides.sessionRateLimitWindowSeconds ?? parsePositiveInt(env.SESSION_RATELIMIT_WINDOW, 60),
    sessionRateLimitMax: overrides.sessionRateLimitMax ?? parsePositiveInt(env.SESSION_RATELIMIT_MAX, 10),
  };
}

export function extractClientIp(request: IncomingMessage, trustProxy: boolean): string {
  if (trustProxy) {
    const cfIp = request.headers["cf-connecting-ip"];
    if (typeof cfIp === "string" && cfIp.trim()) return cfIp.trim();
    const forwarded = request.headers["x-forwarded-for"];
    if (typeof forwarded === "string" && forwarded.trim()) {
      const first = forwarded.split(",")[0]?.trim();
      if (first) return first;
    }
    const realIp = request.headers["x-real-ip"];
    if (typeof realIp === "string" && realIp.trim()) return realIp.trim();
  }
  return request.socket?.remoteAddress || "unknown";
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
    if (now - this.lastCleanup > windowMs) {
      for (const [k, entry] of this.buckets) {
        if (entry.resetAt <= now) this.buckets.delete(k);
      }
      this.lastCleanup = now;
    }

    let entry = this.buckets.get(key);
    if (!entry || entry.resetAt <= now) {
      entry = { count: 0, resetAt: now + windowMs };
      this.buckets.set(key, entry);
    }

    entry.count += 1;
    const allowed = entry.count <= limit;
    const remaining = Math.max(0, limit - entry.count);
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
  const header = base64UrlEncode(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const payload = base64UrlEncode(JSON.stringify({ iat: nowSeconds, exp, scope: "public" }));
  const signingInput = `${header}.${payload}`;
  const sig = createHmac("sha256", secret).update(signingInput).digest("base64url");
  return { token: `${signingInput}.${sig}`, exp };
}

export function verifyPublicJwt(token: string, secret: string, nowSeconds = Math.floor(Date.now() / 1000)): boolean {
  const parts = token.split(".");
  if (parts.length !== 3) return false;
  const [header, payload, sig] = parts;
  if (!header || !payload || !sig) return false;
  const expected = createHmac("sha256", secret).update(`${header}.${payload}`).digest("base64url");
  const sigBuf = Buffer.from(sig);
  const expBuf = Buffer.from(expected);
  if (sigBuf.length !== expBuf.length || !timingSafeEqual(sigBuf, expBuf)) return false;
  try {
    const decoded = JSON.parse(base64UrlDecode(payload)) as { exp?: unknown; scope?: unknown };
    return decoded.scope === "public" && typeof decoded.exp === "number" && decoded.exp > nowSeconds;
  } catch {
    return false;
  }
}

export function verifyApiKey(header: string | undefined, keys: readonly string[]): boolean {
  if (!header || !keys.length) return false;
  const match = /^Api-Key\s+([^\s]+)$/i.exec(header.trim());
  if (!match?.[1]) return false;
  const provided = Buffer.from(match[1]);
  for (const key of keys) {
    const candidate = Buffer.from(key);
    if (provided.length === candidate.length && timingSafeEqual(provided, candidate)) {
      return true;
    }
  }
  return false;
}

export function verifyPublicAuthorization(request: IncomingMessage, config: PublicServerConfig): boolean {
  if (!config.authRequired) return true;
  const header = request.headers.authorization;
  if (typeof header !== "string" || !header.trim()) return false;
  if (verifyApiKey(header, config.apiKeys)) return true;
  const bearer = /^Bearer\s+([^\s]+)$/i.exec(header.trim());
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
