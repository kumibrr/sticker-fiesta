import { once } from "node:events";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import type { IncomingMessage, Server, ServerResponse } from "node:http";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { MAX_PACK_BYTES, TransferError } from "./model.ts";
import {
  fetchTelegramBotUsername, fetchTelegramFileRaw, fetchTelegramStickerSetRaw, getTelegramToken,
} from "./providers/telegram.ts";
import type { RawTelegramStickerSet } from "./providers/telegram.ts";
import { envStatus, RECEIVER_CATALOG, SOURCE_CATALOG } from "./registry.ts";
import {
  onShutdown, parseAllowedUsers, runSyncLoop, startBotLoop, StickerFiestaBot, TelegramBotClient,
} from "./telegram-bot.ts";
import { FiestaStore } from "./tracker.ts";
import type { ExportRecord, SyncResult, TrackedPack } from "./tracker.ts";

const MAX_JSON_BYTES = 64 * 1024;
const LOOPBACK_HOSTS = new Set(["127.0.0.1", "::1", "localhost"]);

function serializeExport(store: FiestaStore, record: ExportRecord | null) {
  if (!record) return null;
  const url = `/api/exports/${record.token}`;
  const { digest, directory, preview_count, files, ...metadata } = record;
  return {
    ...metadata,
    files: files.map(({ name, download_name, size }) => ({
      name, download_name, size, url: `${url}/file/${encodeURIComponent(name)}`,
    })),
    bundle_url: files.length > 1 ? `${url}/bundle.zip` : null,
    previews: preview_count ? store.listPreviewIndices(record.token).map((index) => `${url}/preview/${index}.png`) : [],
  };
}

function serializeTracked(store: FiestaStore, item: TrackedPack) {
  const { chat_id, last_digest, last_notified_digest, last_notified_parts, last_export_token,
    title, created_at, ...metadata } = item;
  return {
    ...metadata,
    title: title || item.reference,
    from_telegram_bot: Boolean(chat_id),
    latest_export: serializeExport(store, last_export_token ? store.getExport(last_export_token) : null),
  };
}

function serializeSync(store: FiestaStore, result: SyncResult) {
  return {
    tracked: serializeTracked(store, result.tracked),
    changed: result.changed,
    export: serializeExport(store, result.export),
  };
}

function providersPayload() {
  const env: Readonly<Record<string, boolean>> = envStatus();
  const configured = (entry: { env_vars: readonly string[] }) => ({
    ...entry, configured: entry.env_vars.every((name) => env[name]),
  });
  return { sources: SOURCE_CATALOG.map(configured), receivers: RECEIVER_CATALOG.map(configured), env };
}

const INDEX_HTML = `<!doctype html>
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
    .auth-bar {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 10px;
      padding: 12px 18px;
    }
    .auth-bar .status { margin: 0; }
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

    <div class="card auth-bar">
      <button class="secondary" id="sign-in-btn" type="button">Sign in with Telegram</button>
      <a class="btn-primary hidden" id="auth-link" target="_blank" rel="noopener noreferrer">Open Telegram</a>
      <button class="secondary hidden" id="sign-out-btn" type="button">Sign out</button>
      <div class="status" id="auth-status" role="status"></div>
    </div>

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
          <div class="row">
            <div>
              <label for="upload-file">Sticker file or pack archive</label>
              <input id="upload-file" type="file" accept=".stickerfiesta,.wastickers,.was,.lottie,.apng,.tgs,.webm,.zip,image/*" />
            </div>
            <div>
              <label for="upload-source">Upload format</label>
              <select id="upload-source">
                <option value="files">Sticker file or archive</option>
                <option value="whatsapp">WhatsApp chat export ZIP</option>
                <option value="line">LINE creator ZIP</option>
              </select>
            </div>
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
      <div class="status" id="tracked-status" role="status"></div>
      <div id="tracked-list"></div>
    </section>

    <section class="card">
      <h2>Configured provider credentials</h2>
      <p class="hint">Set environment variables before starting Sticker Fiesta to enable API sources and direct publishers.</p>
      <div id="env-list" class="env-grid"></div>
    </section>
  </div>

  <script>
    const tokenKey = "sticker-fiesta-session";
    const state = { mode: "link", providers: null, token: sessionStorage.getItem(tokenKey) || "" };

    const $ = (id) => document.getElementById(id);

    function setStatus(msg, kind = "info", id = "convert-status") {
      const el = $(id);
      el.className = msg ? "status " + kind : "status";
      el.textContent = msg;
    }

    function renderSession(user) {
      $("sign-in-btn").classList.toggle("hidden", Boolean(state.token));
      $("sign-out-btn").classList.toggle("hidden", !state.token);
      const name = user?.name || user?.username;
      setStatus(state.token ? (name ? "Signed in as " + name : "Signed in with Telegram") : "", "info", "auth-status");
    }

    function setSession(token, user) {
      state.token = token;
      if (token) sessionStorage.setItem(tokenKey, token);
      else {
        sessionStorage.removeItem(tokenKey);
        $("tracked-list").innerHTML = "";
        $("result-card").classList.add("hidden");
      }
      renderSession(user);
    }

    async function apiJson(path, options, fallback) {
      const token = state.token;
      const headers = new Headers(options?.headers);
      if (token) headers.set("Authorization", "Bearer " + token);
      const res = await fetch(path, { ...options, headers });
      if (res.status === 401 && token && token === state.token) setSession("");
      const data = await res.json().catch(() => null);
      if (!res.ok || !data) throw new Error(data?.error || fallback);
      return data;
    }

    $("sign-in-btn").onclick = async () => {
      const button = $("sign-in-btn");
      const link = $("auth-link");
      button.disabled = true;
      setStatus("Starting Telegram sign-in…", "info", "auth-status");
      try {
        const challenge = await apiJson("/api/auth/telegram/start", { method: "POST" }, "Could not start Telegram sign-in.");
        link.href = challenge.bot_url;
        link.classList.remove("hidden");
        setStatus("Open Telegram and tap Start to sign in.", "info", "auth-status");
        const pollUrl = "/api/auth/telegram/poll?nonce=" + encodeURIComponent(challenge.nonce);
        while (true) {
          const result = await apiJson(pollUrl, {}, "Could not check Telegram sign-in.");
          if (result.status === "approved") {
            setSession(result.session_token, result.user);
            await refreshTracked();
            break;
          }
          if (result.status !== "pending") throw new Error("Telegram sign-in expired. Try again.");
          await new Promise((resolve) => setTimeout(resolve, 1500));
        }
      } catch (err) {
        setStatus(err.message, "error", "auth-status");
      } finally {
        link.classList.add("hidden");
        button.disabled = false;
      }
    };

    $("sign-out-btn").onclick = async () => {
      const button = $("sign-out-btn");
      button.disabled = true;
      try {
        await apiJson("/api/auth/logout", { method: "POST" }, "Could not sign out.");
        setSession("");
        await refreshTracked();
      } catch (err) {
        setStatus(err.message, "error", "auth-status");
      } finally {
        button.disabled = false;
      }
    };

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
      const partsLabel = data.part_count > 1 ? \` · \${data.part_count} parts\` : "";
      $("result-meta").textContent = \`\${data.sticker_count} stickers\${partsLabel} · \${data.receiver}\`;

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
        a.textContent = \`Download \${file.download_name} (\${fmtSize(file.size)})\`;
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
      const data = await apiJson("/api/providers", {}, "Could not load providers.");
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
      const data = await apiJson("/api/tracked", {}, "Could not load tracked packs.");
      setStatus("", "info", "tracked-status");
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
        const targetText = item.target ? \` (\${item.target})\` : "";
        const originText = item.from_telegram_bot ? " · Telegram Bot" : "";
        meta.textContent = \`\${item.source} → \${item.receiver}\${targetText} · \${item.sticker_count} stickers · Checked: \${fmtTime(item.last_checked_at)}\${originText}\`;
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
            const out = await apiJson(\`/api/tracked/\${item.id}/sync\`, { method: "POST" }, "Sync failed.");
            if (out.export) renderResult(out.export);
            setStatus(out.changed ? \`Updated \${item.title}.\` : \`\${item.title} is already up to date.\`);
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
          delBtn.disabled = true;
          try {
            await apiJson(\`/api/tracked/\${item.id}\`, { method: "DELETE" }, "Could not remove the tracked pack.");
            await loadTracked();
          } catch (err) {
            setStatus(err.message, "error", "tracked-status");
          } finally {
            delBtn.disabled = false;
          }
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
            a.textContent = \`\${f.download_name} (\${fmtSize(f.size)})\`;
            dls.appendChild(a);
          }
          box.appendChild(dls);
        }
        root.appendChild(box);
      }
    }

    function refreshTracked() {
      return loadTracked().catch((err) => setStatus(err.message, "error", "tracked-status"));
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
        let data;
        if (state.mode === "upload") {
          const file = $("upload-file").files[0];
          if (!file) throw new Error("Choose a sticker file or pack archive first.");
          const params = new URLSearchParams({
            filename: file.name,
            source: $("upload-source").value,
            receiver: $("receiver").value,
            target: $("target").value.trim(),
            title: $("title").value.trim(),
          });
          data = await apiJson("/api/upload?" + params.toString(), {
            method: "POST",
            headers: { "Content-Type": "application/octet-stream" },
            body: file,
          }, "Upload failed.");
        } else {
          data = await apiJson("/api/convert", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
              source: $("source").value,
              reference: $("reference").value.trim(),
              receiver: $("receiver").value,
              target: $("target").value.trim(),
              title: $("title").value.trim(),
            }),
          }, "Conversion failed.");
        }
        renderResult(data);
        setStatus(\`Ready: \${data.title} (\${data.sticker_count} stickers).\`);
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
        const data = await apiJson("/api/tracked", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            source: $("source").value,
            reference: $("reference").value.trim(),
            receiver: $("receiver").value,
            target: $("target").value.trim(),
          }),
        }, "Could not track pack.");
        if (data.export) renderResult(data.export);
        setStatus(data.error ? \`Tracked, but sync failed: \${data.error}\` : "Pack is now tracked.", data.error ? "error" : "info");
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
        const data = await apiJson("/api/tracked/sync-all", { method: "POST" }, "Sync all failed.");
        setStatus(\`Checked \${data.checked} tracked pack(s): \${data.updated} updated, \${data.failed} failed.\`);
        await loadTracked();
      } catch (err) {
        setStatus(err.message, "error");
      } finally {
        $("sync-all-btn").disabled = false;
      }
    };

    renderSession();
    Promise.all([loadProviders().catch((err) => setStatus(err.message, "error")), refreshTracked()]);
  </script>
</body>
</html>
`;

function send(response: ServerResponse, status: number, body: string | Uint8Array, contentType: string,
  headers: Record<string, string> = {}): void {
  response.writeHead(status, {
    "Content-Type": contentType,
    "Content-Length": typeof body === "string" ? Buffer.byteLength(body) : body.length,
    "X-Content-Type-Options": "nosniff",
    "Cache-Control": "no-store",
    ...headers,
  }).end(body);
}

function originAllowed(request: IncomingMessage): boolean {
  const { origin, host, "sec-fetch-site": site } = request.headers;
  if (site === "cross-site" || site === "same-site") return false;
  if (!origin) return true;
  if (!host) return false;
  try {
    const parsed = new URL(origin);
    if (parsed.origin !== origin || !["http:", "https:"].includes(parsed.protocol)) return false;
    // Browsers attest the public scheme through Fetch Metadata when a reverse proxy terminates HTTPS.
    const protocol = site === "same-origin" ? parsed.protocol : "http:";
    return parsed.origin === new URL(`${protocol}//${host}`).origin;
  } catch {
    return false;
  }
}

async function readBody(request: IncomingMessage, limit: number): Promise<Buffer> {
  const rawLength = request.headers["content-length"];
  if (!rawLength || !/^\d+$/.test(rawLength)) throw new TransferError("Missing Content-Length header.");
  const length = Number(rawLength);
  if (length > limit) throw new TransferError(`Request body exceeds ${limit} bytes.`);
  const chunks: Buffer[] = [];
  for await (const chunk of request) chunks.push(chunk as Buffer);
  return Buffer.concat(chunks, length);
}

async function readJson(request: IncomingMessage): Promise<Record<string, unknown>> {
  const body = await readBody(request, MAX_JSON_BYTES);
  let data: unknown;
  try {
    data = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(body));
  } catch {
    throw new TransferError("Invalid JSON request body.");
  }
  if (!data || typeof data !== "object" || Array.isArray(data)) throw new TransferError("Expected a JSON object.");
  return data as Record<string, unknown>;
}

function text(value: unknown, fallback = ""): string {
  return typeof value === "string" ? value.trim() || fallback : fallback;
}

function download(response: ServerResponse, name: string, bytes: Uint8Array): void {
  const type = name.endsWith(".zip") ? "application/zip" : "application/octet-stream";
  const ascii = name.replace(/[^ -~]|["\\]/g, "_");
  send(response, 200, bytes, type, {
    "Content-Disposition": `attachment; filename="${ascii}"; filename*=UTF-8''${encodeURIComponent(name).replace(/['()]/g,
      (character) => `%${character.charCodeAt(0).toString(16).toUpperCase()}`)}`,
  });
}

export interface WebServerDeps {
  host?: string;
  requireAuth?: boolean;
  botActive?: boolean;
  fetchBotUsername?: () => Promise<string>;
  fetchStickerSet?: (name: string) => Promise<RawTelegramStickerSet>;
  fetchStickerFile?: (fileId: string) => Promise<Buffer>;
}

function bearerToken(request: IncomingMessage): string {
  const header = request.headers.authorization;
  if (typeof header !== "string") return "";
  const match = /^Bearer\s+([A-Za-z0-9_-]{16,64})$/i.exec(header.trim());
  return match?.[1] ?? "";
}

async function resolveBotUsername(store: FiestaStore, deps: WebServerDeps): Promise<string> {
  const fromEnv = (process.env.TELEGRAM_BOT_USERNAME ?? "").trim().replace(/^@+/, "");
  if (/^[a-zA-Z0-9_]+$/.test(fromEnv)) return fromEnv;
  const cached = store.getState("telegram_bot_username").trim().replace(/^@+/, "");
  if (/^[a-zA-Z0-9_]+$/.test(cached)) return cached;
  const fetched = await (deps.fetchBotUsername ?? fetchTelegramBotUsername)();
  store.setState("telegram_bot_username", fetched);
  return fetched;
}

async function handleRequest(store: FiestaStore, request: IncomingMessage, response: ServerResponse,
  deps: WebServerDeps, requireAuth: boolean): Promise<void> {
  const json = (status: number, data: object | null) => send(response, status, JSON.stringify(data), "application/json; charset=utf-8");
  const method = request.method;
  if ((method === "POST" || method === "DELETE") && !originAllowed(request)) {
    json(403, { error: "Cross-origin requests are not allowed." });
    return;
  }
  const url = new URL(request.url ?? "/", "http://localhost");
  const path = url.pathname;
  const protectedRoute = path === "/api/convert" || path === "/api/upload" ||
    path === "/api/tracked" || path.startsWith("/api/tracked/");
  if (protectedRoute && (requireAuth || request.headers.authorization !== undefined) &&
      !store.getAuthSession(bearerToken(request))) {
    return json(401, { error: "Sign in with Telegram first." });
  }
  if (method === "GET") {
    if (path === "/" || path === "/index.html") {
      send(response, 200, INDEX_HTML, "text/html; charset=utf-8");
      return;
    }
    if (path === "/api/health") return json(200, { ok: true });
    if (path === "/api/providers") return json(200, providersPayload());
    if (path === "/api/auth/telegram/poll") {
      const nonce = (url.searchParams.get("nonce") ?? "").trim();
      if (!nonce) return json(400, { error: "Missing login nonce." });
      return json(200, store.pollAuthChallenge(nonce));
    }
    if (path === "/api/auth/me") {
      const session = store.getAuthSession(bearerToken(request));
      if (!session) return json(401, { error: "Sign in with Telegram first." });
      return json(200, { user: session.user });
    }
    const stickerSetMatch = /^\/api\/telegram\/sticker-set\/([A-Za-z0-9_]{1,64})$/.exec(path);
    if (stickerSetMatch) {
      if (!store.getAuthSession(bearerToken(request))) {
        return json(401, { error: "Sign in with Telegram first." });
      }
      const set = await (deps.fetchStickerSet ?? fetchTelegramStickerSetRaw)(stickerSetMatch[1]);
      return json(200, set);
    }
    if (path === "/api/telegram/file") {
      if (!store.getAuthSession(bearerToken(request))) {
        return json(401, { error: "Sign in with Telegram first." });
      }
      const fileId = (url.searchParams.get("file_id") ?? "").trim();
      if (!fileId || fileId.length > 512) return json(400, { error: "Missing or invalid file_id." });
      const data = await (deps.fetchStickerFile ?? fetchTelegramFileRaw)(fileId);
      return send(response, 200, data, "application/octet-stream");
    }
    if (path === "/api/tracked") {
      return json(200, { items: store.listTracked().map((item) => serializeTracked(store, item)) });
    }
    const fileMatch = /^\/api\/exports\/([\w-]{16,64})\/file\/([^/]+)$/.exec(path);
    if (fileMatch) {
      const file = store.getExportFile(fileMatch[1], decodeURIComponent(fileMatch[2]));
      if (!file) return json(404, { error: "Export file not found." });
      return download(response, file.download_name, await readFile(file.path));
    }
    const bundleMatch = /^\/api\/exports\/([\w-]{16,64})\/bundle\.zip$/.exec(path);
    if (bundleMatch) {
      const bundle = store.bundleExportZip(bundleMatch[1]);
      if (!bundle) return json(404, { error: "Export bundle not found." });
      return download(response, ...bundle);
    }
    const previewMatch = /^\/api\/exports\/([\w-]{16,64})\/preview\/(\d{1,3})\.png$/.exec(path);
    if (previewMatch) {
      const preview = store.getPreview(previewMatch[1], Number(previewMatch[2]));
      if (!preview) return json(404, { error: "Preview not found." });
      return send(response, 200, await readFile(preview), "image/png");
    }
  }

  if (method === "POST") {
    if (path === "/api/auth/telegram/start") {
      if (deps.botActive === false) {
        return json(503, { error: "Telegram sign-in requires bot polling. Run sticker-fiesta serve to enable it." });
      }
      const botUsername = await resolveBotUsername(store, deps);
      const challenge = store.createAuthChallenge();
      return json(200, {
        nonce: challenge.nonce,
        bot_username: botUsername,
        bot_url: `https://t.me/${botUsername}?start=login_${challenge.nonce}`,
        expires_at: challenge.expires_at,
      });
    }
    if (path === "/api/auth/logout") {
      const token = bearerToken(request);
      if (token) store.revokeAuthSession(token);
      return json(200, { ok: true });
    }
    if (path === "/api/convert" || path === "/api/tracked") {
      const input = await readJson(request);
      const source = text(input.source, "telegram");
      const reference = text(input.reference);
      const receiver = text(input.receiver, "whatsapp");
      const target = text(input.target);
      if (!reference) throw new TransferError("Enter a sticker pack link or ID.");
      if (!SOURCE_CATALOG.some((entry) => entry.id === source)) {
        throw new TransferError("Choose a supported online source or upload a file.");
      }
      if (source === "whatsapp" && !/^https?:\/\//i.test(reference)) {
        throw new TransferError("Enter a WhatsApp pack link or upload a file.");
      }
      if (path === "/api/convert") {
        const record = await store.convertAndStore(source, reference, receiver, { target, title: text(input.title) });
        return json(200, serializeExport(store, record));
      }
      const item = store.addTracked(source, reference, receiver, { target });
      const result = await store.syncTracked(item.id);
      return json(200, { ...serializeSync(store, result), error: result.error });
    }
    if (path === "/api/upload") {
      const source = text(url.searchParams.get("source"), "files");
      if (!["files", "whatsapp", "line"].includes(source)) {
        throw new TransferError("Choose a supported upload source: files, whatsapp, or line.");
      }
      const rawName = url.searchParams.get("filename") || "upload.zip";
      const filename = basename(rawName);
      if (!filename || filename === "." || filename === ".." || /[\\\x00]/.test(filename)) {
        throw new TransferError("Invalid upload filename.");
      }
      const payload = await readBody(request, MAX_PACK_BYTES);
      if (!payload.length) throw new TransferError("Uploaded file is empty.");
      const temporary = await mkdtemp(join(tmpdir(), "sf-upload-"));
      try {
        const uploadPath = join(temporary, filename);
        await writeFile(uploadPath, payload);
        const record = await store.convertAndStore(source, uploadPath, text(url.searchParams.get("receiver"), "whatsapp"), {
          target: text(url.searchParams.get("target")), title: text(url.searchParams.get("title")),
        });
        return json(200, serializeExport(store, record));
      } finally {
        await rm(temporary, { recursive: true, force: true });
      }
    }
    if (path === "/api/tracked/sync-all") {
      const results = await store.syncAll();
      return json(200, {
        checked: results.length,
        updated: results.filter((item) => item.changed).length,
        failed: results.filter((item) => item.error).length,
      });
    }
    const sync = /^\/api\/tracked\/(\d+)\/sync$/.exec(path);
    if (sync) {
      const result = await store.syncTracked(Number(sync[1]));
      return result.error ? json(502, { error: result.error }) : json(200, serializeSync(store, result));
    }
  }

  if (method === "DELETE") {
    const match = /^\/api\/tracked\/(\d+)$/.exec(path);
    if (match) {
      return store.removeTracked(Number(match[1])) ? json(200, { deleted: true })
        : json(404, { error: "Tracked pack not found." });
    }
  }
  json(404, { error: "Not found." });
}

export function createWebServer(store: FiestaStore, deps: WebServerDeps = {}): Server {
  const authRequired = deps.requireAuth === true || process.env.STICKER_FIESTA_REQUIRE_AUTH === "1" ||
    (deps.host !== undefined && !LOOPBACK_HOSTS.has(deps.host.toLowerCase()));
  const server = createServer((request, response) => {
    const address = server.address();
    const nonLoopback = address !== null && typeof address !== "string" && !LOOPBACK_HOSTS.has(address.address);
    void handleRequest(store, request, response, deps, authRequired || nonLoopback).catch((error: unknown) => {
      if (response.headersSent) {
        response.destroy();
        return;
      }
      const message = error instanceof TransferError ? error.message : "Request failed.";
      send(response, 400, JSON.stringify({ error: message }), "application/json; charset=utf-8");
    });
  });
  return server;
}

export async function serveWebApp(dataDir: string, {
  host = "127.0.0.1", port = 8765, syncIntervalMinutes = 0, withTelegramBot = false, allowedUsersRaw, requireAuth,
}: {
  host?: string; port?: number; syncIntervalMinutes?: number; withTelegramBot?: boolean; allowedUsersRaw?: string;
  requireAuth?: boolean;
} = {}): Promise<number> {
  const client = withTelegramBot ? new TelegramBotClient(getTelegramToken()) : null;
  const allowedUsers = client ? parseAllowedUsers(allowedUsersRaw ?? process.env.TELEGRAM_ALLOWED_USERS) : undefined;
  const store = new FiestaStore(dataDir);
  const controller = new AbortController();
  const { signal } = controller;
  const shutdown = onShutdown(controller);
  const server = createWebServer(store, { host, requireAuth, botActive: withTelegramBot });
  const background: Promise<void>[] = [];
  try {
    server.listen(port, host);
    await once(server, "listening");
    const address = server.address();
    if (!address || typeof address === "string") throw new TransferError("Could not listen for HTTP requests.");
    const displayHost = address.family === "IPv6" ? `[${address.address}]` : address.address;
    console.log(`Sticker Fiesta web app listening on http://${displayHost}:${address.port}`);
    if (client) {
      try {
        const me = await client.call("getMe", { method: "GET" }) as { username?: string } | null;
        if (typeof me?.username === "string" && /^[a-zA-Z0-9_]+$/.test(me.username)) {
          store.setState("telegram_bot_username", me.username);
        }
      } catch {
        console.warn("Could not read Telegram bot username on startup.");
      }
      background.push(startBotLoop(new StickerFiestaBot(store, client, { allowedUsers }), {
        signal, checkIntervalMinutes: syncIntervalMinutes || 60,
      }));
      console.log("Sticker Fiesta Telegram bot polling active.");
    }
    background.push(runSyncLoop(async () => {
      for (const item of store.listTracked()) {
        if (signal.aborted) break;
        if (!item.chat_id && store.getTracked(item.id)) await store.syncTracked(item.id);
      }
    }, syncIntervalMinutes, signal));
    if (!signal.aborted) await once(signal, "abort");
    return shutdown.exitCode();
  } finally {
    controller.abort();
    if (server.listening) await new Promise<void>((resolve) => server.close(() => resolve()));
    await Promise.allSettled(background);
    shutdown.dispose();
    store.close();
  }
}
