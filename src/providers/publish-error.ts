import { TransferError } from "../model.ts";

export function interruptedPublication(error: unknown, {
  provider, confirmed, total, item, destination, assetIDs,
}: {
  provider: string;
  confirmed: number;
  total: number;
  item: string;
  destination: string;
  assetIDs?: readonly string[];
}): never {
  if (!(error instanceof TransferError)) throw error;
  const ids = assetIDs?.length ? ` (${assetIDs.join(", ")})` : "";
  throw new TransferError(
    `${provider} confirmed ${confirmed} of ${total} uploads${ids}. Publishing stopped at ${item}. ` +
    `Check your ${destination} before retrying. ${error.message}`,
  );
}
