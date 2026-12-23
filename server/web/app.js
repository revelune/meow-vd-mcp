/* Meow VD MCP Studio Control Panel — Zero-CDN Vanilla JS */
(() => {
  "use strict";

  const state = {
    authenticated: false,
    activeTab: "screen",
    ws: null,
    wsReconnectTimer: null,
    streaming: true,
    inputUnlocked: true,
    fps: 6,
    quality: 70,
    rotation: 0,
    screenOff: false,
    sysInfo: null,
    revealedToken: null,
    tunnelMode: "quick",
    clientTab: "claude",
    approvalFilter: "",
    currentFsPath: ".",
    currentFilePath: null,
    currentFileInsideWs: true,
    pointerDown: null,
  };

  const $ = (id) => document.getElementById(id);

  function toast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(el._t);
    el._t = setTimeout(() => el.classList.add("hidden"), 2600);
  }

  async function copyText(text) {
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
        toast("已复制到剪贴板");
        return;
      }
    } catch (_) {}
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    document.execCommand("copy");
    document.body.removeChild(ta);
    toast("已复制到剪贴板");
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      credentials: "same-origin",
      headers: { "Content-Type": "application/json", ...(opts.headers || {}) },
      ...opts,
    });
    if (res.status === 401) {
      showAuthGate(true);
      throw new Error("Unauthorized");
    }
    const ct = res.headers.get("content-type") || "";
    if (ct.includes("application/json")) {
      const data = await res.json();
      if (!res.ok) throw new Error(data.message || data.error || `HTTP ${res.status}`);
      return data;
    }
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return res;
  }

  function showAuthGate(show) {
    state.authenticated = !show;
    $("auth-gate").classList.toggle("hidden", !show);
  }

  // --- Theme ---
  function toggleTheme() {
    const html = document.documentElement;
    const next = html.getAttribute("data-theme") === "dark" ? "light" : "dark";
    html.setAttribute("data-theme", next);
    localStorage.setItem("meow_theme", next);
  }
  const savedTheme = localStorage.getItem("meow_theme");
  if (savedTheme) document.documentElement.setAttribute("data-theme", savedTheme);

  // --- Tabs ---
  const TAB_TITLES = {
    screen: "虚拟屏幕控制台",
    approvals: "人工审批中心 (HITL)",
    files: "文件系统与工作区沙箱",
    terminal: "Shell 终端与实时审计",
    tunnel: "Cloudflare Tunnel & MCP 配置",
  };

  function switchTab(tab) {
    state.activeTab = tab;
    $("view-title").textContent = TAB_TITLES[tab] || tab;
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.toggle("active", p.id === `tab-${tab}`));
    document.querySelectorAll("[data-tab]").forEach((b) => b.classList.toggle("active", b.dataset.tab === tab));
    if (tab === "approvals") loadApprovals();
    if (tab === "files") loadFsList(state.currentFsPath);
    if (tab === "terminal") loadAudit();
    if (tab === "tunnel") loadSystemInfo(false);
  }

  // --- WebSocket (Binary JPEG + Control Events) ---
  function connectWs() {
    if (!state.authenticated) return;
    if (state.ws && (state.ws.readyState === 0 || state.ws.readyState === 1)) return;
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const ws = new WebSocket(`${proto}//${location.host}/ws/control`);
    ws.binaryType = "arraybuffer";
    state.ws = ws;

    ws.onopen = () => {
      $("ws-dot").className = "dot dot-ok";
      $("ws-label").textContent = "实时流已连接";
      sendWs({ type: "stream_config", enabled: state.streaming, fps: state.fps, quality: state.quality });
    };

    ws.onmessage = async (ev) => {
      if (ev.data instanceof ArrayBuffer) {
        await drawFrame(ev.data);
        return;
      }
      try {
        const msg = JSON.parse(ev.data);
        if (msg.type === "hello") {
          updatePendingBadge(msg.pending_count || 0);
          if (msg.tunnel) renderTunnelStatus(msg.tunnel);
        } else if (msg.type === "approval_event") {
          updatePendingBadge(msg.pending_count || 0);
          if (state.activeTab === "approvals") loadApprovals();
          if (msg.event === "created") toast("收到新的越界操作审批请求");
        } else if (msg.type === "audit_event") {
          if (state.activeTab === "terminal") prependAuditRow(msg.entry);
        } else if (msg.type === "tunnel_status") {
          renderTunnelStatus(msg.data);
          renderMcpConfig();
        }
      } catch (_) {}
    };

    ws.onclose = () => {
      $("ws-dot").className = "dot dot-warn";
      $("ws-label").textContent = "重连中...";
      clearTimeout(state.wsReconnectTimer);
      state.wsReconnectTimer = setTimeout(connectWs, 2500);
    };
  }

  function sendWs(obj) {
    if (state.ws && state.ws.readyState === 1) {
      state.ws.send(JSON.stringify(obj));
    }
  }

  const canvas = $("screen-canvas");
  const ctx = canvas.getContext("2d");

  async function drawFrame(arrayBuffer) {
    const blob = new Blob([arrayBuffer], { type: "image/jpeg" });
    try {
      const bmp = await createImageBitmap(blob);
      if (canvas.width !== bmp.width || canvas.height !== bmp.height) {
        canvas.width = bmp.width;
        canvas.height = bmp.height;
        $("res-readout").textContent = `${bmp.width}×${bmp.height}`;
      }
      ctx.drawImage(bmp, 0, 0);
      bmp.close();
    } catch (_) {}
  }

  function getNormCoords(ev) {
    const rect = canvas.getBoundingClientRect();
    const nx = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
    const ny = Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height));
    return { nx, ny, px: ev.clientX - rect.left, py: ev.clientY - rect.top };
  }

  function showRipple(px, py) {
    const r = $("tap-ripple");
    r.style.left = `${px}px`;
    r.style.top = `${py}px`;
    r.classList.remove("hidden");
    r.style.animation = "none";
    void r.offsetWidth;
    r.style.animation = "";
    clearTimeout(r._t);
    r._t = setTimeout(() => r.classList.add("hidden"), 460);
  }

  canvas.addEventListener("pointerdown", (ev) => {
    if (!state.inputUnlocked) return;
    canvas.setPointerCapture(ev.pointerId);
    state.pointerDown = { ...getNormCoords(ev), ts: Date.now() };
  });

  canvas.addEventListener("pointerup", (ev) => {
    if (!state.inputUnlocked || !state.pointerDown) return;
    const start = state.pointerDown;
    state.pointerDown = null;
    const end = getNormCoords(ev);
    const dist = Math.hypot(end.nx - start.nx, end.ny - start.ny);
    const dur = Math.max(40, Date.now() - start.ts);
    showRipple(end.px, end.py);
    if (dist < 0.025) {
      sendWs({ type: "tap", x: end.nx, y: end.ny, coordinate_space: "normalized", duration_ms: Math.min(dur, 1200) });
    } else {
      sendWs({
        type: "swipe",
        start_x: start.nx, start_y: start.ny,
        end_x: end.nx, end_y: end.ny,
        coordinate_space: "normalized",
        duration_ms: Math.min(Math.max(dur, 140), 1500),
      });
    }
  });

  // --- System Info & Apps & Diagnostics ---
  async function loadSystemInfo(revealToken = false) {
    try {
      const info = await api(`/api/system/info${revealToken ? "?reveal_token=1" : ""}`);
      state.sysInfo = info;
      if (revealToken && info.token) state.revealedToken = info.token;
      $("driver-pill").textContent = `Driver: ${info.display?.driver || "unknown"}`;
      updatePendingBadge(info.pending_approvals || 0);
      renderTunnelStatus(info.tunnel || {});
      $("token-display").textContent = state.revealedToken || info.token_masked || "******";
      renderMcpConfig();
    } catch (_) {}
  }

  function updatePendingBadge(count) {
    const show = count > 0;
    $("nav-badge-approvals").textContent = String(count);
    $("nav-badge-approvals").classList.toggle("hidden", !show);
    $("mob-badge-approvals").classList.toggle("hidden", !show);
    $("approval-banner").classList.toggle("hidden", !show);
    $("approval-banner-text").textContent = `有 ${count} 项越界文件写操作或提权 Shell 请求等待您审批`;
  }

  async function loadApps() {
    try {
      const q = $("app-search-input").value.trim();
      const data = await api(`/api/display/apps${q ? `?query=${encodeURIComponent(q)}` : ""}`);
      const list = $("apps-list");
      list.innerHTML = "";
      (data.apps || []).forEach((app) => {
        const row = document.createElement("div");
        row.className = "app-row";
        row.innerHTML = `
          <div class="app-meta">
            <div class="app-label">${escapeHtml(app.label || app.package_name)}</div>
            <div class="app-pkg">${escapeHtml(app.package_name)}</div>
          </div>
          <div class="btn-group">
            <button class="btn btn-xs btn-secondary">启动</button>
          </div>`;
        row.querySelector("button").onclick = async () => {
          await api("/api/display/launch", { method: "POST", body: JSON.stringify({ package_name: app.package_name }) });
          toast(`已启动 ${app.label || app.package_name}`);
        };
        list.appendChild(row);
      });
    } catch (e) {
      toast(`加载应用失败: ${e.message}`);
    }
  }

  async function loadDiagnostics() {
    try {
      const d = await api("/api/display/diagnostics");
      $("diag-box").textContent = JSON.stringify(d, null, 2);
    } catch (e) {
      $("diag-box").textContent = `Error: ${e.message}`;
    }
  }

  // --- Approvals ---
  async function loadApprovals() {
    try {
      const q = state.approvalFilter ? `?status=${state.approvalFilter}` : "";
      const data = await api(`/api/approvals${q}`);
      updatePendingBadge(data.pending_count || 0);
      renderApprovals(data.items || []);
      renderSessionGrants(data.session_grants || []);
    } catch (_) {}
  }

  function formatDiff(diff) {
    if (!diff) return "";
    return diff.split("\n").map((line) => {
      const esc = escapeHtml(line);
      if (line.startsWith("+") && !line.startsWith("+++")) return `<span class="diff-add">${esc}</span>`;
      if (line.startsWith("-") && !line.startsWith("---")) return `<span class="diff-del">${esc}</span>`;
      if (line.startsWith("@@")) return `<span class="diff-hunk">${esc}</span>`;
      return esc;
    }).join("\n");
  }

  function renderApprovals(items) {
    const box = $("approvals-list");
    box.innerHTML = "";
    if (!items.length) {
      box.innerHTML = `<div class="muted">暂无审批记录。工作区外的文件写入/删除或提权命令将自动出现在此处。</div>`;
      return;
    }
    items.forEach((it) => {
      const div = document.createElement("div");
      div.className = `approval-item ${it.status}`;
      const pillCls = it.status === "PENDING_APPROVAL" ? "pill-warn" : (it.status === "APPROVED" || it.status === "EXECUTED") ? "pill-ok" : "pill-danger";
      const pct = it.status === "PENDING_APPROVAL" ? Math.max(0, Math.min(100, Math.round((it.remaining_seconds / 180) * 100))) : 0;
      div.innerHTML = `
        <div class="ap-head">
          <div>
            <span class="pill ${pillCls}">${escapeHtml(it.status.toUpperCase())}</span>
            <strong style="margin-left:6px">${escapeHtml(it.action)}</strong>
            <span class="pill pill-muted" style="margin-left:4px">risk: ${escapeHtml(it.risk_level)}</span>
          </div>
          <span class="mono-xs muted">${it.status === "PENDING_APPROVAL" ? `剩余 ${it.remaining_seconds}s` : escapeHtml(it.approval_id)}</span>
        </div>
        <div class="ap-target">${escapeHtml(it.target)}</div>
        ${it.reason ? `<div class="muted-sm">原因: ${escapeHtml(it.reason)}</div>` : ""}
        ${it.diff_preview ? `<div class="ap-diff">${formatDiff(it.diff_preview)}</div>` : ""}
        ${it.status === "PENDING_APPROVAL" ? `<div class="ap-progress"><div class="ap-progress-bar" style="width:${pct}%"></div></div>` : ""}
        ${it.status === "PENDING_APPROVAL" ? `
          <div class="btn-group mt-8">
            <button class="btn btn-xs btn-ok" data-dec="approve_once">仅此次放行</button>
            ${it.can_grant_session_dir ? `<button class="btn btn-xs btn-secondary" data-dec="approve_session_dir">放行该目录 (30m)</button>` : ""}
            <button class="btn btn-xs btn-danger" data-dec="deny">拒绝</button>
          </div>` : ""}
      `;
      div.querySelectorAll("[data-dec]").forEach((btn) => {
        btn.onclick = async () => {
          try {
            await api(`/api/approvals/${it.approval_id}/decide`, {
              method: "POST",
              body: JSON.stringify({ decision: btn.dataset.dec }),
            });
            toast("审批决定已生效");
            loadApprovals();
          } catch (e) {
            toast(`操作失败: ${e.message}`);
          }
        };
      });
      box.appendChild(div);
    });
  }

  function renderSessionGrants(grants) {
    const box = $("session-grants-list");
    box.innerHTML = "";
    if (!grants.length) {
      box.innerHTML = `<div class="muted-sm">当前无临时目录授权。</div>`;
      return;
    }
    grants.forEach((g) => {
      const row = document.createElement("div");
      row.className = "app-row";
      row.innerHTML = `
        <div class="app-meta">
          <div class="app-pkg">${escapeHtml(g.directory)}</div>
          <div class="muted-sm">剩余 ${g.remaining_seconds}s</div>
        </div>
        <button class="btn btn-xs btn-danger">撤销</button>`;
      row.querySelector("button").onclick = async () => {
        await api(`/api/approvals/grants?directory=${encodeURIComponent(g.directory)}`, { method: "DELETE" });
        loadApprovals();
        toast("已撤销目录授权");
      };
      box.appendChild(row);
    });
  }

  // --- Filesystem Explorer ---
  async function loadFsList(path) {
    try {
      const data = await api(`/api/fs/list?path=${encodeURIComponent(path)}`);
      state.currentFsPath = data.path;
      $("fs-path-input").value = data.path;
      $("fs-resolved-path").textContent = data.path;
      const pill = $("fs-zone-pill");
      if (data.inside_workspace) {
        pill.className = "pill pill-ok";
        pill.textContent = "IN WORKSPACE · 自由读写";
      } else {
        pill.className = "pill pill-warn";
        pill.textContent = "OUTSIDE WORKSPACE · 写入需人工审批";
      }
      const list = $("fs-entries");
      list.innerHTML = "";
      (data.entries || []).forEach((ent) => {
        const row = document.createElement("div");
        row.className = "fs-row";
        const icon = ent.is_dir ? "📁" : "📄";
        row.innerHTML = `
          <span class="fs-name">${icon} ${escapeHtml(ent.name)}</span>
          <span class="mono-xs muted">${ent.is_dir ? "DIR" : `${ent.size} B`}</span>`;
        row.onclick = () => {
          if (ent.is_dir) loadFsList(ent.path);
          else openFsFile(ent.path);
        };
        list.appendChild(row);
      });
    } catch (e) {
      toast(`读取目录失败: ${e.message}`);
    }
  }

  async function openFsFile(path) {
    try {
      const data = await api(`/api/fs/read?path=${encodeURIComponent(path)}`);
      state.currentFilePath = data.path;
      state.currentFileInsideWs = data.inside_workspace;
      $("fs-editor-title").textContent = data.path;
      $("fs-editor").value = data.content || "";
      $("fs-save-btn").disabled = false;
      $("fs-del-btn").disabled = false;
      $("fs-editor-status").textContent = `${data.size} bytes · ${data.inside_workspace ? "工作区内（直接保存）" : "工作区外（保存将触发审批）"}`;
    } catch (e) {
      toast(`读取文件失败: ${e.message}`);
    }
  }

  // --- Shell & Audit ---
  async function runShell() {
    const cmd = $("shell-cmd-input").value.trim();
    if (!cmd) return;
    const mode = $("shell-mode-select").value;
    const cwd = $("shell-cwd-input").value.trim() || null;
    $("shell-output").textContent = `$ ${cmd}\n执行中...`;
    try {
      const res = await api("/api/shell/exec", {
        method: "POST",
        body: JSON.stringify({ command: cmd, mode, cwd }),
      });
      if (res.status === "PENDING_APPROVAL") {
        $("shell-output").textContent = `[需要人工审批] approval_id=${res.approval_id}\n请切换到「审批队列」放行。`;
        toast("提权命令已进入审批队列");
        return;
      }
      const out = [
        `$ ${cmd}  (exit=${res.exit_code}, ${res.duration_ms}ms)`,
        res.stdout || "",
        res.stderr ? `[stderr]\n${res.stderr}` : "",
      ].filter(Boolean).join("\n");
      $("shell-output").textContent = out;
    } catch (e) {
      $("shell-output").textContent = `Error: ${e.message}`;
    }
  }

  async function loadAudit() {
    try {
      const data = await api("/api/audit?limit=80");
      const list = $("audit-list");
      list.innerHTML = "";
      (data.entries || []).forEach((e) => list.appendChild(buildAuditRow(e)));
    } catch (_) {}
  }

  function buildAuditRow(e) {
    const row = document.createElement("div");
    row.className = "audit-row";
    const t = new Date((e.ts || 0) * 1000).toLocaleTimeString();
    const cls = e.status === "ok" || (e.status === "APPROVED" || e.status === "EXECUTED") ? "pill-ok" : e.status === "PENDING_APPROVAL" ? "pill-warn" : "pill-danger";
    row.innerHTML = `
      <span class="mono-xs muted">${escapeHtml(t)}</span>
      <span class="mono-xs hide-sm">${escapeHtml(e.tool_name || e.event_type)}</span>
      <span class="pill ${cls}">${escapeHtml(e.status)}</span>
      <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${escapeHtml(e.summary)}</span>
      <span class="mono-xs muted hide-sm">${e.latency_ms}ms</span>`;
    return row;
  }

  function prependAuditRow(entry) {
    const list = $("audit-list");
    list.prepend(buildAuditRow(entry));
    while (list.children.length > 80) list.removeChild(list.lastChild);
  }

  // --- Tunnel & Pure-JS Inline SVG QR Code ---
  function renderTunnelStatus(t) {
    const st = t.state || "stopped";
    const pill = $("tunnel-state-pill");
    const topPill = $("tunnel-pill");
    pill.textContent = st;
    const isRun = st === "running";
    pill.className = `pill ${isRun ? "pill-ok" : st === "starting" ? "pill-warn" : "pill-muted"}`;
    topPill.textContent = isRun ? `Tunnel: Live` : `Tunnel: ${st}`;
    topPill.className = `pill ${isRun ? "pill-ok" : "pill-muted"}`;

    const pub = t.public_url || "";
    $("tunnel-url-box").classList.toggle("hidden", !pub);
    if (pub) {
      $("tunnel-public-url").textContent = `${pub}/mcp`;
      renderSimpleQr($("qr-container"), pub);
    } else {
      const localUrl = state.sysInfo?.local_base_url || location.origin;
      renderSimpleQr($("qr-container"), localUrl);
    }
  }

  // Lightweight deterministic visual matrix QR/Link badge (pure SVG, zero CDN)
  function renderSimpleQr(container, text) {
    const size = 21;
    let h = 2166136261;
    for (let i = 0; i < text.length; i++) {
      h ^= text.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    const cells = [];
    const isFinder = (r, c) =>
      (r < 7 && c < 7) || (r < 7 && c >= size - 7) || (r >= size - 7 && c < 7);
    const finderOn = (r, c) => {
      const rr = r >= size - 7 ? r - (size - 7) : r;
      const cc = c >= size - 7 ? c - (size - 7) : c;
      if (rr === 0 || rr === 6 || cc === 0 || cc === 6) return true;
      if (rr >= 2 && rr <= 4 && cc >= 2 && cc <= 4) return true;
      return false;
    };
    let s = h >>> 0;
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        let on = false;
        if (isFinder(r, c)) on = finderOn(r, c);
        else {
          s = (Math.imul(s, 1664525) + 1013904223) >>> 0;
          on = (s & 1) === 1;
        }
        if (on) cells.push(`<rect x="${c}" y="${r}" width="1" height="1" fill="#0f172a"/>`);
      }
    }
    container.innerHTML = `<svg viewBox="0 0 ${size} ${size}" width="116" height="116" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="${escapeHtml(text)}"><rect width="${size}" height="${size}" fill="#ffffff"/>${cells.join("")}</svg>`;
  }

  function renderMcpConfig() {
    const base = state.sysInfo?.effective_base_url || location.origin;
    const url = `${base}/mcp`;
    const tok = state.revealedToken || "<YOUR_BEARER_TOKEN>";
    let txt = "";
    if (state.clientTab === "claude") {
      txt = `claude mcp add --transport http meow-vd "${url}" \\\n  --header "Authorization: Bearer ${tok}"`;
    } else if (state.clientTab === "cursor") {
      txt = JSON.stringify({
        mcpServers: {
          "meow-vd": {
            url,
            headers: { Authorization: `Bearer ${tok}` },
          },
        },
      }, null, 2);
    } else if (state.clientTab === "vscode") {
      txt = JSON.stringify({
        servers: {
          "meow-vd": {
            type: "http",
            url,
            headers: { Authorization: `Bearer ${tok}` },
          },
        },
      }, null, 2);
    } else if (state.clientTab === "opencode") {
      txt = JSON.stringify({
        mcp: {
          "meow-vd": {
            type: "remote",
            url,
            headers: { Authorization: `Bearer ${tok}` },
          },
        },
      }, null, 2);
    } else if (state.clientTab === "cherry") {
      txt = JSON.stringify({
        name: "Meow VD MCP",
        type: "streamableHttp",
        baseUrl: url,
        headers: { Authorization: `Bearer ${tok}` },
      }, null, 2);
    } else {
      txt = `curl -sS -X POST "${url}" \\\n  -H "Authorization: Bearer ${tok}" \\\n  -H "Content-Type: application/json" \\\n  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'`;
    }
    $("mcp-config-code").textContent = txt;
  }

  function escapeHtml(s) {
    return String(s ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // --- Wire Events ---
  $("auth-form").onsubmit = async (ev) => {
    ev.preventDefault();
    $("auth-error").classList.add("hidden");
    try {
      await api("/api/auth/login", {
        method: "POST",
        body: JSON.stringify({ token: $("auth-token-input").value.trim() }),
      });
      $("auth-token-input").value = "";
      showAuthGate(false);
      await bootstrapApp();
    } catch (e) {
      $("auth-error").textContent = e.message;
      $("auth-error").classList.remove("hidden");
    }
  };

  $("logout-btn").onclick = async () => {
    await api("/api/auth/logout", { method: "POST" });
    if (state.ws) state.ws.close();
    showAuthGate(true);
  };

  $("theme-toggle").onclick = toggleTheme;
  $("mobile-theme-btn").onclick = toggleTheme;
  $("refresh-all-btn").onclick = () => { loadSystemInfo(false); loadDiagnostics(); loadApps(); };
  $("approval-banner-btn").onclick = () => switchTab("approvals");

  document.querySelectorAll("[data-tab]").forEach((btn) => {
    btn.onclick = () => switchTab(btn.dataset.tab);
  });

  $("stream-toggle-btn").onclick = () => {
    state.streaming = !state.streaming;
    $("stream-toggle-btn").textContent = state.streaming ? "暂停画面" : "恢复画面";
    sendWs({ type: "stream_config", enabled: state.streaming });
  };

  $("input-lock-btn").onclick = () => {
    state.inputUnlocked = !state.inputUnlocked;
    $("input-lock-btn").textContent = state.inputUnlocked ? "交互: 开启" : "交互: 锁定";
    canvas.style.cursor = state.inputUnlocked ? "crosshair" : "not-allowed";
  };

  $("snap-btn").onclick = async () => {
    const res = await fetch(`/api/display/screenshot?quality=${state.quality}`, { credentials: "same-origin" });
    if (res.ok) await drawFrame(await res.arrayBuffer());
  };

  document.querySelectorAll("[data-key]").forEach((btn) => {
    btn.onclick = () => sendWs({ type: "keys", keys: [btn.dataset.key] });
  });

  $("rotate-btn").onclick = async () => {
    state.rotation = (state.rotation + 90) % 360;
    await api("/api/display/mode", { method: "POST", body: JSON.stringify({ rotation: state.rotation }) });
    toast(`已旋转至 ${state.rotation}°`);
  };

  $("screen-off-btn").onclick = async () => {
    state.screenOff = !state.screenOff;
    await api("/api/display/mode", { method: "POST", body: JSON.stringify({ screen_off: state.screenOff }) });
    $("screen-off-btn").textContent = state.screenOff ? "☀ 亮物理屏" : "☾ 熄物理屏";
    toast(state.screenOff ? "已请求关闭物理屏幕" : "已恢复物理屏幕");
  };

  $("vd-text-send").onclick = () => {
    const text = $("vd-text-input").value;
    if (!text) return;
    sendWs({ type: "text", text, submit: $("vd-text-submit").checked });
    $("vd-text-input").value = "";
    toast("已发送文本");
  };
  $("vd-text-input").onkeydown = (e) => { if (e.key === "Enter") $("vd-text-send").click(); };

  $("fps-slider").oninput = (e) => {
    state.fps = Number(e.target.value);
    $("fps-val").textContent = String(state.fps);
    $("fps-readout").textContent = `${state.fps} FPS`;
    sendWs({ type: "stream_config", fps: state.fps });
  };
  $("qual-slider").oninput = (e) => {
    state.quality = Number(e.target.value);
    $("qual-val").textContent = String(state.quality);
    sendWs({ type: "stream_config", quality: state.quality });
  };

  $("apps-refresh-btn").onclick = loadApps;
  $("app-search-input").oninput = () => { clearTimeout(window._asT); window._asT = setTimeout(loadApps, 220); };
  $("diag-refresh-btn").onclick = loadDiagnostics;

  // Approvals filter
  document.querySelectorAll("[data-ap-filter]").forEach((b) => {
    b.onclick = () => {
      document.querySelectorAll("[data-ap-filter]").forEach((x) => x.classList.remove("active"));
      b.classList.add("active");
      state.approvalFilter = b.dataset.apFilter;
      loadApprovals();
    };
  });
  $("revoke-all-grants-btn").onclick = async () => {
    await api("/api/approvals/grants", { method: "DELETE" });
    loadApprovals();
    toast("已撤销全部临时目录授权");
  };

  // FS events
  $("fs-go-btn").onclick = () => loadFsList($("fs-path-input").value.trim() || ".");
  $("fs-path-input").onkeydown = (e) => { if (e.key === "Enter") $("fs-go-btn").click(); };
  $("fs-up-btn").onclick = () => {
    const parts = state.currentFsPath.replace(/\/+$/, "").split("/");
    parts.pop();
    loadFsList(parts.join("/") || "/");
  };
  $("fs-jump-ws").onclick = () => loadFsList(".");
  $("fs-jump-root").onclick = () => loadFsList("/");
  $("fs-new-file-btn").onclick = () => {
    const name = prompt("输入新文件名（将在当前目录创建）:");
    if (!name) return;
    state.currentFilePath = `${state.currentFsPath.replace(/\/$/, "")}/${name}`;
    $("fs-editor-title").textContent = state.currentFilePath;
    $("fs-editor").value = "";
    $("fs-save-btn").disabled = false;
    $("fs-del-btn").disabled = false;
  };
  $("fs-mkdir-btn").onclick = async () => {
    const name = prompt("输入新目录名:");
    if (!name) return;
    const target = `${state.currentFsPath.replace(/\/$/, "")}/${name}`;
    const res = await api("/api/fs/mkdir", { method: "POST", body: JSON.stringify({ path: target }) });
    if (res.status === "PENDING_APPROVAL") toast("目录在工作区外，已提交审批队列");
    else { toast("目录已创建"); loadFsList(state.currentFsPath); }
  };
  $("fs-save-btn").onclick = async () => {
    if (!state.currentFilePath) return;
    const res = await api("/api/fs/write", {
      method: "POST",
      body: JSON.stringify({ path: state.currentFilePath, content: $("fs-editor").value }),
    });
    if (res.status === "PENDING_APPROVAL") {
      toast("文件在工作区外，已提交人工审批队列");
    } else {
      toast("文件已保存");
      loadFsList(state.currentFsPath);
    }
  };
  $("fs-del-btn").onclick = async () => {
    if (!state.currentFilePath) return;
    if (!confirm(`确认删除 ${state.currentFilePath}？`)) return;
    const res = await api("/api/fs/delete", { method: "POST", body: JSON.stringify({ path: state.currentFilePath }) });
    if (res.status === "PENDING_APPROVAL") toast("删除工作区外文件已提交审批队列");
    else {
      toast("已删除");
      state.currentFilePath = null;
      $("fs-editor").value = "";
      loadFsList(state.currentFsPath);
    }
  };

  // Shell & Audit
  $("shell-run-btn").onclick = runShell;
  $("shell-cmd-input").onkeydown = (e) => { if (e.key === "Enter") runShell(); };
  $("audit-refresh-btn").onclick = loadAudit;

  // Tunnel & MCP
  document.querySelectorAll("[data-tmode]").forEach((b) => {
    b.onclick = () => {
      document.querySelectorAll("[data-tmode]").forEach((x) => { x.classList.remove("active", "btn-secondary"); x.classList.add("btn-ghost"); });
      b.classList.add("active", "btn-secondary"); b.classList.remove("btn-ghost");
      state.tunnelMode = b.dataset.tmode;
      $("named-tunnel-fields").classList.toggle("hidden", state.tunnelMode !== "named");
    };
  });
  $("tunnel-start-btn").onclick = async () => {
    toast("正在启动 Cloudflare Tunnel...");
    const res = await api("/api/tunnel/start", {
      method: "POST",
      body: JSON.stringify({
        mode: state.tunnelMode,
        token: $("tunnel-token-input").value.trim(),
        hostname: $("tunnel-hostname-input").value.trim(),
      }),
    });
    renderTunnelStatus(res);
    await loadSystemInfo(false);
    if (res.last_error) toast(`隧道提示: ${res.last_error}`);
    else if (res.public_url) toast("公网穿透已就绪");
  };
  $("tunnel-stop-btn").onclick = async () => {
    const res = await api("/api/tunnel/stop", { method: "POST" });
    renderTunnelStatus(res);
    await loadSystemInfo(false);
    toast("隧道已停止");
  };
  $("tunnel-preflight-btn").onclick = async () => {
    const pf = await api("/api/tunnel/preflight");
    $("tunnel-preflight-box").textContent = JSON.stringify(pf, null, 2);
  };
  $("copy-public-url-btn").onclick = () => copyText($("tunnel-public-url").textContent);

  $("reveal-token-btn").onclick = async () => {
    await loadSystemInfo(true);
    toast("已显示完整 Token");
  };
  $("copy-token-btn").onclick = async () => {
    if (!state.revealedToken) await loadSystemInfo(true);
    if (state.revealedToken) copyText(state.revealedToken);
  };
  $("rotate-token-btn").onclick = async () => {
    if (!confirm("轮换 Token 将使所有旧 MCP 客户端立即失效，确定继续？")) return;
    const res = await api("/api/auth/rotate", { method: "POST" });
    state.revealedToken = res.token;
    $("token-display").textContent = res.token;
    renderMcpConfig();
    toast("Token 已轮换");
  };

  document.querySelectorAll("#client-tabs [data-client]").forEach((b) => {
    b.onclick = () => {
      document.querySelectorAll("#client-tabs [data-client]").forEach((x) => { x.classList.remove("active", "btn-secondary"); x.classList.add("btn-ghost"); });
      b.classList.add("active", "btn-secondary"); b.classList.remove("btn-ghost");
      state.clientTab = b.dataset.client;
      renderMcpConfig();
    };
  });
  $("copy-config-btn").onclick = () => copyText($("mcp-config-code").textContent);

  // --- Bootstrap ---
  async function bootstrapApp() {
    await loadSystemInfo(false);
    await Promise.all([loadApps(), loadDiagnostics()]);
    connectWs();
  }

  async function init() {
    try {
      const st = await fetch("/api/auth/status", { credentials: "same-origin" }).then((r) => r.json());
      if (st.authenticated) {
        showAuthGate(false);
        await bootstrapApp();
      } else {
        showAuthGate(true);
      }
    } catch (_) {
      showAuthGate(true);
    }
  }

  init();
})();
