import { jsonRequest, multipart } from "../http.ts";
import { imageInfo } from "../media.ts";
import { MAX_PACK_BYTES, TransferError } from "../model.ts";
import type { Pack } from "../model.ts";
import { preparedArtwork } from "../receivers.ts";
import { interruptedPublication } from "./publish-error.ts";
import { isRecord } from "./whatsapp.ts";

export async function writeGiphy(pack: Pack, target: string): Promise<string> {
  const token = process.env.GIPHY_API_KEY?.trim();
  if (!token) throw new TransferError("Set GIPHY_API_KEY for the GIPHY upload API.");
  const channel = process.env.GIPHY_CHANNEL?.trim();
  const tags = target === "-" ? "" : target.split(",").map((tag) => tag.trim()).filter(Boolean).join(",");
  if (tags.length > 512 || /[\x00-\x1f]/.test(tags)) {
    throw new TransferError("Supply comma-separated GIPHY tags or - for no tags.");
  }
  const fields: Record<string, string> = { api_key: token };
  if (channel) fields.username = channel;
  if (tags) fields.tags = tags;

  const uploads: Buffer[] = [];
  let total = 0;
  for await (const { sticker, data: artwork } of await preparedArtwork(pack, "giphy")) {
    if (!(await imageInfo(artwork)).animated) {
      throw new TransferError(`${sticker.name} is static. GIPHY's upload API expects animated GIF or video.`);
    }
    total += artwork.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("The prepared GIPHY artwork exceeds 128 MiB.");
    uploads.push(artwork);
  }

  const ids: string[] = [];
  for (const [index, artwork] of uploads.entries()) {
    const filename = `sticker-${String(index + 1).padStart(3, "0")}.gif`;
    try {
      const { body, contentType } = multipart(fields, { file: { filename, contentType: "image/gif", data: artwork } });
      const reply = await jsonRequest("https://upload.giphy.com/v1/gifs", {
        method: "POST", data: body, headers: { "Content-Type": contentType },
      });
      const id = isRecord(reply) && isRecord(reply.data) ? reply.data.id : null;
      if (typeof id !== "string" || !/^[A-Za-z0-9_-]{1,100}$/.test(id)) {
        throw new TransferError("GIPHY did not confirm the upload with an asset ID.");
      }
      ids.push(id);
    } catch (error) {
      interruptedPublication(error, {
        provider: "GIPHY", confirmed: ids.length, total: uploads.length, item: filename, destination: "GIPHY account", assetIDs: ids,
      });
    }
  }
  return "GIPHY upload IDs: " + ids.join(", ");
}
