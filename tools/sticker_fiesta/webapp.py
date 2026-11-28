"""Mobile-friendly Sticker Fiesta web application for exporting and syncing packs across providers."""

from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import logging
import os
from pathlib import Path
import re
import signal as os_signal
import tempfile
import threading
import time
from urllib.parse import unquote, urlsplit

from . import registry
from .model import MAX_PACK_BYTES, TransferError
from .tracker import ExportRecord, FiestaStore, TrackedPack


LOG = logging.getLogger(__name__)
MAX_JSON_BYTES = 64 * 1024


def _serialize_export(record: ExportRecord) -> dict:
    return {
        "token": record.token,
        "source": record.source,
        "reference": record.reference,
        "receiver": record.receiver,
        "target": record.target,
        "title": record.title,
        "publisher": record.publisher,
        "sticker_count": record.sticker_count,
        "part_count": record.part_count,
        "publish_result": record.publish_result,
        "created_at": record.created_at,
        "files": [
            {
                "name": file.name,
                "download_name": file.download_name,
                "size": file.size,
                "url": f"/api/exports/{record.token}/file/{file.name}",
            }
            for file in record.files
        ],
        "bundle_url": f"/api/exports/{record.token}/bundle.zip" if len(record.files) > 1 else None,
        "previews": [
            f"/api/exports/{record.token}/preview/{index}.png"
            for index in range(record.preview_count)
        ],
    }


def _serialize_tracked(store: FiestaStore, item: TrackedPack) -> dict:
    export = store.get_export(item.last_export_token) if item.last_export_token else None
    return {
        "id": item.id,
        "source": item.source,
        "reference": item.reference,
        "receiver": item.receiver,
        "target": item.target,
        "title": item.title or item.reference,
        "sticker_count": item.sticker_count,
        "last_checked_at": item.last_checked_at,
        "last_changed_at": item.last_changed_at,
        "last_error": item.last_error,
        "last_publish_result": item.last_publish_result,
        "from_telegram_bot": bool(item.chat_id),
        "latest_export": _serialize_export(export) if export else None,
    }


def _providers_payload() -> dict:
    env = registry.env_status()
    receivers = [
        {
            "id": info.id,
            "label": info.label,
            "category": info.category,
            "description": info.description,
            "target_hint": info.target_hint,
            "env_vars": list(info.env_vars),
            "configured": all(env.get(var, False) for var in info.env_vars),
        }
        for info in registry.RECEIVER_CATALOG
    ]
    sources = [
        {
            **item,
            "env_vars": list(item["env_vars"]),
            "configured": all(env.get(var, False) for var in item["env_vars"]),
        }
        for item in registry.SOURCE_CATALOG
    ]
    return {"sources": sources, "receivers": receivers, "env": env}


INDEX_HTML = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Sticker Fiesta</title>
  <style>
    :root {
      --bg: #f4f7f1;
      --surface: #ffffff;
      --surface-soft: #e7f4ea;
      --ink: #15251f;
      --muted: #485e53;
      --green: #136c54;
      --green-dark: #0e5441;
      --border: #d6e3db;
      --error: #97342b;
      --error-bg: #fdeeee;
      --radius: 16px;
      --shadow: 0 2px 10px rgba(21, 37, 31, 0.05);
    }
    @media (prefers-color-scheme: dark) {
      :root {
        --bg: #0f1714;
        --surface: #16221d;
        --surface-soft: #1b3128;
        --ink: #ecf5f0;
        --muted: #9eb5aa;
        --green: #26a67d;
        --green-dark: #1d8a67;
        --border: #273a32;
        --error: #f87171;
        --error-bg: #3b1d1c;
        --shadow: 0 4px 18px rgba(0, 0, 0, 0.25);
      }
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: var(--bg);
      color: var(--ink);
      line-height: 1.45;
    }
    .wrap {
      max-width: 820px;
      margin: 0 auto;
      padding: 20px 16px 56px;
    }
    header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 18px;
    }
    .brand {
      display: flex;
      align-items: center;
      gap: 10px;
    }
    .logo {
      width: 38px;
      height: 38px;
      border-radius: 10px;
      background: var(--green);
      display: grid;
      place-items: center;
      color: #fff;
      font-weight: 800;
      font-size: 18px;
      flex-shrink: 0;
    }
    h1 { font-size: 22px; margin: 0; letter-spacing: -0.02em; }
    .subtitle { font-size: 13px; color: var(--muted); margin: 2px 0 0; }
    .card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: var(--radius);
      padding: 18px;
      box-shadow: var(--shadow);
      margin-bottom: 16px;
    }
    .card h2 {
      font-size: 18px;
      margin: 0 0 6px;
      letter-spacing: -0.01em;
    }
    .hint { font-size: 13px; color: var(--muted); margin: 0 0 14px; }
    .tabs {
      display: inline-flex;
      background: var(--bg);
      border: 1px solid var(--border);
      border-radius: 11px;
      padding: 3px;
      margin-bottom: 14px;
    }
    .tab {
      border: 0;
      background: transparent;
      color: var(--muted);
      padding: 7px 14px;
      border-radius: 8px;
      font-weight: 600;
      font-size: 13px;
      cursor: pointer;
    }
    .tab.active {
      background: var(--surface);
      color: var(--ink);
      box-shadow: 0 1px 4px rgba(0, 0, 0, 0.08);
    }
    .row {
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 12px;
      margin-bottom: 12px;
    }
    @media (max-width: 600px) {
      .row { grid-template-columns: 1fr; }
    }
    label {
      display: block;
      font-size: 12px;
      font-weight: 600;
      color: var(--muted);
      margin-bottom: 5px;
    }
    input[type="text"], select {
      width: 100%;
      padding: 11px 12px;
      border-radius: 11px;
      border: 1px solid var(--border);
      background: var(--bg);
      color: var(--ink);
      font-size: 15px;
    }
    input[type="file"] {
      width: 100%;
      padding: 10px;
      border: 1px dashed var(--border);
      border-radius: 11px;
      background: var(--bg);
      color: var(--ink);
    }
    .actions {
      display: flex;
      flex-wrap: wrap;
      gap: 10px;
      margin-top: 14px;
    }
    button.primary, a.btn-primary {
      background: var(--green);
      color: #fff;
      border: 0;
      border-radius: 11px;
      padding: 11px 18px;
      font-size: 15px;
      font-weight: 600;
      cursor: pointer;
      text-decoration: none;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
    }
    button.primary:hover, a.btn-primary:hover { background: var(--green-dark); }
    button.secondary, a.btn-secondary {
      background: var(--surface-soft);
      color: var(--green);
      border: 1px solid var(--border);
      border-radius: 11px;
      padding: 10px 14px;
      font-size: 14px;
      font-weight: 600;
      cursor: pointer;
      text-decoration: none;
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }
    button.danger {
      background: transparent;
      color: var(--error);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 8px 12px;
      font-size: 13px;
      font-weight: 600;
      cursor: pointer;
    }
    button:disabled { opacity: 0.55; cursor: not-allowed; }
    .status {
      margin-top: 12px;
      padding: 10px 12px;
      border-radius: 10px;
      font-size: 14px;
      display: none;
    }
    .status.info { display: block; background: var(--surface-soft); color: var(--ink); }
    .status.error { display: block; background: var(--error-bg); color: var(--error); }
    .receiver-note {
      font-size: 12px;
      color: var(--muted);
      margin-top: 4px;
    }
    .preview-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(72px, 1fr));
      gap: 8px;
      margin: 14px 0;
    }
    .preview-grid img {
      width: 100%;
      aspect-ratio: 1;
      object-fit: contain;
      background: var(--bg);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 4px;
    }
    .download-list {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      margin-top: 10px;
    }
    .pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      padding: 4px 9px;
      border-radius: 999px;
      border: 1px solid var(--border);
      background: var(--bg);
      color: var(--muted);
    }
    .pill.ok { color: var(--green); border-color: var(--green); background: var(--surface-soft); }
    .tracked-item {
      border: 1px solid var(--border);
      border-radius: 13px;
      padding: 13px;
      margin-top: 10px;
      background: var(--bg);
    }
    .tracked-top {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
    }
    .tracked-title { font-weight: 700; font-size: 15px; }
    .tracked-meta { font-size: 12px; color: var(--muted); margin-top: 2px; }
    .tracked-error { font-size: 13px; color: var(--error); margin-top: 6px; }
    .env-grid {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
    .hidden { display: none !important; }
    .section-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      margin-bottom: 6px;
    }
  </style>
</head>
<body>
  <div class="wrap">
    <header>
      <div class="brand">
        <div class="logo">SF</div>
        <div>
          <h1>Sticker Fiesta</h1>
          <p class="subtitle">Export Telegram &amp; sticker packs to WhatsApp (.wastickers) and every provider</p>
        </div>
      </div>
    </header>

    <section class="card">
      <h2>Convert &amp; export a sticker pack</h2>
      <p class="hint">
        WhatsApp packs export as <strong>.wastickers</strong> files (split into &le;30 stickers per part).
        On iPhone, open downloaded files in <strong>Sticker Maker Studio</strong>; on Android, open in <strong>Sticker Maker</strong>.
      </p>

      <div class="tabs" role="tablist">
        <button class="tab active" id="tab-link" type="button">From Link / Provider</button>
        <button class="tab" id="tab-upload" type="button">Upload File / ZIP</button>
      </div>

      <form id="convert-form">
        <div id="pane-link">
          <div class="row">
            <div>
              <label for="source">Source provider</label>
              <select id="source" name="source"></select>
            </div>
            <div>
              <label for="reference">Pack link or ID</label>
              <input id="reference" name="reference" type="text" placeholder="https://t.me/addstickers/HotCherry" />
            </div>
          </div>
        </div>

        <div id="pane-upload" class="hidden">
          <div style="margin-bottom: 12px;">
            <label for="upload-file">Sticker image, .wastickers, or creator ZIP</label>
            <input id="upload-file" type="file" accept=".zip,.wastickers,.png,.webp,.gif,.jpg,.jpeg,.tgs,.webm" />
          </div>
        </div>

        <div class="row">
          <div>
            <label for="receiver">Destination provider</label>
            <select id="receiver" name="receiver"></select>
            <div class="receiver-note" id="receiver-note"></div>
          </div>
          <div>
            <label for="title">Custom title (optional)</label>
            <input id="title" name="title" type="text" placeholder="Keep original pack title" />
          </div>
        </div>

        <div id="target-wrap" class="hidden" style="margin-bottom: 12px;">
          <label for="target">Destination target</label>
          <input id="target" name="target" type="text" placeholder="" />
        </div>

        <div class="actions">
          <button class="primary" id="convert-btn" type="submit">Export pack</button>
          <button class="secondary" id="track-btn" type="button">Track for updates</button>
        </div>
      </form>

      <div id="convert-status" class="status" role="status"></div>
    </section>

    <section class="card hidden" id="result-card">
      <div class="section-head">
        <h2 id="result-title">Export ready</h2>
        <span class="pill ok" id="result-meta"></span>
      </div>
      <div id="result-publish" class="status info hidden"></div>
      <div id="result-downloads" class="download-list"></div>
      <div id="result-previews" class="preview-grid"></div>
    </section>

    <section class="card">
      <div class="section-head">
        <h2>Tracked packs</h2>
        <button class="secondary" id="sync-all-btn" type="button">Sync all</button>
      </div>
      <p class="hint">Tracked packs check for changes and keep the latest export ready to download or publish.</p>
      <div id="tracked-list"></div>
    </section>

    <section class="card">
      <h2>Configured provider credentials</h2>
      <p class="hint">Set environment variables before starting Sticker Fiesta to enable API sources and direct publishers.</p>
      <div id="env-list" class="env-grid"></div>
    </section>
  </div>

  <script>
    const state = { mode: "link", providers: null };

    const $ = (id) => document.getElementById(id);

    function setStatus(msg, kind = "info") {
      const el = $("convert-status");
      if (!msg) { el.className = "status"; el.textContent = ""; return; }
      el.className = "status " + kind;
      el.textContent = msg;
    }

    function fmtSize(bytes) {
      if (bytes < 1024) return bytes + " B";
      if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + " KB";
      return (bytes / (1024 * 1024)).toFixed(2) + " MB";
    }

    function fmtTime(ts) {
      if (!ts) return "Never checked";
      return new Date(ts * 1000).toLocaleString();
    }

    function updateReceiverUI() {
      if (!state.providers) return;
      const id = $("receiver").value;
      const info = state.providers.receivers.find((r) => r.id === id);
      if (!info) return;
      let note = info.description;
      if (info.env_vars.length && !info.configured) {
        note += " Requires env: " + info.env_vars.join(", ") + ".";
      }
      $("receiver-note").textContent = note;
      const showTarget = info.category === "publish";
      $("target-wrap").classList.toggle("hidden", !showTarget);
      $("target").placeholder = info.target_hint || "Destination target";
    }

    function updateSourceHint() {
      if (!state.providers) return;
      const id = $("source").value;
      const info = state.providers.sources.find((s) => s.id === id);
      if (info) $("reference").placeholder = info.hint;
    }

    function renderResult(data) {
      $("result-card").classList.remove("hidden");
      $("result-title").textContent = data.title;
      const partsLabel = data.part_count > 1 ? ` · ${data.part_count} parts` : "";
      $("result-meta").textContent = `${data.sticker_count} stickers${partsLabel} · ${data.receiver}`;

      const pub = $("result-publish");
      if (data.publish_result) {
        pub.classList.remove("hidden");
        pub.textContent = "Published: " + data.publish_result;
      } else {
        pub.classList.add("hidden");
      }

      const dl = $("result-downloads");
      dl.innerHTML = "";
      for (const file of data.files || []) {
        const a = document.createElement("a");
        a.href = file.url;
        a.download = file.download_name;
        a.className = "btn-primary";
        a.textContent = `Download ${file.download_name} (${fmtSize(file.size)})`;
        dl.appendChild(a);
      }
      if (data.bundle_url) {
        const a = document.createElement("a");
        a.href = data.bundle_url;
        a.className = "btn-secondary";
        a.textContent = "Download all parts (.zip)";
        dl.appendChild(a);
      }

      const grid = $("result-previews");
      grid.innerHTML = "";
      for (const url of data.previews || []) {
        const img = document.createElement("img");
        img.src = url;
        img.loading = "lazy";
        img.alt = "Sticker preview";
        grid.appendChild(img);
      }
    }

    async function loadProviders() {
      const res = await fetch("/api/providers");
      const data = await res.json();
      state.providers = data;

      const srcSel = $("source");
      srcSel.innerHTML = "";
      for (const s of data.sources) {
        const opt = document.createElement("option");
        opt.value = s.id;
        opt.textContent = s.label;
        srcSel.appendChild(opt);
      }

      const recSel = $("receiver");
      recSel.innerHTML = "";
      const groups = [
        ["WhatsApp (.wastickers)", "whatsapp"],
        ["Downloadable creator packs & artwork", "download"],
        ["Direct API publish", "publish"],
      ];
      for (const [label, cat] of groups) {
        const og = document.createElement("optgroup");
        og.label = label;
        for (const r of data.receivers.filter((item) => item.category === cat)) {
          const opt = document.createElement("option");
          opt.value = r.id;
          opt.textContent = r.label;
          og.appendChild(opt);
        }
        recSel.appendChild(og);
      }
      recSel.value = "whatsapp";
      updateSourceHint();
      updateReceiverUI();

      const envList = $("env-list");
      envList.innerHTML = "";
      for (const [key, ok] of Object.entries(data.env)) {
        const span = document.createElement("span");
        span.className = "pill" + (ok ? " ok" : "");
        span.textContent = (ok ? "✓ " : "○ ") + key;
        envList.appendChild(span);
      }
    }

    async function loadTracked() {
      const res = await fetch("/api/tracked");
      const data = await res.json();
      const root = $("tracked-list");
      root.innerHTML = "";
      if (!data.items.length) {
        const empty = document.createElement("p");
        empty.className = "hint";
        empty.style.margin = "8px 0 0";
        empty.textContent = "No packs tracked yet. Paste a Telegram link above and click Track for updates.";
        root.appendChild(empty);
        return;
      }
      for (const item of data.items) {
        const box = document.createElement("div");
        box.className = "tracked-item";

        const top = document.createElement("div");
        top.className = "tracked-top";

        const info = document.createElement("div");
        const title = document.createElement("div");
        title.className = "tracked-title";
        title.textContent = item.title;
        const meta = document.createElement("div");
        meta.className = "tracked-meta";
        const targetText = item.target ? ` (${item.target})` : "";
        const originText = item.from_telegram_bot ? " · Telegram Bot" : "";
        meta.textContent = `${item.source} → ${item.receiver}${targetText} · ${item.sticker_count} stickers · Checked: ${fmtTime(item.last_checked_at)}${originText}`;
        info.append(title, meta);

        const btns = document.createElement("div");
        btns.style.display = "flex";
        btns.style.gap = "6px";
        const syncBtn = document.createElement("button");
        syncBtn.type = "button";
        syncBtn.className = "secondary";
        syncBtn.textContent = "Sync now";
        syncBtn.onclick = async () => {
          syncBtn.disabled = true;
          try {
            const r = await fetch(`/api/tracked/${item.id}/sync`, { method: "POST" });
            const out = await r.json();
            if (!r.ok) throw new Error(out.error || "Sync failed");
            if (out.export) renderResult(out.export);
            setStatus(out.changed ? `Updated ${item.title}.` : `${item.title} is already up to date.`);
            await loadTracked();
          } catch (err) {
            setStatus(err.message, "error");
          } finally {
            syncBtn.disabled = false;
          }
        };
        const delBtn = document.createElement("button");
        delBtn.type = "button";
        delBtn.className = "danger";
        delBtn.textContent = "Remove";
        delBtn.onclick = async () => {
          await fetch(`/api/tracked/${item.id}`, { method: "DELETE" });
          await loadTracked();
        };
        btns.append(syncBtn, delBtn);
        top.append(info, btns);
        box.appendChild(top);

        if (item.last_error) {
          const err = document.createElement("div");
          err.className = "tracked-error";
          err.textContent = item.last_error;
          box.appendChild(err);
        }
        if (item.latest_export && item.latest_export.files.length) {
          const dls = document.createElement("div");
          dls.className = "download-list";
          for (const f of item.latest_export.files) {
            const a = document.createElement("a");
            a.href = f.url;
            a.download = f.download_name;
            a.className = "btn-secondary";
            a.textContent = `${f.download_name} (${fmtSize(f.size)})`;
            dls.appendChild(a);
          }
          box.appendChild(dls);
        }
        root.appendChild(box);
      }
    }

    $("tab-link").onclick = () => {
      state.mode = "link";
      $("tab-link").classList.add("active");
      $("tab-upload").classList.remove("active");
      $("pane-link").classList.remove("hidden");
      $("pane-upload").classList.add("hidden");
      $("track-btn").classList.remove("hidden");
    };
    $("tab-upload").onclick = () => {
      state.mode = "upload";
      $("tab-upload").classList.add("active");
      $("tab-link").classList.remove("active");
      $("pane-upload").classList.remove("hidden");
      $("pane-link").classList.add("hidden");
      $("track-btn").classList.add("hidden");
    };
    $("source").onchange = updateSourceHint;
    $("receiver").onchange = updateReceiverUI;

    $("convert-form").onsubmit = async (event) => {
      event.preventDefault();
      $("convert-btn").disabled = true;
      setStatus("Converting sticker pack…");
      try {
        let res;
        if (state.mode === "upload") {
          const file = $("upload-file").files[0];
          if (!file) throw new Error("Choose an image, .wastickers, or ZIP file first.");
          const params = new URLSearchParams({
            filename: file.name,
            receiver: $("receiver").value,
            target: $("target").value.trim(),
            title: $("title").value.trim(),
          });
          res = await fetch("/api/upload?" + params.toString(), {
            method: "POST",
            headers: { "Content-Type": "application/octet-stream" },
            body: file,
          });
        } else {
          res = await fetch("/api/convert", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
              source: $("source").value,
              reference: $("reference").value.trim(),
              receiver: $("receiver").value,
              target: $("target").value.trim(),
              title: $("title").value.trim(),
            }),
          });
        }
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "Conversion failed.");
        renderResult(data);
        setStatus(`Ready: ${data.title} (${data.sticker_count} stickers).`);
      } catch (err) {
        setStatus(err.message, "error");
      } finally {
        $("convert-btn").disabled = false;
      }
    };

    $("track-btn").onclick = async () => {
      $("track-btn").disabled = true;
      setStatus("Adding tracked pack and running initial sync…");
      try {
        const res = await fetch("/api/tracked", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            source: $("source").value,
            reference: $("reference").value.trim(),
            receiver: $("receiver").value,
            target: $("target").value.trim(),
          }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "Could not track pack.");
        if (data.export) renderResult(data.export);
        setStatus(data.error ? `Tracked, but sync failed: ${data.error}` : "Pack is now tracked.", data.error ? "error" : "info");
        await loadTracked();
      } catch (err) {
        setStatus(err.message, "error");
      } finally {
        $("track-btn").disabled = false;
      }
    };

    $("sync-all-btn").onclick = async () => {
      $("sync-all-btn").disabled = true;
      setStatus("Checking all tracked packs…");
      try {
        const res = await fetch("/api/tracked/sync-all", { method: "POST" });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "Sync all failed.");
        setStatus(`Checked ${data.checked} tracked pack(s): ${data.updated} updated, ${data.failed} failed.`);
        await loadTracked();
      } catch (err) {
        setStatus(err.message, "error");
      } finally {
        $("sync-all-btn").disabled = false;
      }
    };

    loadProviders().then(loadTracked);
  </script>
</body>
</html>
"""


def create_server(store: FiestaStore, host: str = "127.0.0.1", port: int = 8765) -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            LOG.debug(format, *args)

        def _send_bytes(
            self,
            status: int,
            body: bytes,
            content_type: str,
            *,
            extra_headers: dict[str, str] | None = None,
        ):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Cache-Control", "no-store")
            if extra_headers:
                for key, value in extra_headers.items():
                    self.send_header(key, value)
            self.end_headers()
            self.wfile.write(body)

        def _send_json(self, status: int, payload: dict):
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self._send_bytes(status, body, "application/json; charset=utf-8")

        def _check_origin(self) -> bool:
            origin = self.headers.get("Origin")
            if not origin:
                return True
            host_header = (self.headers.get("Host") or "").strip().lower()
            parsed = urlsplit(origin)
            return bool(host_header) and parsed.netloc.lower() == host_header

        def _read_body(self, limit: int) -> bytes:
            raw_len = self.headers.get("Content-Length")
            if raw_len is None or not raw_len.isdigit():
                raise TransferError("Missing Content-Length header.")
            length = int(raw_len)
            if length > limit:
                raise TransferError(f"Request body exceeds {limit // (1024 * 1024) or 1} MiB limit.")
            return self.rfile.read(length) if length > 0 else b""

        def _read_json(self) -> dict:
            raw = self._read_body(MAX_JSON_BYTES)
            try:
                data = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                raise TransferError("Invalid JSON request body.") from None
            if not isinstance(data, dict):
                raise TransferError("Expected a JSON object.")
            return data

        def do_GET(self):  # noqa: N802
            parsed = urlsplit(self.path)
            path = parsed.path

            if path in {"/", "/index.html"}:
                self._send_bytes(HTTPStatus.OK, INDEX_HTML.encode("utf-8"), "text/html; charset=utf-8")
                return
            if path == "/api/health":
                self._send_json(HTTPStatus.OK, {"ok": True})
                return
            if path == "/api/providers":
                self._send_json(HTTPStatus.OK, _providers_payload())
                return
            if path == "/api/tracked":
                items = [_serialize_tracked(store, item) for item in store.list_tracked()]
                self._send_json(HTTPStatus.OK, {"items": items})
                return

            file_match = re.fullmatch(r"/api/exports/([A-Za-z0-9_-]{16,64})/file/([^/]+)", path)
            if file_match:
                token, filename = file_match.group(1), unquote(file_match.group(2))
                export_file = store.get_export_file(token, filename)
                if not export_file:
                    self._send_json(HTTPStatus.NOT_FOUND, {"error": "Export file not found."})
                    return
                content_type = "application/zip" if export_file.download_name.endswith(".zip") else "application/octet-stream"
                safe_name = export_file.download_name.replace('"', "")
                self._send_bytes(
                    HTTPStatus.OK,
                    export_file.path.read_bytes(),
                    content_type,
                    extra_headers={"Content-Disposition": f'attachment; filename="{safe_name}"'},
                )
                return

            bundle_match = re.fullmatch(r"/api/exports/([A-Za-z0-9_-]{16,64})/bundle\.zip", path)
            if bundle_match:
                bundled = store.bundle_export_zip(bundle_match.group(1))
                if not bundled:
                    self._send_json(HTTPStatus.NOT_FOUND, {"error": "Export bundle not found."})
                    return
                zip_name, zip_bytes = bundled
                self._send_bytes(
                    HTTPStatus.OK,
                    zip_bytes,
                    "application/zip",
                    extra_headers={"Content-Disposition": f'attachment; filename="{zip_name}"'},
                )
                return

            preview_match = re.fullmatch(r"/api/exports/([A-Za-z0-9_-]{16,64})/preview/([0-9]{1,3})\.png", path)
            if preview_match:
                preview_path = store.get_preview(preview_match.group(1), int(preview_match.group(2)))
                if not preview_path:
                    self._send_json(HTTPStatus.NOT_FOUND, {"error": "Preview not found."})
                    return
                self._send_bytes(HTTPStatus.OK, preview_path.read_bytes(), "image/png")
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found."})

        def do_POST(self):  # noqa: N802
            if not self._check_origin():
                self._send_json(HTTPStatus.FORBIDDEN, {"error": "Cross-origin requests are not allowed."})
                return
            parsed = urlsplit(self.path)
            path = parsed.path

            try:
                if path == "/api/convert":
                    data = self._read_json()
                    source = str(data.get("source") or "telegram").strip()
                    reference = str(data.get("reference") or "").strip()
                    receiver = str(data.get("receiver") or "whatsapp").strip()
                    target = str(data.get("target") or "").strip()
                    title = str(data.get("title") or "").strip()
                    if not reference:
                        raise TransferError("Enter a sticker pack link or ID.")
                    record = store.convert_and_store(
                        source, reference, receiver, target=target, title=title, generate_previews=True,
                    )
                    self._send_json(HTTPStatus.OK, _serialize_export(record))
                    return

                if path == "/api/upload":
                    from urllib.parse import parse_qs

                    qs = parse_qs(parsed.query)
                    raw_name = (qs.get("filename") or ["upload.zip"])[0]
                    receiver = (qs.get("receiver") or ["whatsapp"])[0].strip()
                    target = (qs.get("target") or [""])[0].strip()
                    title = (qs.get("title") or [""])[0].strip()
                    safe_name = Path(raw_name).name or "upload.zip"
                    if safe_name in {".", ".."} or "/" in safe_name or "\\" in safe_name:
                        raise TransferError("Invalid upload filename.")
                    payload = self._read_body(MAX_PACK_BYTES)
                    if not payload:
                        raise TransferError("Uploaded file is empty.")
                    with tempfile.TemporaryDirectory(prefix="sf-upload-") as tmp:
                        upload_path = Path(tmp) / safe_name
                        upload_path.write_bytes(payload)
                        record = store.convert_and_store(
                            "files", str(upload_path), receiver, target=target, title=title, generate_previews=True,
                        )
                    self._send_json(HTTPStatus.OK, _serialize_export(record))
                    return

                if path == "/api/tracked":
                    data = self._read_json()
                    source = str(data.get("source") or "telegram").strip()
                    reference = str(data.get("reference") or "").strip()
                    receiver = str(data.get("receiver") or "whatsapp").strip()
                    target = str(data.get("target") or "").strip()
                    if not reference:
                        raise TransferError("Enter a sticker pack link or ID to track.")
                    item = store.add_tracked(source, reference, receiver, target=target)
                    result = store.sync_tracked(item.id, generate_previews=True)
                    self._send_json(
                        HTTPStatus.OK,
                        {
                            "tracked": _serialize_tracked(store, result.tracked),
                            "changed": result.changed,
                            "export": _serialize_export(result.export) if result.export else None,
                            "error": result.error,
                        },
                    )
                    return

                if path == "/api/tracked/sync-all":
                    results = store.sync_all(generate_previews=True)
                    self._send_json(
                        HTTPStatus.OK,
                        {
                            "checked": len(results),
                            "updated": sum(1 for r in results if r.changed),
                            "failed": sum(1 for r in results if r.error),
                        },
                    )
                    return

                sync_match = re.fullmatch(r"/api/tracked/([0-9]+)/sync", path)
                if sync_match:
                    result = store.sync_tracked(int(sync_match.group(1)), generate_previews=True)
                    if result.error:
                        self._send_json(HTTPStatus.BAD_GATEWAY, {"error": result.error})
                        return
                    self._send_json(
                        HTTPStatus.OK,
                        {
                            "tracked": _serialize_tracked(store, result.tracked),
                            "changed": result.changed,
                            "export": _serialize_export(result.export) if result.export else None,
                        },
                    )
                    return

                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found."})
            except (TransferError, OSError) as error:
                reason = error.strerror if isinstance(error, OSError) else str(error)
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": reason or "Request failed."})

        def do_DELETE(self):  # noqa: N802
            if not self._check_origin():
                self._send_json(HTTPStatus.FORBIDDEN, {"error": "Cross-origin requests are not allowed."})
                return
            parsed = urlsplit(self.path)
            match = re.fullmatch(r"/api/tracked/([0-9]+)", parsed.path)
            if not match:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found."})
                return
            removed = store.remove_tracked(int(match.group(1)))
            if not removed:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Tracked pack not found."})
                return
            self._send_json(HTTPStatus.OK, {"deleted": True})

    return ThreadingHTTPServer((host, port), Handler)


def serve(
    data_dir: Path,
    *,
    host: str = "127.0.0.1",
    port: int = 8765,
    sync_interval_minutes: float = 0.0,
    with_telegram_bot: bool = False,
    allowed_users_raw: str | None = None,
) -> int:
    """Run the Sticker Fiesta web server (and optionally the Telegram bot on the same tracker store)."""
    store = FiestaStore(data_dir)
    stop_event = threading.Event()
    threads: list[threading.Thread] = []

    if with_telegram_bot:
        from . import telegram_bot

        allowed = telegram_bot.parse_allowed_users(
            allowed_users_raw if allowed_users_raw is not None else os.environ.get("TELEGRAM_ALLOWED_USERS")
        )
        bot_interval = sync_interval_minutes if sync_interval_minutes > 0 else 60.0
        _, bot_threads = telegram_bot.start_bot_threads(
            store,
            allowed_users=allowed,
            check_interval_minutes=bot_interval,
            stop_event=stop_event,
        )
        threads.extend(bot_threads)

    if sync_interval_minutes > 0:
        def web_sync_loop():
            interval_seconds = max(60.0, sync_interval_minutes * 60.0)
            while not stop_event.wait(interval_seconds):
                for item in store.list_tracked():
                    if not item.chat_id:
                        store.sync_tracked(item.id, generate_previews=True)

        sync_thread = threading.Thread(target=web_sync_loop, name="web-sync", daemon=True)
        sync_thread.start()
        threads.append(sync_thread)

    server = create_server(store, host=host, port=port)
    actual_host, actual_port = server.server_address[:2]
    print(f"Sticker Fiesta web app listening on http://{actual_host}:{actual_port}", flush=True)
    if with_telegram_bot:
        print("Sticker Fiesta Telegram bot polling active.", flush=True)

    previous_sigterm = os_signal.getsignal(os_signal.SIGTERM)

    def _shutdown(*_args):
        stop_event.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    os_signal.signal(os_signal.SIGTERM, _shutdown)
    try:
        server.serve_forever()
        return 0
    except KeyboardInterrupt:
        stop_event.set()
        server.shutdown()
        return 130
    finally:
        stop_event.set()
        os_signal.signal(os_signal.SIGTERM, previous_sigterm)
        server.server_close()
        for thread in threads:
            thread.join(timeout=2)
