import { readFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { reportUnexpectedError } from "./error-reporting.ts";
import { multipart } from "./http.ts";
import type { RequestOptions } from "./http.ts";
import { splitPack } from "./media.ts";
import { TransferError } from "./model.ts";
import { getTelegramToken, telegramCall } from "./providers/telegram.ts";
import { detectSource, PROVIDERS, RECEIVER_CATALOG } from "./registry.ts";
import { FiestaStore } from "./tracker.ts";
import type { ExportRecord, SyncResult, TrackedPack, TrackedPartStatus } from "./tracker.ts";

const POLL_TIMEOUT_SECONDS = 25;
const MAX_BOT_UPLOAD_BYTES = 49 * 1024 * 1024;
const HELP_TEXT = `Sticker Fiesta Bot

• Forward a Telegram sticker or paste a pack link to export for WhatsApp.
• /export mobile [link_or_set] — get one collection file for Sticker Fiesta. Also works as a reply to a Telegram sticker.
• /export <provider> [link_or_set] [target] — export a pack or reply to a sticker with /export signal.
• /track [link_or_set] [provider] [target] — track a pack and receive updates automatically.
• /sync — check tracked packs now.
• /list — view tracked packs.
• /untrack <id> — stop tracking a pack.
• /providers — list supported destinations.

Open .wastickers in Sticker Maker Studio (iOS) or Sticker Maker (Android) to add them to WhatsApp. For more than 30 stickers, open the combined ZIP in Sticker Fiesta to restore the collection. Unzip it to use the numbered parts with Sticker Maker. If the combined ZIP exceeds the upload limit, the bot sends the parts that fit.`;

type ChatId = number | string;
interface TelegramMessage {
  chat?: { id?: ChatId };
  from?: { id?: number; username?: string; first_name?: string; last_name?: string };
  message_id?: number;
  text?: string;
  sticker?: { set_name?: string };
  reply_to_message?: { sticker?: { set_name?: string } };
}

export interface TelegramUpdate {
  update_id?: number;
  message?: TelegramMessage;
}

export interface BotClient {
  getUpdates(offset?: number, timeout?: number, signal?: AbortSignal): TelegramUpdate[] | Promise<TelegramUpdate[]>;
  sendMessage(chatId: ChatId, text: string, replyTo?: number, options?: { replyMarkup?: Record<string, unknown>; parseMode?: "HTML" | "MarkdownV2" }): unknown;
  sendDocument(chatId: ChatId, filename: string, data: Buffer, caption?: string, replyTo?: number): unknown;
}

export function parseAllowedUsers(raw?: string | null): Set<number> {
  const users = new Set<number>();
  for (const part of (raw ?? "").split(",")) {
    const value = part.trim();
    if (!value) continue;
    if (!/^\d{1,20}$/.test(value) || !Number.isSafeInteger(Number(value))) {
      throw new TransferError("TELEGRAM_ALLOWED_USERS must be comma-separated numeric Telegram user IDs.");
    }
    users.add(Number(value));
  }
  return users;
}

export function formatProvidersList(): string {
  const lines = ["Supported destination providers:"];
  for (const [category, heading] of [
    ["whatsapp", "WhatsApp / Sticker Fiesta"],
    ["download", "Downloadable packs & artwork"],
    ["publish", "Direct API publish (requires target & env token)"],
  ]) {
    lines.push(`\n${heading}:`);
    for (const info of RECEIVER_CATALOG.filter((item) => item.category === category)) {
      const hint = info.target_hint ? ` (target: ${info.target_hint})` : "";
      lines.push(`• ${info.id}${hint} — ${info.label}`);
    }
  }
  return lines.join("\n");
}

export class TelegramBotClient implements BotClient {
  private readonly token: string;

  constructor(token: string) {
    this.token = token;
  }

  call(action: string, options?: RequestOptions): Promise<unknown> {
    return telegramCall(this.token, action, options);
  }

  async getUpdates(offset = 0, timeout = POLL_TIMEOUT_SECONDS, signal?: AbortSignal): Promise<TelegramUpdate[]> {
    const query: Record<string, number | string> = { timeout, allowed_updates: '["message"]' };
    if (offset > 0) query.offset = offset;
    const result = await this.call("getUpdates", { query, timeoutMs: (timeout + 15) * 1000, signal });
    return Array.isArray(result) ? result : [];
  }

  sendMessage(chatId: ChatId, text: string, replyTo?: number, options?: { replyMarkup?: Record<string, unknown>; parseMode?: "HTML" | "MarkdownV2" }): Promise<unknown> {
    return this.call("sendMessage", {
      method: "POST",
      payload: {
        chat_id: chatId,
        text: text.slice(0, 4096),
        reply_to_message_id: replyTo,
        ...(options?.parseMode ? { parse_mode: options.parseMode } : {}),
        ...(options?.replyMarkup ? { reply_markup: options.replyMarkup } : {}),
      },
    });
  }

  sendDocument(chatId: ChatId, filename: string, data: Buffer, caption = "", replyTo?: number): Promise<unknown> {
    const fields: Record<string, string> = { chat_id: String(chatId) };
    if (caption) fields.caption = caption.slice(0, 1024);
    if (replyTo !== undefined) fields.reply_to_message_id = String(replyTo);
    const { body, contentType } = multipart(fields, {
      document: { filename, data, contentType: filename.endsWith(".zip") ? "application/zip" : "application/octet-stream" },
    });
    return this.call("sendDocument", {
      method: "POST", headers: { "Content-Type": contentType }, data: body, timeoutMs: 120_000,
    });
  }
}

function detectBotSource(value: string): [string, string] {
  const [source, reference] = detectSource(value);
  if (source === "whatsapp" && !/^https?:\/\//i.test(reference)) {
    throw new TransferError("Enter a WhatsApp pack link beginning with https://.");
  }
  return [source, reference];
}

function validReceiver(name: string): boolean {
  return Boolean(PROVIDERS[name]?.write || PROVIDERS[name]?.publish);
}

export class StickerFiestaBot {
  readonly store: FiestaStore;
  readonly client: BotClient;
  private readonly allowedUsers: ReadonlySet<number>;
  private readonly defaultReceiver: string;

  constructor(store: FiestaStore, client: BotClient,
    { allowedUsers = new Set<number>(), defaultReceiver = "whatsapp" }: {
      allowedUsers?: ReadonlySet<number>; defaultReceiver?: string;
    } = {}) {
    this.store = store;
    this.client = client;
    this.allowedUsers = new Set(allowedUsers);
    this.defaultReceiver = defaultReceiver;
  }

  private async bundleForTelegram(record: ExportRecord): Promise<[string, Buffer] | null> {
    if (record.files.reduce((sum, file) => sum + file.size, 0) >= MAX_BOT_UPLOAD_BYTES) return null;
    const bundle = await this.store.bundleExportZip(record.token);
    if (!bundle || bundle.size > MAX_BOT_UPLOAD_BYTES) return null;
    const chunks: Uint8Array[] = [];
    let size = 0;
    for await (const chunk of bundle.body) {
      size += chunk.length;
      if (size > MAX_BOT_UPLOAD_BYTES) return null;
      chunks.push(chunk);
    }
    return [bundle.name, Buffer.concat(chunks, size)];
  }

  private async deliverExport(chatId: ChatId, record: ExportRecord, prefix = "", replyTo?: number,
    tracked?: TrackedPack): Promise<boolean> {
    if (record.publish_result) {
      await this.client.sendMessage(chatId,
        `${prefix}${record.title} (${record.sticker_count} stickers) published to ${record.receiver}:\n${record.publish_result}`, replyTo);
      return true;
    }
    if (!record.files.length) {
      await this.client.sendMessage(chatId, `${prefix}Export completed, but no downloadable files were created.`, replyTo);
      return false;
    }
    const total = record.files.length;
    const whatsappParts = record.receiver === "whatsapp" && total > 1
      ? splitPack(Array.from({ length: record.sticker_count })) : [];
    const stickerTotal = `${record.sticker_count} ${record.sticker_count === 1 ? "sticker" : "stickers"}`;
    const parts = JSON.parse(tracked?.last_notified_parts ?? "{}") as Partial<Record<number | "bundle", TrackedPartStatus>>;
    if (parts.bundle === "sent") return true;
    if (whatsappParts.length === total && total > 1 && Object.keys(parts).length === 0) {
      const bundle = await this.bundleForTelegram(record);
      if (bundle) {
        const [filename, data] = bundle;
        const caption = `${prefix}${record.title} (${stickerTotal} · ${total} parts)\n` +
          "Open the ZIP in Sticker Fiesta to restore the whole collection. For Sticker Maker, unzip it and add each numbered part in WhatsApp.";
        await this.client.sendDocument(chatId, filename, data, caption, replyTo);
        return !tracked || this.store.recordTrackedPartStatus(tracked.id, record.token, "bundle", "sent");
      }
    }
    let complete = true;
    for (const [index, file] of record.files.entries()) {
      if (parts[index] === "sent") continue;
      if (file.size > MAX_BOT_UPLOAD_BYTES) {
        complete = false;
        if (parts[index] !== "warned") {
          await this.client.sendMessage(chatId, `${file.download_name} exceeds Telegram's 50 MB bot upload limit.`, replyTo);
          if (tracked && !this.store.recordTrackedPartStatus(tracked.id, record.token, index, "warned")) return false;
        }
        continue;
      }
      const data = await readFile(file.path);
      const part = total > 1 ? `Part ${index + 1}/${total} · ` : "";
      const partCount = whatsappParts.length === total ? whatsappParts[index].length : 0;
      const whatsappCount = partCount ? `${partCount} of ${stickerTotal}` : `${stickerTotal} total`;
      const wholeCollection = record.receiver === "whatsapp" && total > 1 && index === 0 && !tracked
        ? "\nTo get one file for Sticker Fiesta, send /export mobile with the pack link or reply to the original sticker." : "";
      const caption = record.receiver === "whatsapp"
        ? `${prefix}${record.title} (${part}${whatsappCount})\nOpen in Sticker Maker Studio (iOS) or Sticker Maker (Android) → Add to WhatsApp.${wholeCollection}`
        : record.receiver === "mobile"
          ? `${prefix}${record.title} (${stickerTotal} total)\nOpen in Sticker Fiesta (iPhone/Android) → Add to WhatsApp.`
          : `${prefix}${record.title} — ${part}${record.receiver} export (${record.sticker_count} stickers).`;
      await this.client.sendDocument(chatId, file.download_name, data, caption, index === 0 ? replyTo : undefined);
      if (tracked && !this.store.recordTrackedPartStatus(tracked.id, record.token, index, "sent")) return false;
    }
    return complete;
  }

  private async notifyTracked(chatId: ChatId, result: SyncResult, prefix: string, replyTo?: number): Promise<boolean> {
    const { export: record, tracked: { id } } = result;
    if (result.error || !record) return false;
    return this.store.deliverTracked(id, String(chatId), record.token,
      (current, latest) => this.deliverExport(chatId, latest, prefix, replyTo, current));
  }

  async handleUpdate(update: TelegramUpdate): Promise<void> {
    const message = update?.message;
    const chatId = message?.chat?.id;
    if (!message || (typeof chatId !== "string" && typeof chatId !== "number")) return;
    const replyTo = message.message_id;
    if (this.allowedUsers.size && !this.allowedUsers.has(message.from?.id ?? NaN)) {
      await this.client.sendMessage(chatId, "This Sticker Fiesta bot is restricted to authorized users.", replyTo);
      return;
    }
    try {
      if (message.sticker) {
        const ref = typeof message.sticker.set_name === "string" ? message.sticker.set_name.trim() : "";
        if (!ref) {
          await this.client.sendMessage(chatId,
            "That sticker is not attached to a Telegram sticker set. Send a sticker from a named pack or paste a t.me/addstickers/ link.", replyTo);
          return;
        }
        if (!/^[A-Za-z0-9_]{1,64}$/.test(ref)) throw new TransferError("Invalid Telegram sticker set name.");
        this.store.addTracked("telegram", ref, this.defaultReceiver, { chatId: String(chatId) });
        const apiUrl = (process.env.API_URL ?? process.env.STICKER_FIESTA_URL ?? "https://sticker-fiesta-api.fly.dev")
          .trim()
          .replace(/\/+$/, "");
        const baseUrl = URL.parse(apiUrl);
        if (!baseUrl || !["http:", "https:"].includes(baseUrl.protocol)) {
          throw new TransferError("The Sticker Fiesta server URL is invalid.");
        }
        baseUrl.pathname = `${baseUrl.pathname.replace(/\/+$/, "")}/open/pack/${ref}`;
        baseUrl.search = "";
        baseUrl.hash = "";
        const openUrl = baseUrl.href.replaceAll("&", "&amp;").replaceAll('"', "&quot;");
        await this.client.sendMessage(
          chatId,
          `Open this Telegram pack in Sticker Fiesta:\n<a href="${openUrl}">Open in Sticker Fiesta</a>`,
          replyTo,
          { parseMode: "HTML" },
        );
        return;
      }
      const body = typeof message.text === "string" ? message.text.trim() : "";
      if (!body) return;
      if (body.startsWith("/")) {
        await this.handleCommand(chatId, message, body);
      } else {
        const [source, reference] = detectBotSource(body);
        await this.exportPack(chatId, source, reference, this.defaultReceiver, "", replyTo);
      }
    } catch (error) {
      const reason = error instanceof TransferError ? error.message : "Request failed.";
      await this.client.sendMessage(chatId, `Could not complete request: ${reason}`, replyTo);
    }
  }

  private async exportPack(chatId: ChatId, source: string, reference: string, receiver: string, target: string,
    replyTo?: number): Promise<void> {
    await this.client.sendMessage(chatId, `Converting ${reference} for ${receiver}…`, replyTo);
    const id = Number(chatId);
    const ownerId = Number.isSafeInteger(id) && id > 0 ? id : undefined;
    const record = await this.store.convertAndStore(source, reference, receiver, { target, generatePreviews: false, ownerId });
    await this.deliverExport(chatId, record, "", replyTo);
  }

  private async handleCommand(chatId: ChatId, message: TelegramMessage, body: string): Promise<void> {
    const [rawCommand, ...args] = body.split(/\s+/);
    const command = rawCommand.split("@", 1)[0].toLowerCase();
    const replyTo = message.message_id;
    const send = (text: string) => this.client.sendMessage(chatId, text, replyTo);
    const stickerSet = message.reply_to_message?.sticker?.set_name;
    const repliedSet = typeof stickerSet === "string" ? stickerSet.trim() : "";
    const scope = { chatId: String(chatId) };

    switch (command) {
      case "/start": {
        const loginMatch = /^login_([A-Za-z0-9_-]{16,64})$/.exec(args[0] ?? "");
        if (loginMatch) {
          const userId = message.from?.id;
          if (typeof userId !== "number" || !Number.isSafeInteger(userId) || userId <= 0) {
            await send("Could not identify your Telegram account. Try signing in again from Sticker Fiesta.");
            return;
          }
          const fullName = [message.from?.first_name, message.from?.last_name]
            .filter((part): part is string => typeof part === "string" && Boolean(part.trim()))
            .join(" ");
          const approved = this.store.approveAuthChallenge(loginMatch[1], {
            id: userId,
            username: message.from?.username,
            name: fullName,
          });
          if (approved) {
            await send("Signed in to Sticker Fiesta! 🎉\n\nDrop any sticker into this chat to add its pack, or return to the app to view your packs.");
          } else {
            await send("This sign-in link has expired. Return to Sticker Fiesta and tap Connect with Telegram again.");
          }
          return;
        }
        await send(HELP_TEXT);
        return;
      }
      case "/help":
        await send(HELP_TEXT);
        return;
      case "/providers":
        await send(formatProvidersList());
        return;
      case "/export":
      case "/to": {
        const [rawReceiver, ref, ...rest] = args;
        const receiver = rawReceiver?.toLowerCase();
        if (!receiver) {
          await send("Usage: /export <provider> [link_or_set] [target]\nOr reply to a sticker with /export signal.");
          return;
        }
        if (!validReceiver(receiver)) {
          await send(`Unknown provider '${receiver}'. Send /providers to see all supported receivers.`);
          return;
        }
        const useReply = repliedSet && (!ref || (!rest.length && PROVIDERS[receiver]?.publish));
        if (!ref && !useReply) {
          await send(`Provide a sticker pack link or reply to a sticker: /export ${receiver} <link>`);
          return;
        }
        const [source, reference] = useReply ? ["telegram", repliedSet] : detectBotSource(ref);
        const target = useReply ? ref ?? "" : rest.join(" ");
        await this.exportPack(chatId, source, reference, receiver, target, replyTo);
        return;
      }
      case "/track": {
        if (!args.length && !repliedSet) {
          await send("Usage: /track <link_or_set> [provider] [target]\nOr reply to a sticker with /track [provider] [target].");
          return;
        }
        const useReply = repliedSet && (!args.length || validReceiver(args[0].toLowerCase()));
        const [source, reference] = useReply ? ["telegram", repliedSet] : detectBotSource(args[0]);
        const options = useReply ? args : args.slice(1);
        const receiver = options[0]?.toLowerCase() ?? this.defaultReceiver;
        if (!validReceiver(receiver)) {
          await send(`Unknown provider '${receiver}'. Send /providers to list options.`);
          return;
        }
        const item = this.store.addTracked(source, reference, receiver, { ...scope, target: options.slice(1).join(" ") });
        await send(`Tracking #${item.id}: ${reference} → ${receiver}. Checking now…`);
        const result = await this.store.syncTracked(item.id, { generatePreviews: false });
        if (result.busy) await send("This pack is already tracked and syncing.");
        else if (result.error) await send(`Initial sync failed: ${result.error}`);
        else await this.notifyTracked(chatId, result, `[Tracked #${item.id}] `, replyTo);
        return;
      }
      case "/list": {
        const items = this.store.listTracked(scope);
        const lines = items.map((item) => {
          const target = item.target ? ` (${item.target})` : "";
          const error = item.last_error ? ` — Error: ${item.last_error}` : "";
          return `• #${item.id}: ${item.title || item.reference} [${item.source} → ${item.receiver}${target}] (${item.sticker_count} stickers)${error}`;
        });
        await send(lines.length ? ["Tracked packs in this chat:", ...lines].join("\n")
          : "No packs are tracked in this chat yet. Send /track <link> or reply to a sticker with /track.");
        return;
      }
      case "/sync": {
        const results = await this.store.syncAll({ ...scope, generatePreviews: false });
        if (!results.length) {
          await send("No tracked packs to sync.");
          return;
        }
        let updated = 0;
        let repaired = 0;
        let errors = 0;
        let inProgress = 0;
        let duplicates = 0;
        for (const result of results) {
          const { id, reference } = result.tracked;
          if (result.busy) {
            inProgress += 1;
          } else if (result.duplicateOf) {
            duplicates += 1;
          } else if (result.error) {
            errors += 1;
            await this.client.sendMessage(chatId, `#${id} (${reference}) failed: ${result.error}`);
          } else {
            if (result.repaired) repaired += 1;
            try {
              const label = result.repaired ? "Restored" : "Updated";
              if (await this.notifyTracked(chatId, result, `[${label} #${id}] `) && !result.repaired) updated += 1;
            } catch {
              errors += 1;
              await this.client.sendMessage(chatId, `Could not deliver tracked pack #${id}. It will retry on the next sync.`);
            }
          }
        }
        const checked = results.length - inProgress - duplicates;
        const summary = [];
        if (checked) {
          const repairs = repaired ? `, ${repaired} repaired` : "";
          const failures = errors ? `, ${errors} failed` : "";
          summary.push(`Checked ${checked} tracked ${checked === 1 ? "pack" : "packs"}: ${updated} updated${repairs}${failures}.`);
        }
        if (inProgress) {
          summary.push(`${inProgress} ${inProgress === 1 ? "pack" : "packs"} already syncing.`);
        }
        if (duplicates) {
          summary.push(`Skipped ${duplicates} duplicate ${duplicates === 1 ? "rule" : "rules"}.`);
        }
        await send(summary.join(" "));
        return;
      }
      case "/untrack": {
        const id = Number(args[0]?.replace(/^#+/, ""));
        if (!Number.isSafeInteger(id) || id < 1 || !/^#*\d+$/.test(args[0] ?? "")) {
          await send("Usage: /untrack <id> (see IDs with /list)");
          return;
        }
        const result = this.store.removeTracked(id, scope);
        if (result === "busy") {
          await send(`Wait for this pack to finish syncing, then try /untrack ${id} again.`);
        } else {
          await send(result === "removed" ? `Stopped tracking pack #${id}.`
            : `Tracked pack #${id} was not found in this chat.`);
        }
        return;
      }
      default:
        await send("Unknown command. Send /help to see available commands.");
    }
  }

  async checkAllAndNotify(): Promise<SyncResult[]> {
    const results: SyncResult[] = [];
    for (const item of this.store.listTracked()) {
      if (!item.chat_id || item.chat_id.startsWith("web:") || !this.store.getTracked(item.id)) continue;
      const result = await this.store.syncTracked(item.id, { generatePreviews: false });
      results.push(result);
      try {
        const chatId = Number(item.chat_id);
        const label = result.repaired ? "Restored" : "Auto-update";
        await this.notifyTracked(Number.isSafeInteger(chatId) ? chatId : item.chat_id,
          result, `[${label} #${item.id}] `);
      } catch {
        console.warn(`Could not deliver auto-update for tracked pack #${item.id}.`);
      }
    }
    return results;
  }

  async pollOnce({ timeout = POLL_TIMEOUT_SECONDS, signal }: { timeout?: number; signal?: AbortSignal } = {}): Promise<number> {
    let offset = Number(this.store.getState("telegram_update_offset", "0")) || 0;
    const updates = await this.client.getUpdates(offset, timeout, signal);
    if (!signal?.aborted) this.store.recordTelegramPoll();
    let processed = 0;
    for (const update of updates) {
      if (signal?.aborted) break;
      await this.handleUpdate(update);
      if (typeof update?.update_id === "number" && update.update_id >= offset) {
        offset = update.update_id + 1;
        this.store.setState("telegram_update_offset", String(offset));
      }
      processed += 1;
    }
    return processed;
  }
}

export async function runSyncLoop(task: () => Promise<unknown>, minutes: number, signal: AbortSignal): Promise<void> {
  if (minutes <= 0) return;
  while (!signal.aborted) {
    await delay(Math.max(60_000, minutes * 60_000), undefined, { signal }).catch(ignoreAbort);
    if (signal.aborted) break;
    try {
      await task();
    } catch (error) {
      if (!signal.aborted && !(error instanceof TransferError)) reportUnexpectedError(error, "sync");
      console.warn("Scheduled Sticker Fiesta sync failed.");
    }
  }
}

function ignoreAbort(error: unknown): void {
  if (!(error instanceof Error) || error.name !== "AbortError") throw error;
}

export async function startBotLoop(bot: StickerFiestaBot, { signal, checkIntervalMinutes = 60 }: {
  signal: AbortSignal; checkIntervalMinutes?: number;
}): Promise<void> {
  const poll = async () => {
    while (!signal.aborted) {
      try {
        await bot.pollOnce({ timeout: 10, signal });
      } catch {
        if (!signal.aborted) console.warn("Telegram poll failed.");
        await delay(5000, undefined, { signal }).catch(ignoreAbort);
      }
    }
  };
  await Promise.all([poll(), runSyncLoop(() => bot.checkAllAndNotify(), checkIntervalMinutes, signal)]);
}

export function onShutdown(controller: AbortController): { exitCode: () => number; dispose: () => void } {
  let code = 0;
  const onInterrupt = () => { code = 130; controller.abort(); };
  const onTerminate = () => controller.abort();
  process.once("SIGINT", onInterrupt);
  process.once("SIGTERM", onTerminate);
  return {
    exitCode: () => code,
    dispose: () => {
      process.off("SIGINT", onInterrupt);
      process.off("SIGTERM", onTerminate);
    },
  };
}

export async function serveTelegramBot(dataDir: string, { allowedUsersRaw, checkIntervalMinutes = 60 }: {
  allowedUsersRaw?: string; checkIntervalMinutes?: number;
} = {}): Promise<number> {
  const allowedUsers = parseAllowedUsers(allowedUsersRaw ?? process.env.TELEGRAM_ALLOWED_USERS);
  const client = new TelegramBotClient(getTelegramToken());
  const store = new FiestaStore(dataDir);
  const controller = new AbortController();
  const { signal } = controller;
  const shutdown = onShutdown(controller);
  try {
    const me = await client.call("getMe", { method: "GET", signal }).catch((error: unknown) => {
      if (signal.aborted) return null;
      throw error;
    }) as { username?: string } | null;
    if (signal.aborted) return shutdown.exitCode();
    if (typeof me?.username === "string" && /^[a-zA-Z0-9_]+$/.test(me.username)) {
      store.setState("telegram_bot_username", me.username);
    }
    console.log(`Sticker Fiesta Telegram bot listening as @${me?.username ?? "bot"}`);
    await startBotLoop(new StickerFiestaBot(store, client, { allowedUsers }), {
      signal, checkIntervalMinutes,
    });
    return shutdown.exitCode();
  } finally {
    controller.abort();
    shutdown.dispose();
    store.close();
  }
}
