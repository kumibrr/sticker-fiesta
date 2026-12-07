/** Validated pack metadata and ordered sticker assets. */

export const MAX_ASSET_BYTES = 16 * 1024 * 1024;
export const MAX_PACK_BYTES = 128 * 1024 * 1024;
export const MAX_STICKERS = 500;
export const STICKER_FIESTA_PACK_MIME = "application/vnd.stickerfiesta.pack+json";

export const FORMATS = new Set([
  "png",
  "jpeg",
  "webp",
  "gif",
  "apng",
  "tgs",
  "webm",
  "lottie",
  "was",
] as const);

export type StickerFormat =
  | "png"
  | "jpeg"
  | "webp"
  | "gif"
  | "apng"
  | "tgs"
  | "webm"
  | "lottie"
  | "was";

export class TransferError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "TransferError";
  }
}

export function validateText(
  value: unknown,
  field: string,
  options: { maximum?: number; allowEmpty?: boolean } = {},
): string {
  const { maximum = 256, allowEmpty = false } = options;
  if (typeof value !== "string" || value.length > maximum || (!allowEmpty && !value.trim())) {
    throw new TransferError(`Invalid ${field}.`);
  }
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code < 32 || code === 127) {
      throw new TransferError(`Invalid ${field}.`);
    }
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = i + 1 < value.length ? value.charCodeAt(i + 1) : 0;
      if (next < 0xdc00 || next > 0xdfff) {
        throw new TransferError(`Invalid ${field}.`);
      }
      i += 1;
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      throw new TransferError(`Invalid ${field}.`);
    }
  }
  return value;
}

export interface Sticker {
  readonly name: string;
  readonly data: Buffer;
  readonly format: StickerFormat;
  readonly emojis: readonly string[];
  readonly description: string;
}

export interface Pack {
  readonly title: string;
  readonly publisher: string;
  readonly stickers: readonly Sticker[];
  readonly source: string;
  readonly cover: Buffer | null;
}

export function createSticker(input: {
  name: string;
  data: Buffer | Uint8Array;
  format: StickerFormat;
  emojis?: readonly string[];
  description?: string;
}): Sticker {
  const name = validateText(input.name, "sticker name");
  const description = validateText(input.description ?? "", "sticker description", {
    maximum: 1024,
    allowEmpty: true,
  });
  if (!FORMATS.has(input.format)) {
    throw new TransferError("Unsupported sticker format.");
  }
  const data = Buffer.isBuffer(input.data) ? input.data : Buffer.from(input.data);
  if (data.length < 1 || data.length > MAX_ASSET_BYTES) {
    throw new TransferError("Sticker data is empty or exceeds 16 MiB.");
  }
  const emojis = input.emojis ?? [];
  if (!Array.isArray(emojis) || emojis.length > 32) {
    throw new TransferError("Invalid sticker emoji list.");
  }
  const validatedEmojis = emojis.map((emoji) =>
    validateText(emoji, "sticker emoji", { maximum: 32 }),
  );
  return Object.freeze({
    name,
    data,
    format: input.format,
    emojis: Object.freeze(validatedEmojis),
    description,
  });
}

export function createPack(input: {
  title: string;
  publisher?: string;
  stickers: readonly Sticker[];
  source?: string;
  cover?: Buffer | Uint8Array | null;
}): Pack {
  const title = validateText(input.title, "pack title");
  const publisher = validateText(input.publisher ?? "", "pack publisher", { allowEmpty: true });
  const source = validateText(input.source ?? "", "pack source", {
    maximum: 1024,
    allowEmpty: true,
  });
  if (!Array.isArray(input.stickers) || input.stickers.length < 1 || input.stickers.length > MAX_STICKERS) {
    throw new TransferError("A collection must contain between 1 and 500 stickers.");
  }
  const cover =
    input.cover == null
      ? null
      : Buffer.isBuffer(input.cover)
        ? input.cover
        : Buffer.from(input.cover);
  if (cover !== null && (cover.length < 1 || cover.length > MAX_ASSET_BYTES)) {
    throw new TransferError("Invalid pack cover.");
  }
  let total = cover?.length ?? 0;
  for (const sticker of input.stickers) {
    total += sticker.data.length;
  }
  if (total > MAX_PACK_BYTES) {
    throw new TransferError("The collection exceeds 128 MiB.");
  }
  return Object.freeze({
    title,
    publisher,
    stickers: Object.freeze([...input.stickers]),
    source,
    cover,
  });
}
