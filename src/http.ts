/** Bounded HTTPS requests and multipart encoding for provider adapters. */

import crypto from "node:crypto";
import { MAX_ASSET_BYTES, TransferError } from "./model.ts";
import { checkPublicLiteral, fetchPublicHttps } from "./public-https.ts";

export const DEFAULT_TIMEOUT_MS = 30_000;
export const MAX_REDIRECTS = 5;

export class HTTPStatusError extends TransferError {
  readonly status: number;
  readonly retryAfter: number | null;
  readonly body: Buffer;

  constructor(status: number, url: string, retryAfter: number | null = null, body: Buffer = Buffer.alloc(0)) {
    const parsed = new URL(url);
    super(`${parsed.hostname} returned HTTP ${status}.`);
    this.name = "HTTPStatusError";
    this.status = status;
    this.retryAfter = retryAfter;
    this.body = body;
  }
}

export function splitHttps(url: string): URL {
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    throw new TransferError("Provider requests require a valid HTTPS URL.");
  }
  if (parsed.protocol !== "https:" || !parsed.hostname || parsed.username || parsed.password) {
    throw new TransferError("Provider requests require an HTTPS URL without embedded credentials.");
  }
  return parsed;
}

export interface RequestOptions {
  method?: string;
  headers?: Record<string, string>;
  query?: Record<string, string | number>;
  data?: Buffer | Uint8Array | string;
  payload?: unknown;
  limit?: number;
  timeoutMs?: number;
  signal?: AbortSignal;
  followRedirects?: boolean;
  redirectHosts?: ReadonlySet<string>;
  publicNetwork?: boolean;
}

export type FetchImpl = (url: string, init: RequestInit) => Promise<Response>;

let testFetch: FetchImpl | null = null;

export function setFetchForTesting(impl: FetchImpl | null): void {
  testFetch = impl;
}

const RETRY_AFTER_NUMERIC_RE = /^\d+(?:\.\d+)?$/;
const RETRY_AFTER_HTTP_DATE_RE = /^[A-Za-z]{3}/;
const MULTIPART_ESCAPE_RE = /["\r\n]/g;
const CRLF_BUF = Buffer.from("\r\n", "utf8");

function escapeMultipartName(val: string): string {
  return val.replace(MULTIPART_ESCAPE_RE, "_");
}

function parseRetryAfter(value: string | null): number | null {
  if (!value) return null;
  const trimmed = value.trim();
  if (RETRY_AFTER_NUMERIC_RE.test(trimmed)) {
    const seconds = Number(trimmed);
    return Number.isFinite(seconds) ? seconds : null;
  }
  const parsed = RETRY_AFTER_HTTP_DATE_RE.test(trimmed) ? Date.parse(trimmed) : NaN;
  if (Number.isFinite(parsed)) {
    return Math.max(0, Math.ceil((parsed - Date.now()) / 1000));
  }
  return null;
}

async function readBounded(response: Response, limit: number): Promise<Buffer> {
  if (!response.body) {
    const arr = new Uint8Array(await response.arrayBuffer());
    if (arr.byteLength > limit) {
      throw new TransferError("Provider response exceeded the allowed size limit.");
    }
    return Buffer.from(arr.buffer, arr.byteOffset, arr.byteLength);
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value) {
        total += value.byteLength;
        if (total > limit) {
          await reader.cancel();
          throw new TransferError("Provider response exceeded the allowed size limit.");
        }
        chunks.push(value);
      }
    }
  } finally {
    reader.releaseLock();
  }
  if (chunks.length === 1) {
    const only = chunks[0];
    return Buffer.from(only.buffer, only.byteOffset, only.byteLength);
  }
  return Buffer.concat(chunks, total);
}

export async function httpRequest(url: string, options: RequestOptions = {}): Promise<Buffer> {
  const {
    method = "GET",
    headers = {},
    query,
    data,
    payload,
    limit = MAX_ASSET_BYTES,
    timeoutMs = DEFAULT_TIMEOUT_MS,
    signal,
    followRedirects = false,
    redirectHosts,
    publicNetwork = false,
  } = options;

  let current = splitHttps(url);
  if (query) {
    for (const [key, value] of Object.entries(query)) {
      current.searchParams.set(key, String(value));
    }
  }

  let body: RequestInit["body"] | undefined;
  const reqHeaders: Record<string, string> = {
    "User-Agent": "StickerFiesta/1.0",
    ...headers,
  };
  if (payload !== undefined) {
    body = JSON.stringify(payload);
    let hasContentType = false;
    for (const k in reqHeaders) {
      if (k.toLowerCase() === "content-type") {
        hasContentType = true;
        break;
      }
    }
    if (!hasContentType) {
      reqHeaders["Content-Type"] = "application/json";
    }
  } else if (data !== undefined) {
    body = typeof data === "string"
      ? data
      : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  }

  for (let hop = 0; hop <= MAX_REDIRECTS; hop += 1) {
    signal?.throwIfAborted();
    if (publicNetwork) checkPublicLiteral(current);
    const controller = new AbortController();
    const requestSignal = signal ? AbortSignal.any([signal, controller.signal]) : controller.signal;
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
      const requestFetch = testFetch ?? (publicNetwork ? fetchPublicHttps : fetch);
      const response = await requestFetch(current.toString(), {
        method,
        headers: reqHeaders,
        body,
        redirect: "manual",
        signal: requestSignal,
      });

      const location = response.headers.get("location");
      if (response.status >= 300 && response.status < 400 && location) {
        await response.body?.cancel();
        if (!followRedirects || hop === MAX_REDIRECTS) {
          throw new TransferError(`${current.hostname} returned an unsupported redirect.`);
        }
        const next = splitHttps(new URL(location, current).toString());
        if (redirectHosts && !redirectHosts.has(next.host)) {
          throw new TransferError(`${current.hostname} redirected to an unsupported host.`);
        }
        if (next.origin !== current.origin) {
          for (const key in reqHeaders) {
            if (key.toLowerCase() === "authorization") delete reqHeaders[key];
          }
        }
        current = next;
        continue;
      }

      if (!response.ok) {
        let errBody: Buffer = Buffer.alloc(0);
        try {
          errBody = await readBounded(response, 64 * 1024);
        } catch {
          // Ignore oversized or unreadable error bodies.
        }
        throw new HTTPStatusError(
          response.status,
          current.toString(),
          parseRetryAfter(response.headers.get("retry-after")),
          errBody,
        );
      }

      return await readBounded(response, limit);
    } catch (error) {
      signal?.throwIfAborted();
      if (error instanceof TransferError) throw error;
      if (controller.signal.aborted) throw new TransferError(`The request timed out for ${current.hostname}.`);
      throw new TransferError(`Could not complete the request to ${current.hostname}.`);
    } finally {
      clearTimeout(timer);
    }
  }
  throw new TransferError("Too many redirects.");
}

export async function jsonRequest<T = unknown>(url: string, options: RequestOptions = {}): Promise<T> {
  const raw = await httpRequest(url, options);
  try {
    return JSON.parse(raw.toString("utf8")) as T;
  } catch {
    const parsed = splitHttps(url);
    throw new TransferError(`${parsed.hostname} returned invalid JSON.`);
  }
}

export interface MultipartFile {
  filename: string;
  contentType: string;
  data: Buffer | Uint8Array;
}

export function multipart(
  fields: Record<string, string>,
  files: Record<string, MultipartFile>,
): { body: Buffer; contentType: string } {
  const boundary = `----StickerFiesta${crypto.randomBytes(16).toString("hex")}`;
  const chunks: Buffer[] = [];
  let totalLength = 0;

  for (const [name, value] of Object.entries(fields)) {
    const part = Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="${escapeMultipartName(name)}"\r\n\r\n${value}\r\n`,
      "utf8",
    );
    chunks.push(part);
    totalLength += part.length;
  }
  for (const [name, file] of Object.entries(files)) {
    const header = Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="${escapeMultipartName(name)}"; filename="${escapeMultipartName(file.filename)}"\r\nContent-Type: ${file.contentType}\r\n\r\n`,
      "utf8",
    );
    const dataBuf = Buffer.isBuffer(file.data)
      ? file.data
      : Buffer.from(file.data.buffer, file.data.byteOffset, file.data.byteLength);
    chunks.push(header, dataBuf, CRLF_BUF);
    totalLength += header.length + dataBuf.length + CRLF_BUF.length;
  }
  const trailer = Buffer.from(`--${boundary}--\r\n`, "utf8");
  chunks.push(trailer);
  totalLength += trailer.length;
  return {
    body: Buffer.concat(chunks, totalLength),
    contentType: `multipart/form-data; boundary=${boundary}`,
  };
}
