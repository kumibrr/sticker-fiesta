import { lookup } from "node:dns";
import type { LookupAddress } from "node:dns";
import { request } from "node:https";
import { BlockList, isIP } from "node:net";
import type { LookupFunction } from "node:net";
import { pipeline, Readable } from "node:stream";
import type { Transform } from "node:stream";
import { createBrotliDecompress, createGunzip, createInflate, createZstdDecompress } from "node:zlib";
import { TransferError } from "./model.ts";

const nonPublic = new BlockList();
for (const [address, bits] of [
  ["0.0.0.0", 8], ["10.0.0.0", 8], ["100.64.0.0", 10], ["127.0.0.0", 8],
  ["169.254.0.0", 16], ["172.16.0.0", 12], ["192.0.0.0", 24], ["192.0.2.0", 24],
  ["192.88.99.0", 24], ["192.168.0.0", 16], ["198.18.0.0", 15], ["198.51.100.0", 24],
  ["203.0.113.0", 24], ["224.0.0.0", 4], ["240.0.0.0", 4],
] as const) {
  nonPublic.addSubnet(address, bits, "ipv4");
}
for (const [address, bits] of [
  ["2001::", 23], ["2001:db8::", 32], ["2002::", 16], ["3fff::", 20],
] as const) {
  nonPublic.addSubnet(address, bits, "ipv6");
}
const globalUnicast = new BlockList();
globalUnicast.addSubnet("2000::", 3, "ipv6");

function isPublicAddress(address: string): boolean {
  switch (isIP(address)) {
    case 4: return !nonPublic.check(address, "ipv4");
    case 6: return globalUnicast.check(address, "ipv6") && !nonPublic.check(address, "ipv6");
    default: return false;
  }
}

function publicAddressError(): TransferError {
  return new TransferError("Host the artwork at a public HTTPS address.");
}

export function checkPublicLiteral(url: URL): void {
  const address = url.hostname.replace(/^\[|\]$/g, "");
  if (isIP(address) && !isPublicAddress(address)) throw publicAddressError();
}

type ResolveAddresses = (hostname: string, callback: (
  error: NodeJS.ErrnoException | null, addresses: LookupAddress[],
) => void) => void;

export function publicLookup(
  resolveAddresses: ResolveAddresses = (hostname, callback) => lookup(hostname, { all: true }, callback),
): LookupFunction {
  return (hostname, options, callback) => {
    resolveAddresses(hostname, (error, addresses) => {
      if (error) return callback(error, []);
      if (!addresses.length || addresses.some(({ address }) => !isPublicAddress(address))) {
        return callback(publicAddressError(), []);
      }

      // These are the addresses Node will connect to, with TLS still checking the original host.
      const candidates = options.family
        ? addresses.filter(({ family }) => family === options.family)
        : addresses;
      if (!candidates.length) return callback(publicAddressError(), []);
      if (options.all) return callback(null, candidates);
      callback(null, candidates[0].address, candidates[0].family);
    });
  };
}

const lookupForConnection = publicLookup();

const decompressors = new Map<string, () => Transform>([
  ["br", createBrotliDecompress],
  ["deflate", createInflate],
  ["gzip", createGunzip],
  ["x-gzip", createGunzip],
  ["zstd", createZstdDecompress],
]);

function decodeBody(incoming: Readable, encoding: string): Readable {
  const encodings = encoding.toLowerCase().split(",").map((value) => value.trim());
  if (encodings.length > 5) throw new TransferError("The artwork host returned too many content encodings.");
  const decoders = encodings.map((value) => decompressors.get(value));
  if (!decoders.every((decoder) => decoder !== undefined)) return incoming;
  const streams = decoders.reverse().map((decoder) => decoder());
  pipeline([incoming, ...streams], () => {});
  return streams[streams.length - 1];
}

export async function fetchPublicHttps(url: string, init: RequestInit): Promise<Response> {
  if (init.method !== "GET" || init.body != null) {
    throw new TransferError("Public artwork requests require GET without a request body.");
  }
  return new Promise((resolve, reject) => {
    const req = request(url, {
      agent: false,
      lookup: lookupForConnection,
      signal: init.signal ?? undefined,
      headers: { "Accept-Encoding": "gzip, deflate, br", ...Object.fromEntries(new Headers(init.headers)) },
    }, (incoming) => {
      const status = incoming.statusCode ?? 502;
      const headers = new Headers();
      try {
        for (const [name, values] of Object.entries(incoming.headersDistinct)) {
          for (const value of values ?? []) headers.append(name, value);
        }
        const noBody = status === 204 || status === 205 || status === 304;
        if (noBody) incoming.destroy();
        const encoding = headers.get("content-encoding");
        const body = noBody
          ? null
          : Readable.toWeb(encoding ? decodeBody(incoming, encoding) : incoming) as ReadableStream<Uint8Array>;
        resolve(new Response(body, { status, headers }));
      } catch (error) {
        incoming.destroy();
        reject(error);
      }
    });
    req.once("error", reject);
    req.once("upgrade", (_response, socket) => {
      socket.destroy();
      reject(new TransferError("The artwork host returned an unsupported protocol upgrade."));
    });
    req.end();
  });
}
