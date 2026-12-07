import { createHash, createHmac, timingSafeEqual } from "node:crypto";
import { linkSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import http from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";
import { join } from "node:path";
import { TransferError } from "../model.ts";
import { isRecord, parseWhatsappLink } from "./whatsapp.ts";

type Message = Record<string, unknown>;
export type InboundMessage = Message & { phoneNumberId?: string };
const MAX_EVENT = 1024 * 1024;
const invalidPayload = () => new TransferError("Invalid WhatsApp webhook payload.");

export function inboundMessages(body: Buffer | string, phoneNumberId?: string): InboundMessage[] {
  let payload: unknown;
  try {
    payload = JSON.parse(typeof body === "string" ? body : body.toString("utf8"));
  } catch {
    throw invalidPayload();
  }
  if (!isRecord(payload)) throw invalidPayload();
  if (payload.object !== "whatsapp_business_account") return [];
  const messages: InboundMessage[] = [];
  function list(value: unknown): unknown[] {
    if (value === undefined) return [];
    if (!Array.isArray(value)) throw invalidPayload();
    return value;
  }
  for (const entry of list(payload.entry)) {
    if (!isRecord(entry)) throw invalidPayload();
    for (const change of list(entry.changes)) {
      if (!isRecord(change)) throw invalidPayload();
      if (change.field !== "messages") continue;
      const value = change.value ?? {};
      if (!isRecord(value)) throw invalidPayload();
      const receivingPhone = isRecord(value.metadata) ? value.metadata.phone_number_id : undefined;
      if (phoneNumberId !== undefined && (receivingPhone !== phoneNumberId || value.group_id)) continue;
      for (const message of list(value.messages)) {
        if (!isRecord(message)) throw invalidPayload();
        messages.push({ ...message, phoneNumberId: typeof receivingPhone === "string" ? receivingPhone : undefined });
      }
    }
  }
  return messages;
}

export function saveEvents(body: Buffer | string, directory: string): void {
  for (const message of inboundMessages(body)) {
    const id = message.id;
    if (typeof id !== "string" || !id.length || id.length > 512) continue;
    let content: Message;
    if (message.type === "text" && isRecord(message.text) && typeof message.text.body === "string") {
      let packId: string;
      try {
        packId = parseWhatsappLink(message.text.body.trim());
      } catch {
        continue;
      }
      content = { type: "text", text: { body: `https://wa.me/stickerpack/${packId}` } };
    } else if (message.type === "sticker" && isRecord(message.sticker) && typeof message.sticker.id === "string") {
      const sticker: Message = {};
      for (const key of ["id", "sha256", "mime_type"]) {
        if (typeof message.sticker[key] === "string") sticker[key] = message.sticker[key];
      }
      content = { type: "sticker", sticker };
    } else {
      continue;
    }
    const metadata = message.phoneNumberId ? { phone_number_id: message.phoneNumberId } : undefined;
    const event = {
      object: "whatsapp_business_account",
      entry: [{ changes: [{ field: "messages", value: { metadata, messages: [content] } }] }],
    };
    const target = join(directory, createHash("sha256").update(id).digest("hex") + ".json");
    const work = mkdtempSync(join(directory, ".whatsapp-"));
    try {
      const path = join(work, "event");
      writeFileSync(path, JSON.stringify(event), { mode: 0o600, flag: "wx" });
      try {
        linkSync(path, target);
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error;
      }
    } finally {
      rmSync(work, { recursive: true, force: true });
    }
  }
}

export function webhookRespond(response: ServerResponse, status: number, body = ""): void {
  response.writeHead(status, {
    "Content-Type": "text/plain; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
    "Cache-Control": "no-store",
  }).end(body);
}

export function safeEqual(a: string, b: string): boolean {
  const left = Buffer.from(a);
  const right = Buffer.from(b);
  return left.length === right.length && timingSafeEqual(left, right);
}

interface WebhookOptions {
  maxEvent?: number;
  acceptEvents?: (body: Buffer) => number;
}

export function webhookHandler(inbox: string, token: string, secret: string, options: WebhookOptions = {}) {
  const { maxEvent = MAX_EVENT, acceptEvents = (body) => { saveEvents(body, inbox); return 200; } } = options;
  return async (request: IncomingMessage, response: ServerResponse): Promise<void> => {
    const respond = (status: number, body?: string) => webhookRespond(response, status, body);
    if (request.method === "GET") {
      const [path, query] = (request.url ?? "").split(/\?(.*)/s, 2);
      if (path !== "/webhook") return respond(404);
      const params = new URLSearchParams(query);
      const challenge = params.get("hub.challenge") ?? "";
      const receivedToken = params.get("hub.verify_token") ?? "";
      if (params.getAll("hub.mode").length === 1 && params.get("hub.mode") === "subscribe" &&
          /^[0-9]{1,100}$/.test(challenge) && safeEqual(receivedToken, token)) return respond(200, challenge);
      return respond(403);
    }
    if (request.method !== "POST" || request.url !== "/webhook") return respond(404);
    const length = request.headers["content-length"] ?? "";
    if (!/^[0-9]{1,7}$/.test(length) || Number(length) < 1 || Number(length) > maxEvent) {
      request.resume();
      return respond(413);
    }
    try {
      const chunks: Buffer[] = [];
      for await (const chunk of request) chunks.push(chunk);
      const body = Buffer.concat(chunks);
      const expected = "sha256=" + createHmac("sha256", secret).update(body).digest("hex");
      const signature = request.headers["x-hub-signature-256"];
      if (body.length !== Number(length) || typeof signature !== "string" || !safeEqual(signature, expected)) {
        return respond(403);
      }
      respond(acceptEvents(body));
    } catch (error) {
      if (!response.destroyed) respond(error instanceof TransferError ? 400 : 500);
    }
  };
}

export function createWebhookServer(inbox: string, token: string, secret: string, options?: WebhookOptions): http.Server {
  const server = http.createServer(webhookHandler(inbox, token, secret, options));
  server.setTimeout(10_000, (socket) => socket.destroy());
  return server;
}

export function listenWebhook(server: http.Server, port: number, host = "127.0.0.1"): Promise<number> {
  return new Promise((resolve, reject) => {
    let exitCode = 0;
    const interrupt = () => {
      exitCode = 130;
      server.close();
    };
    const terminate = () => { server.close(); };
    const cleanup = () => {
      process.removeListener("SIGINT", interrupt);
      process.removeListener("SIGTERM", terminate);
    };
    server.once("error", (error) => { cleanup(); reject(error); });
    server.once("close", () => { cleanup(); resolve(exitCode); });
    server.listen(port, host, () => {
      process.once("SIGINT", interrupt);
      process.once("SIGTERM", terminate);
      const address = server.address();
      if (address && typeof address === "object") {
        const listeningHost = address.family === "IPv6" ? `[${address.address}]` : address.address;
        console.log(`Listening on http://${listeningHost}:${address.port}/webhook`);
      }
    });
  });
}

export async function serveWebhook(inbox: string, port: number): Promise<number> {
  const token = process.env.WHATSAPP_WEBHOOK_VERIFY_TOKEN;
  const secret = process.env.WHATSAPP_APP_SECRET;
  if (!token || !secret) throw new TransferError("Set WHATSAPP_WEBHOOK_VERIFY_TOKEN and WHATSAPP_APP_SECRET.");
  mkdirSync(inbox, { mode: 0o700, recursive: true });
  return listenWebhook(createWebhookServer(inbox, token, secret), port);
}
