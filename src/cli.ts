#!/usr/bin/env node
import { realpathSync } from "node:fs";
import { open } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { parseArgs } from "node:util";
import { pathToFileURL } from "node:url";
import { flushErrorReporting, reportUnexpectedError, startErrorReporting } from "./error-reporting.ts";
import { createPack, TransferError } from "./model.ts";
import { serveWhatsappBot } from "./providers/whatsapp-bot.ts";
import { listWhatsappDesktopPacks, readWhatsappDesktopPack } from "./providers/whatsapp-desktop.ts";
import { serveWebhook } from "./providers/whatsapp-webhook.ts";
import { executeTransfer, PROVIDERS, readPack } from "./registry.ts";
import { onShutdown, serveTelegramBot } from "./telegram-bot.ts";
import { expandHome } from "./tracker.ts";
import { serveWebApp } from "./webapp.ts";

const HELP = `Transfer a sticker collection between providers.

Usage: node src/cli.ts <command> [options]

  providers
  transfer --from SOURCE (--ref REFERENCE | --ref-file FILE) --to RECEIVER
           [--target TARGET] [--title TITLE] [--watch MINUTES] [--cycles COUNT]
  whatsapp-desktop-packs --database FILE
  transfer --from whatsapp-desktop --database FILE --assets DIRECTORY --pack-id ID
           --to RECEIVER [--target TARGET] [--title TITLE]
  web [--data DIRECTORY] [--host HOST] [--port PORT] [--sync-interval MINUTES]
  telegram-bot [--data DIRECTORY] [--allowed-users IDS] [--check-interval MINUTES]
  serve [--data DIRECTORY] [--host HOST] [--port PORT] [--allowed-users IDS] [--sync-interval MINUTES]
  whatsapp-bot --inbox DIRECTORY [--host HOST] [--port PORT] [--public-base-url URL]
  capture-whatsapp --inbox DIRECTORY [--port PORT]`;

const option = { type: "string" } as const;
const commands = {
  providers: {},
  transfer: {
    from: option, ref: option, "ref-file": option, to: option, target: option, title: option, watch: option, cycles: option,
    database: option, assets: option, "pack-id": option,
  },
  "whatsapp-desktop-packs": { database: option },
  web: { data: option, host: option, port: option, "sync-interval": option },
  "telegram-bot": { data: option, "allowed-users": option, "check-interval": option },
  serve: { data: option, host: option, port: option, "allowed-users": option, "sync-interval": option },
  "whatsapp-bot": { inbox: option, host: option, port: option, "public-base-url": option },
  "capture-whatsapp": { inbox: option, port: option },
};

function boundedNumber(value: string, label: string, min: number, max = Infinity, integer = false): number {
  const number = value.trim() ? Number(value) : NaN;
  if (!Number.isFinite(number) || number < min || number > max || (integer && !Number.isSafeInteger(number))) {
    throw new TransferError(label);
  }
  return number;
}

function interval(value: string): number {
  return boundedNumber(value, "Enter an interval of one minute or longer.", 1);
}

async function readReferenceFile(filename: string): Promise<string> {
  const file = await open(expandHome(filename), "r");
  try {
    const data = Buffer.alloc(16_385);
    const { bytesRead } = await file.read(data, 0, data.length, 0);
    if (bytesRead === data.length) throw new TransferError("The source reference file needs one reference up to 4096 characters.");
    let reference: string;
    try {
      reference = new TextDecoder("utf-8", { fatal: true }).decode(data.subarray(0, bytesRead)).trim();
    } catch {
      throw new TransferError("The source reference file must be UTF-8 text.");
    }
    if (!reference || reference.length > 4096) throw new TransferError("The source reference file needs one reference up to 4096 characters.");
    return reference;
  } finally {
    await file.close();
  }
}

type Values = Record<string, string | undefined>;

function desktopSelection(values: Values, source: string) {
  const { database, assets, "pack-id": packId, ref, "ref-file": refFile } = values;
  if ([database, assets, packId].every((value) => value === undefined)) return null;
  if (source !== "whatsapp-desktop" || !database || !assets || !packId) {
    throw new TransferError("Use --database, --assets and --pack-id together with --from whatsapp-desktop.");
  }
  if (ref !== undefined || refFile !== undefined) {
    throw new TransferError("Use either a snapshot descriptor or --database, --assets and --pack-id.");
  }
  return { database, assets, packId };
}

async function runTransfer(values: Values): Promise<number> {
  const { from: source, to: receiver, target = "", title = "", ref, "ref-file": refFile } = values;
  if (!source || !PROVIDERS[source] || source === "mobile") throw new TransferError("Choose a supported source with --from.");
  const destination = receiver ? PROVIDERS[receiver] : undefined;
  if (!receiver || !(destination?.write || destination?.publish)) throw new TransferError("Choose a supported receiver with --to.");
  const snapshot = desktopSelection(values, source);
  if (!snapshot && (ref === undefined) === (refFile === undefined)) {
    throw new TransferError("Use exactly one of --ref and --ref-file.");
  }
  const watch = values.watch === undefined ? undefined : interval(values.watch);
  const cycles = values.cycles === undefined ? undefined
    : boundedNumber(values.cycles, "Enter a positive number of cycles.", 1, Infinity, true);
  if (cycles !== undefined && watch === undefined) throw new TransferError("Use --cycles with --watch.");
  if (destination.publish && watch !== undefined) throw new TransferError("Publishing to an API is a one-shot transfer.");
  if (destination.publish && !target.trim()) throw new TransferError("This receiver requires --target.");

  const controller = new AbortController();
  const shutdown = onShutdown(controller);
  try {
    for (let cycle = 1; !controller.signal.aborted; cycle += 1) {
      let failed = false;
      try {
        const reference = snapshot ? snapshot.packId : refFile === undefined ? ref! : await readReferenceFile(refFile);
        const pack = snapshot
          ? await readWhatsappDesktopPack(snapshot.database, snapshot.assets, snapshot.packId)
          : await readPack(source, reference, { title });
        const titledPack = snapshot && title.trim() ? createPack({ ...pack, title: title.trim() }) : pack;
        const [delivery, result] = await executeTransfer(titledPack, source, reference, receiver, {
          outputDir: expandHome(destination.publish ? "exports/transfers" : target || "exports/transfers"), target,
        });
        if (delivery) {
          console.log(`${delivery.changed ? "Exported" : "Unchanged"} ${pack.stickers.length} stickers to ${delivery.directory}`);
        } else {
          console.log(result);
        }
      } catch (error) {
        failed = true;
        console.error(`Transfer failed: ${error instanceof TransferError ? error.message : "file access error"}`);
      }
      if (controller.signal.aborted) break;
      if (watch === undefined || cycle === cycles) return failed ? 1 : 0;
      try {
        await delay(watch * 60_000, undefined, { signal: controller.signal });
      } catch (error) {
        if (!controller.signal.aborted) throw error;
      }
    }
    return shutdown.exitCode();
  } finally {
    shutdown.dispose();
  }
}

export async function main(argv = process.argv.slice(2)): Promise<number> {
  const [command, ...args] = argv;
  if (command === "--help" || command === "-h" || args.includes("--help") || args.includes("-h")) {
    console.log(HELP);
    return 0;
  }
  if (!command || !Object.hasOwn(commands, command)) {
    throw new TransferError("Choose a command. Run node src/cli.ts --help for usage.");
  }
  const { values } = parseArgs({ args, options: commands[command as keyof typeof commands] }) as { values: Values };
  if (command === "providers") {
    console.log(`${"Provider".padEnd(19)} ${"Source".padEnd(44)} Receiver`);
    for (const [name, entry] of Object.entries(PROVIDERS).sort(([a], [b]) => a.localeCompare(b))) {
      if (entry) console.log(`${name.padEnd(19)} ${entry.source.padEnd(44)} ${entry.destination}`);
    }
    return 0;
  }
  if (command === "whatsapp-desktop-packs") {
    if (!values.database) throw new TransferError("Provide --database FILE for the WhatsApp snapshot.");
    console.log(JSON.stringify(await listWhatsappDesktopPacks(values.database), null, 2));
    return 0;
  }
  if (command === "transfer") return runTransfer(values);
  const data = expandHome(values.data ?? "exports/fiesta-data");
  const allowedUsersRaw = values["allowed-users"];
  if (command === "telegram-bot") {
    return serveTelegramBot(data, {
      allowedUsersRaw, checkIntervalMinutes: interval(values["check-interval"] ?? "60"),
    });
  }
  const isWebhook = command === "capture-whatsapp" || command === "whatsapp-bot";
  const port = boundedNumber(values.port ?? (isWebhook ? "8766" : "8765"), "Enter a port between 1 and 65535.", 1, 65535, true);
  if (isWebhook) {
    if (!values.inbox) throw new TransferError("Provide --inbox DIRECTORY.");
    const inbox = expandHome(values.inbox);
    return command === "whatsapp-bot"
      ? serveWhatsappBot(inbox, port, values["public-base-url"], values.host)
      : serveWebhook(inbox, port);
  }
  return serveWebApp(data, {
    port,
    host: values.host ?? "127.0.0.1",
    allowedUsersRaw,
    withTelegramBot: command === "serve",
    syncIntervalMinutes: values["sync-interval"] === undefined ? (command === "serve" ? 60 : 0)
      : interval(values["sync-interval"]),
  });
}

const isMain = import.meta.main ?? (process.argv[1] !== undefined
  && pathToFileURL(realpathSync(process.argv[1])).href === import.meta.url);

if (isMain) {
  startErrorReporting();
  try {
    process.exitCode = await main();
  } catch (error) {
    const expected = error instanceof TransferError || (error instanceof Error && "code" in error
      && String(error.code).startsWith("ERR_PARSE_ARGS"));
    if (!expected) reportUnexpectedError(error, "startup");
    const message = expected ? error.message : "Could not start Sticker Fiesta.";
    console.error(message);
    process.exitCode = 2;
  } finally {
    await flushErrorReporting();
  }
}
