"""Transfer a sticker collection between providers."""

import argparse
from dataclasses import replace
from functools import partial
import hashlib
import math
from pathlib import Path
import sys
import time

from tools import export_wastickers as legacy

from . import registry, whatsapp_webhook
from .model import TransferError
from .registry import PROVIDERS
from .transfer import deliver


def interval(value):
    try:
        minutes = float(value)
    except ValueError:
        raise argparse.ArgumentTypeError("enter a number of minutes") from None
    if not math.isfinite(minutes) or minutes < 1:
        raise argparse.ArgumentTypeError("enter an interval of one minute or longer")
    return minutes


def positive_integer(value):
    try:
        cycles = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError("enter a positive number of cycles") from None
    if cycles < 1:
        raise argparse.ArgumentTypeError("enter a positive number of cycles")
    return cycles


def run_transfer(args):
    source = PROVIDERS[args.source]
    receiver = PROVIDERS[args.receiver]
    if receiver.publish and args.watch:
        raise TransferError("Watch mode is available for file receivers. Publishing to an API is a one-shot transfer.")
    if args.cycles is not None and not args.watch:
        raise TransferError("Use --cycles with --watch.")
    if receiver.publish and not args.target:
        raise TransferError("This receiver requires --target. See the provider's target syntax in the README.")
    if receiver.publish is None and receiver.write is None:
        raise TransferError("This provider currently has no pack receiver.")

    cycle = 0
    try:
        while True:
            cycle += 1
            failed = False
            try:
                reference = args.ref
                if args.ref_file:
                    try:
                        with args.ref_file.expanduser().open(encoding="utf-8") as file:
                            reference = file.read(4097).strip()
                    except UnicodeError:
                        raise TransferError("The source reference file must be UTF-8 text.") from None
                    if not reference or len(reference) > 4096:
                        raise TransferError("The source reference file needs one reference up to 4096 characters.")
                pack = source.read(reference)
                if args.title:
                    pack = replace(pack, title=args.title)
                if receiver.publish:
                    print(receiver.publish(pack, args.target), flush=True)
                else:
                    target = Path(args.target or "exports/transfers").expanduser()
                    variant = ""
                    write = receiver.write
                    if args.receiver == "mobile":
                        if (args.source in {"whatsapp", "whatsapp-business"}
                                and pack.source.startswith("https://wa.me/stickerpack/")):
                            identity = f"whatsapp\0{pack.source}"
                        else:
                            identity = f"{args.source}\0{reference}"
                        variant = hashlib.sha256(identity.encode()).hexdigest()
                        write = partial(write, identity=variant)
                    delivery = deliver(pack, args.receiver, target, write, variant=variant)
                    action = "Exported" if delivery.changed else "Unchanged"
                    print(f"{action} {len(pack.stickers)} stickers to {delivery.directory}", flush=True)
            except (TransferError, legacy.ExportError, OSError) as error:
                failed = True
                # Avoid traceback output containing local credentials or provider-provided inputs.
                reason = error.strerror if isinstance(error, OSError) else str(error)
                print(f"Transfer failed: {reason or 'file access error'}", file=sys.stderr, flush=True)
            if not args.watch or cycle == args.cycles:
                return int(failed)
            time.sleep(args.watch * 60)
    except KeyboardInterrupt:
        return 130


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("providers", help="show supported sources and receivers")
    webhook = commands.add_parser("capture-whatsapp", help="receive signed WhatsApp messages into a local inbox")
    webhook.add_argument("--inbox", required=True, type=Path, help="private local directory for webhook records")
    webhook.add_argument("--port", type=int, default=8766, help="loopback port behind an HTTPS reverse proxy")
    bot = commands.add_parser("whatsapp-bot", help="serve WhatsApp pack import replies")
    bot.add_argument("--inbox", required=True, type=Path, help="private local directory for bot data and pack files")
    bot.add_argument("--port", type=int, default=8766, help="loopback port behind an HTTPS reverse proxy")
    bot.add_argument("--public-base-url", help="public HTTPS origin used for pack download links")
    tg_bot = commands.add_parser("telegram-bot", help="run the interactive Telegram bot (.wastickers and all providers)")
    tg_bot.add_argument("--data", type=Path, default=Path("exports/fiesta-data"),
                        help="local directory for tracked packs and exports")
    tg_bot.add_argument("--allowed-users", help="comma-separated Telegram user IDs permitted to use the bot")
    tg_bot.add_argument("--check-interval", type=interval, default=60.0, metavar="MINUTES",
                        help="how often to check tracked packs for updates (default: 60 minutes)")
    web = commands.add_parser("web", help="run the mobile-friendly Sticker Fiesta web app")
    web.add_argument("--data", type=Path, default=Path("exports/fiesta-data"),
                     help="local directory for tracked packs, previews, and exports")
    web.add_argument("--host", default="127.0.0.1", help="bind host (use 0.0.0.0 for LAN access from a phone)")
    web.add_argument("--port", type=int, default=8765, help="HTTP port (default: 8765)")
    web.add_argument("--sync-interval", type=interval, default=None, metavar="MINUTES",
                     help="optional background sync interval for tracked packs")
    combined = commands.add_parser("serve", help="run both the web app and Telegram bot sharing one tracker database")
    combined.add_argument("--data", type=Path, default=Path("exports/fiesta-data"),
                          help="local directory for tracked packs, previews, and exports")
    combined.add_argument("--host", default="127.0.0.1", help="web app bind host (use 0.0.0.0 for LAN access)")
    combined.add_argument("--port", type=int, default=8765, help="web app HTTP port (default: 8765)")
    combined.add_argument("--allowed-users", help="comma-separated Telegram user IDs permitted to use the bot")
    combined.add_argument("--sync-interval", type=interval, default=60.0, metavar="MINUTES",
                          help="background sync interval for tracked packs (default: 60 minutes)")
    transfer = commands.add_parser("transfer", help="read a pack and send it to a receiver")
    transfer.add_argument("--from", dest="source", required=True, choices=tuple(name for name in PROVIDERS if name != "mobile"))
    reference = transfer.add_mutually_exclusive_group(required=True)
    reference.add_argument("--ref", help="source link, ID or local file")
    reference.add_argument("--ref-file", type=Path, help="read the source link or ID from a UTF-8 file")
    transfer.add_argument("--to", dest="receiver", required=True, choices=tuple(
        name for name, provider in PROVIDERS.items() if provider.write is not None or provider.publish is not None
    ))
    transfer.add_argument("--target", help="output directory or receiver-specific destination")
    transfer.add_argument("--title", help="override the imported collection title")
    transfer.add_argument("--watch", type=interval, metavar="MINUTES", help="repeat a file export at this interval")
    transfer.add_argument("--cycles", type=positive_integer, help="limit the number of watch checks")
    args = parser.parse_args(argv)
    if args.command == "providers":
        print(f"{'Provider':<19} {'Source':<43} Receiver")
        for name, provider in sorted(PROVIDERS.items()):
            print(f"{name:<19} {provider.source:<43} {provider.destination}")
        return 0
    try:
        if args.command in {"capture-whatsapp", "whatsapp-bot"}:
            if not 1 <= args.port <= 65535:
                raise TransferError("Enter a port between 1 and 65535.")
            if args.command == "whatsapp-bot":
                from . import whatsapp_bot
                return whatsapp_bot.serve(args.inbox.expanduser(), args.port, args.public_base_url)
            return whatsapp_webhook.serve(args.inbox.expanduser(), args.port)
        if args.command == "telegram-bot":
            from . import telegram_bot
            return telegram_bot.serve(
                args.data.expanduser(),
                allowed_users_raw=args.allowed_users,
                check_interval_minutes=args.check_interval,
            )
        if args.command in {"web", "serve"}:
            if not 1 <= args.port <= 65535:
                raise TransferError("Enter a port between 1 and 65535.")
            from . import webapp
            return webapp.serve(
                args.data.expanduser(),
                host=args.host,
                port=args.port,
                sync_interval_minutes=args.sync_interval or 0.0,
                with_telegram_bot=(args.command == "serve"),
                allowed_users_raw=getattr(args, "allowed_users", None),
            )
        return run_transfer(args)
    except (TransferError, OSError) as error:
        parser.error(error.strerror if isinstance(error, OSError) else str(error))


if __name__ == "__main__":
    sys.exit(main())
