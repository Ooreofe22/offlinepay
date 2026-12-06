// Owo Bank operations console. Plain JavaScript, no build step: Spring Boot serves this file as it is.
// Every value from the server is written with textContent (or SVG text nodes), never innerHTML,
// so names and token details can't inject markup.
"use strict";

const REFRESH_MS = 5000;
const SVG = "http://www.w3.org/2000/svg";

// Settlement checks in the order SettlementService runs them, in words a person understands.
const CHECKS = [
  ["MALFORMED_TOKEN", "Unreadable token"],
  ["FORGED_CERTIFICATE", "Certificate not from the bank"],
  ["CERTIFICATE_DEVICE_MISMATCH", "Certificate for another phone"],
  ["TAMPERED_TOKEN", "Edited after signing"],
  ["UNKNOWN_DEVICE", "Unknown phone"],
  ["KEY_MISMATCH", "Key doesn't match the phone"],
  ["CERTIFICATE_EXPIRED", "Expired certificate"],
  ["TIMESTAMP_BEFORE_CERTIFICATE", "Dated before its certificate"],
  ["SETTLEMENT_DEADLINE_PASSED", "Arrived after the deadline"],
  ["OVER_CERTIFICATE_LIMIT", "Over the certificate limit"],
  ["CERTIFICATE_REVOKED", "From a frozen phone"],
  ["NOT_A_PARTY", "Sent in by a stranger"],
  ["DOUBLE_SPEND_DETECTED", "Double-spend caught"],
  ["OVERSPEND_DETECTED", "Overspend caught"],
];
const CHECK_NAME = Object.fromEntries(CHECKS);
const isFraud = type => type.endsWith("_DETECTED");

const VIEWS = {
  overview: ["Overview", "Money moving through the bank, and what was stopped"],
  payments: ["Payments", "Every payment uploaded by a phone, newest first"],
  security: ["Security log", "Every token settlement refused or flagged"],
  accounts: ["Accounts", "Customers, their balances and anything held"],
  devices: ["Phones", "Registered phones, their hardware and their offline wallets"],
  ledger: ["Ledger check", "Do the books add up?"],
  audit: ["Audit log", "Every change made from this console"],
};

const state = {
  key: "",
  view: "overview",
  range: "24h",
  filters: { pay: "all", acc: "all", dev: "all" },
  cache: {},
};

// ---------- small helpers ----------

const $ = id => document.getElementById(id);

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  setAttrs(node, attrs);
  append(node, children);
  return node;
}

function svg(tag, attrs, ...children) {
  const node = document.createElementNS(SVG, tag);
  setAttrs(node, attrs);
  append(node, children);
  return node;
}

function setAttrs(node, attrs) {
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === "class") node.setAttribute("class", v);
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v === true ? "" : v);
  }
}

function append(node, children) {
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
}

const fmt = new Intl.NumberFormat("en-NG", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const naira = n => (Number(n) < 0 ? "-₦" : "₦") + fmt.format(Math.abs(Number(n || 0)));
const nairaWhole = n => "₦" + Math.round(Number(n || 0)).toLocaleString("en-NG");
function nairaCompact(n) {
  const v = Number(n || 0);
  if (v >= 1e6) return "₦" + (v / 1e6).toFixed(v >= 1e7 ? 0 : 1).replace(/\.0$/, "") + "M";
  if (v >= 1e3) return "₦" + (v / 1e3).toFixed(v >= 1e4 ? 0 : 1).replace(/\.0$/, "") + "K";
  return "₦" + Math.round(v);
}
const count = n => Number(n || 0).toLocaleString("en-NG");
const clock = t => t ? new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false }) : "";
const when = t => t ? new Date(t).toLocaleString([], { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", hour12: false }) : "";
const ago = t => {
  if (!t) return "Never";
  const s = Math.round((Date.now() - new Date(t)) / 1000);
  if (s < 60) return "Just now";
  if (s < 3600) return Math.round(s / 60) + " min ago";
  if (s < 86400) return Math.round(s / 3600) + " h ago";
  return Math.round(s / 86400) + " days ago";
};
const short = s => s ? s.slice(0, 10) + "…" : "";

function badge(text, kind) { return el("span", { class: "badge " + kind }, text); }
const STATUS = {
  ACTIVE: ["Active", "good"], SUSPENDED: ["Suspended", "bad"], FROZEN: ["Frozen", "bad"], REVOKED: ["Replaced", "neutral"],
  SETTLED: ["Settled", "good"], ON_HOLD: ["On hold", "info"], RELEASED: ["Returned to payer", "neutral"],
};
const statusBadge = s => badge(...(STATUS[s] || [s, "neutral"]));
const fraudBadge = f => f === "NONE" ? null : badge(f === "DOUBLE_SPEND" ? "Double-spend" : "Overspend", "bad");
const LEVEL = { STRONGBOX: ["Secure chip", "good"], TEE: ["TEE", "info"], SOFTWARE: ["Software only", "bad"], UNVERIFIED: ["Unverified", "neutral"] };
const levelBadge = l => badge(...(LEVEL[l] || [l, "neutral"]));
const eventBadge = t => badge(CHECK_NAME[t] || t, isFraud(t) ? "bad" : "warn");

let toastTimer;
function toast(message, isError) {
  const t = $("toast");
  t.textContent = message;
  t.className = "toast show" + (isError ? " error" : "");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.className = "toast"; }, 3400);
}

function store(key, value) {
  try { value === null ? sessionStorage.removeItem(key) : sessionStorage.setItem(key, value); } catch (e) { /* private window */ }
}
function recall(key) {
  try { return sessionStorage.getItem(key) || ""; } catch (e) { return ""; }
}

// ---------- talking to the server ----------

class Unauthorized extends Error {}

async function api(path, options = {}) {
  const res = await fetch(path, {
    method: options.method || "GET",
    headers: { "X-Admin-Key": state.key, ...(options.body ? { "Content-Type": "application/json" } : {}) },
    body: options.body ? JSON.stringify(options.body) : undefined,
  });
  if (res.status === 401) throw new Unauthorized("That admin key isn't right");
  const data = await res.json().catch(() => null);
  if (!res.ok) throw new Error((data && data.message) || "The server answered " + res.status);
  return data;
}

async function act(button, path, body, doneMessage) {
  button.disabled = true;
  try {
    await api(path, { method: "POST", body });
    toast(doneMessage);
    await refresh();
    return true;
  } catch (err) {
    if (err instanceof Unauthorized) { lock(err.message); return false; }
    toast(err.message, true);
    return false;
  } finally {
    button.disabled = false;
  }
}

function handle(err) {
  if (err instanceof Unauthorized) return lock(err.message);
  toast(err.message, true);
}

// ---------- tables ----------

function table(target, columns, rows, { onRow, empty } = {}) {
  const box = typeof target === "string" ? $(target) : target;
  if (!rows.length) {
    box.replaceChildren(el("p", { class: "empty" }, empty || "Nothing here yet."));
    return;
  }
  const head = el("tr", {}, columns.map(c => el("th", { class: c.num ? "num" : null, scope: "col" }, c.label)));
  const body = rows.map(row => {
    const tr = el("tr", onRow ? { class: "clickable", tabindex: "0" } : {},
      columns.map(c => el("td", { class: [c.num && "num", c.wrap && "wrap"].filter(Boolean).join(" ") || null }, c.cell(row))));
    if (onRow) {
      tr.addEventListener("click", e => { if (!e.target.closest("button")) onRow(row); });
      tr.addEventListener("keydown", e => { if (e.key === "Enter") onRow(row); });
    }
    return tr;
  });
  box.replaceChildren(el("div", { class: "table-wrap" }, el("table", {}, el("thead", {}, head), el("tbody", {}, body))));
}

const two = (main, sub) => [main, sub ? el("span", { class: "sub" }, sub) : null];

// ---------- the books chip (every view) ----------

const ICON_OK = () => svg("svg", { viewBox: "0 0 20 20", fill: "none", stroke: "currentColor", "stroke-width": "2", "stroke-linecap": "round", "stroke-linejoin": "round", "aria-hidden": "true" },
  svg("circle", { cx: "10", cy: "10", r: "8" }), svg("path", { d: "M6.5 10.5l2.3 2.3 4.7-5" }));
const ICON_BAD = () => svg("svg", { viewBox: "0 0 20 20", fill: "none", stroke: "currentColor", "stroke-width": "2", "stroke-linecap": "round", "aria-hidden": "true" },
  svg("circle", { cx: "10", cy: "10", r: "8" }), svg("path", { d: "M10 6v5M10 14h.01" }));

function renderBooksChip(rec) {
  const chip = $("booksChip");
  chip.hidden = false;
  chip.className = "books-chip " + (rec.balanced ? "ok" : "problem");
  chip.replaceChildren(rec.balanced ? ICON_OK() : ICON_BAD(),
    rec.balanced ? `Books balance: ${count(rec.entries)} entries` : `Books don't balance: ${rec.problems.length} problem${rec.problems.length === 1 ? "" : "s"}`);
  chip.setAttribute("aria-label", rec.balanced ? "The ledger reconciles with every balance" : "The ledger does not reconcile; open the ledger check");
}

function renderNavCounts(stats) {
  const set = (id, n) => { $(id).hidden = !n; $(id).textContent = n || ""; };
  set("navHold", stats.paymentsOnHold);
  set("navReview", stats.accountsUnderReview);
  set("navFrozen", stats.frozenDevices);
}

// ---------- overview ----------

function renderOverview({ stats, payments, events, accounts }) {
  const blocked = CHECKS.filter(([t]) => !isFraud(t)).reduce((n, [t]) => n + (stats.securityEventsByType[t] || 0), 0);
  const frauds = stats.doubleSpends + stats.overspends;
  const heldTotal = accounts.reduce((s, a) => s + Number(a.held || 0), 0);

  $("kpis").replaceChildren(
    kpi("Settled volume", nairaWhole(stats.settledVolume), `${count(stats.settledPayments)} payments settled`, true),
    kpi("Customers", count(stats.users), `${count(stats.devices)} phones registered`),
    kpi("Bad tokens stopped", count(blocked), "Refused, no money moved"),
    kpi("Fraud caught", count(frauds), `${count(stats.doubleSpends)} double-spends, ${count(stats.overspends)} overspends`),
  );

  $("attention").replaceChildren(
    attention("#payments", "Payments on hold", count(stats.paymentsOnHold), stats.paymentsOnHold > 0 && "info", () => setFilter("pay", "ON_HOLD")),
    attention("#accounts", "Money held for review", nairaWhole(heldTotal), heldTotal > 0 && "warn", () => setFilter("acc", "held")),
    attention("#accounts", "Accounts under review", count(stats.accountsUnderReview), stats.accountsUnderReview > 0 && "warn", () => setFilter("acc", "review")),
    attention("#devices", "Phones frozen", count(stats.frozenDevices), stats.frozenDevices > 0 && "bad", () => setFilter("dev", "FROZEN")),
  );

  volumeChart(payments);
  checksChart(stats);

  table("recentPayments", [
    { label: "When", cell: p => when(p.settledAt || p.signedAt) },
    { label: "Payment", cell: p => two(p.payer, "to " + p.receiver) },
    { label: "Amount", num: true, cell: p => naira(p.amount) },
    { label: "", cell: p => fraudBadge(p.fraudFlag) || statusBadge(p.status) },
  ], payments.slice(0, 6), { onRow: p => openPayment(p.paymentId), empty: "No payments yet. They appear when a phone syncs." });

  table("recentEvents", [
    { label: "When", cell: e => when(e.createdAt) },
    { label: "Check", cell: e => eventBadge(e.type) },
    { label: "Detail", wrap: true, cell: e => e.detail || "" },
  ], events.slice(0, 6), { empty: "Nothing stopped yet." });
}

function kpi(label, value, note, hero) {
  return el("div", { class: "kpi" + (hero ? " hero" : "") },
    el("p", { class: "kpi-label" }, label), el("p", { class: "kpi-value" }, value), el("p", { class: "kpi-note" }, note));
}

function attention(href, label, value, kind, onclick) {
  return el("a", { href, class: kind ? "active " + kind : null, onclick }, label, el("strong", {}, value));
}

// ---------- charts (hand-drawn SVG, one series each) ----------

const tip = $("tooltip");
function showTip(e, title, body) {
  tip.replaceChildren(el("strong", {}, title), body);
  tip.hidden = false;
  const x = Math.min(e.clientX + 14, window.innerWidth - tip.offsetWidth - 8);
  tip.style.left = x + "px";
  tip.style.top = (e.clientY - tip.offsetHeight - 12) + "px";
}
function hideTip() { tip.hidden = true; }

/** A column whose top corners are rounded (4px) and whose base is square on the baseline. */
function columnPath(x, y, w, h) {
  const r = Math.min(4, h, w / 2);
  return `M${x} ${y + h}V${y + r}Q${x} ${y} ${x + r} ${y}H${x + w - r}Q${x + w} ${y} ${x + w} ${y + r}V${y + h}Z`;
}
/** A bar growing right from the baseline, its far end rounded. */
function barPath(x, y, w, h) {
  const r = Math.min(4, w, h / 2);
  return `M${x} ${y}H${x + w - r}Q${x + w} ${y} ${x + w} ${y + r}V${y + h - r}Q${x + w} ${y + h} ${x + w - r} ${y + h}H${x}Z`;
}

/** Charts are drawn at the box's real width, so 1 unit = 1 pixel and text stays its true size. */
function chartWidth(id) {
  return Math.max(280, Math.floor($(id).clientWidth || 600));
}

let resizeTimer;
window.addEventListener("resize", () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => { if (state.view === "overview") refresh(); }, 150);
});

function niceMax(v) {
  if (v <= 0) return 1000;
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  const n = v / p;
  return (n <= 1 ? 1 : n <= 2 ? 2 : n <= 5 ? 5 : 10) * p;
}

function volumeBuckets(payments, range) {
  const now = new Date();
  const hours = range === "24h";
  const n = hours ? 24 : 14;
  const step = hours ? 3600e3 : 86400e3;
  const end = new Date(now);
  if (hours) end.setMinutes(0, 0, 0); else end.setHours(0, 0, 0, 0);
  const start = end.getTime() - (n - 1) * step;
  const buckets = Array.from({ length: n }, (_, i) => ({ at: new Date(start + i * step), amount: 0, payments: 0 }));
  for (const p of payments) {
    if (p.status !== "SETTLED" || !p.settledAt) continue;
    const i = Math.floor((new Date(p.settledAt).getTime() - start) / step);
    if (i >= 0 && i < n) { buckets[i].amount += Number(p.amount); buckets[i].payments += 1; }
  }
  return { buckets, hours };
}

function volumeChart(payments) {
  const { buckets, hours } = volumeBuckets(payments, state.range);
  const total = buckets.reduce((s, b) => s + b.amount, 0);
  const n = buckets.reduce((s, b) => s + b.payments, 0);
  $("volumeTitle").textContent = hours ? "Settled volume, last 24 hours" : "Settled volume, last 14 days";
  $("volumeSub").textContent = n ? `${naira(total)} across ${count(n)} payment${n === 1 ? "" : "s"}` : "No settled payments in this period";

  const W = chartWidth("volumeChart"), H = 236, left = 48, right = 8, top = 12, bottom = 26;
  const plotW = W - left - right, plotH = H - top - bottom;
  const max = niceMax(Math.max(...buckets.map(b => b.amount)));
  const band = plotW / buckets.length, bw = Math.min(24, band * 0.62);
  const y = v => top + plotH - (v / max) * plotH;

  const grid = [0, 0.25, 0.5, 0.75, 1].map(f => {
    const v = max * f, yy = y(v);
    return svg("g", {},
      svg("line", { class: f === 0 ? "base" : "grid", x1: left, x2: W - right, y1: yy, y2: yy }),
      svg("text", { class: "tick", x: left - 8, y: yy + 4, "text-anchor": "end" }, nairaCompact(v)));
  });

  const marks = buckets.map((b, i) => {
    const x = left + i * band + (band - bw) / 2;
    const h = Math.max(0, y(0) - y(b.amount));
    const label = hours ? b.at.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false })
      : b.at.toLocaleDateString([], { day: "numeric", month: "short" });
    const showLabel = hours ? i % 4 === 0 : i % 2 === 0;
    const bar = h > 0 ? svg("path", { class: "bar", d: columnPath(x, y(b.amount), bw, h) }) : null;
    const hit = svg("rect", {
      class: "hit", x: left + i * band, y: top, width: band, height: plotH + 4,
      onmousemove: e => { bar && bar.classList.add("hover"); showTip(e, label, `${naira(b.amount)} in ${count(b.payments)} payment${b.payments === 1 ? "" : "s"}`); },
      onmouseleave: () => { bar && bar.classList.remove("hover"); hideTip(); },
    });
    return svg("g", {}, bar, hit,
      showLabel && band * (hours ? 4 : 2) >= 44 ? svg("text", { class: "tick", x: left + i * band + band / 2, y: H - 6, "text-anchor": "middle" }, label) : null);
  });

  const chart = svg("svg", { viewBox: `0 0 ${W} ${H}`, role: "img", "aria-label": $("volumeTitle").textContent + ". " + $("volumeSub").textContent }, grid, marks);
  $("volumeChart").replaceChildren(chart, chartTable(["Period", "Payments", "Amount"],
    buckets.filter(b => b.payments).map(b => [hours ? when(b.at) : b.at.toLocaleDateString(), count(b.payments), naira(b.amount)])));
}

function checksChart(stats) {
  const rows = CHECKS.map(([type, name]) => ({ type, name, n: stats.securityEventsByType[type] || 0 }))
    .filter(r => r.n > 0).sort((a, b) => b.n - a.n);
  const total = rows.reduce((s, r) => s + r.n, 0);
  $("checksSub").textContent = total
    ? `${count(total)} token${total === 1 ? "" : "s"} stopped or flagged; ${CHECKS.length - rows.length} checks haven't fired`
    : "Nothing stopped yet";
  if (!rows.length) {
    $("checksChart").replaceChildren(el("p", { class: "chart-empty" }, "No token has been refused or flagged yet."));
    return;
  }
  const W = chartWidth("checksChart"), labelW = Math.min(210, W * 0.42), right = 40, rowH = 32, barH = 14, top = 4;
  const H = top + rows.length * rowH;
  const max = Math.max(...rows.map(r => r.n));
  const x = v => (v / max) * (W - labelW - right);
  const marks = rows.map((r, i) => {
    const yy = top + i * rowH, w = Math.max(2, x(r.n));
    const bar = svg("path", { class: "bar neutral", d: barPath(labelW, yy + (rowH - barH) / 2, w, barH) });
    return svg("g", {},
      svg("text", { class: "label", x: 0, y: yy + rowH / 2 + 4 }, r.name),
      bar,
      svg("text", { class: "value", x: labelW + w + 8, y: yy + rowH / 2 + 4 }, count(r.n)),
      svg("rect", {
        class: "hit", x: 0, y: yy, width: W, height: rowH,
        onmousemove: e => { bar.classList.add("hover"); showTip(e, r.name, isFraud(r.type) ? `${count(r.n)} caught after sync` : `${count(r.n)} refused, no money moved`); },
        onmouseleave: () => { bar.classList.remove("hover"); hideTip(); },
      }));
  });
  const chart = svg("svg", { viewBox: `0 0 ${W} ${H}`, role: "img", "aria-label": "Tokens stopped at settlement, by check" }, marks);
  $("checksChart").replaceChildren(chart, chartTable(["Check", "Tokens"], rows.map(r => [r.name, count(r.n)])));
}

function chartTable(headers, rows) {
  if (!rows.length) return null;
  return el("details", { class: "chart-table" }, el("summary", {}, "View as table"),
    el("table", {}, el("thead", {}, el("tr", {}, headers.map((h, i) => el("th", { class: i ? "num" : null }, h)))),
      el("tbody", {}, rows.map(r => el("tr", {}, r.map((c, i) => el("td", { class: i ? "num" : null }, c)))))));
}

// ---------- list views ----------

function setFilter(group, value) {
  state.filters[group] = value;
  document.querySelectorAll(`[data-${group}]`).forEach(b => b.setAttribute("aria-pressed", String(b.dataset[group] === value)));
}

function renderPayments(payments) {
  const f = state.filters.pay, q = $("paySearch").value.trim().toLowerCase();
  let rows = f === "all" ? payments : f === "fraud" ? payments.filter(p => p.fraudFlag !== "NONE") : payments.filter(p => p.status === f);
  if (q) rows = rows.filter(p => (p.payer + " " + p.receiver + " " + p.paymentId).toLowerCase().includes(q));
  table("paymentsTable", [
    { label: "When", cell: p => two(when(p.settledAt || p.signedAt), p.settledAt ? null : "signed " + when(p.signedAt)) },
    { label: "From", cell: p => p.payer },
    { label: "To", cell: p => p.receiver },
    { label: "Amount", num: true, cell: p => naira(p.amount) },
    { label: "Status", cell: p => statusBadge(p.status) },
    { label: "Fraud", cell: p => fraudBadge(p.fraudFlag) || "" },
    { label: "Taken from payer's main", num: true, cell: p => Number(p.recoveredFromMain) > 0 ? naira(p.recoveredFromMain) : "" },
    { label: "Paid by the bank", num: true, cell: p => Number(p.bankAbsorbed) > 0 ? naira(p.bankAbsorbed) : "" },
  ], rows, { onRow: p => openPayment(p.paymentId), empty: q || f !== "all" ? "No payment matches." : "No payments yet. They appear when a phone syncs." });
}

function renderAccounts(accounts) {
  const f = state.filters.acc, q = $("accSearch").value.trim().toLowerCase();
  let rows = accounts;
  if (f === "review") rows = rows.filter(a => a.underReview);
  else if (f === "held") rows = rows.filter(a => Number(a.held) > 0);
  else if (f === "SUSPENDED") rows = rows.filter(a => a.status === "SUSPENDED");
  if (q) rows = rows.filter(a => (a.displayName + " " + a.email).toLowerCase().includes(q));
  table("accountsTable", [
    { label: "Customer", cell: a => two(a.displayName, a.email) },
    { label: "Main balance", num: true, cell: a => el("span", { class: Number(a.balance) < 0 ? "amount-neg" : null }, naira(a.balance)) },
    { label: "Held", num: true, cell: a => Number(a.held) > 0 ? naira(a.held) : "" },
    { label: "Status", cell: a => [statusBadge(a.status), " ", a.underReview ? badge("Under review", "warn") : null] },
    { label: "Last sync", cell: a => ago(a.lastSyncAt) },
    { label: "Joined", cell: a => when(a.createdAt) },
  ], rows, { onRow: a => openAccount(a.id), empty: q || f !== "all" ? "No account matches." : "No customers yet." });
}

function renderDevices(devices) {
  const f = state.filters.dev;
  const rows = f === "all" ? devices : devices.filter(d => d.status === f);
  table("devicesTable", [
    { label: "Owner", cell: d => two(d.displayName, d.label || "Unnamed phone") },
    { label: "Hardware", cell: d => levelBadge(d.hardwareLevel) },
    { label: "Offline wallet", num: true, cell: d => naira(d.offlineReserved) },
    { label: "Certificate expires", cell: d => when(d.certificateExpiresAt) || "None" },
    { label: "Status", cell: d => two(statusBadge(d.status), d.frozenReason) },
    { label: "", cell: d => deviceAction(d) },
  ], rows, { onRow: d => openAccount(d.userId), empty: f !== "all" ? "No phone matches." : "No phones yet." });
}

function deviceAction(d) {
  if (d.status === "ACTIVE") return el("button", { type: "button", class: "btn btn-quiet btn-small", onclick: () => askFreeze(d) }, "Freeze");
  if (d.status === "FROZEN") return el("button", { type: "button", class: "btn btn-quiet btn-small",
    onclick: e => act(e.currentTarget, `/admin/devices/${d.deviceId}/unfreeze`, null, "Phone unfrozen") }, "Unfreeze");
  return "";
}

function renderEvents(events) {
  const filter = $("eventFilter").value;
  const rows = filter ? events.filter(e => e.type === filter) : events;
  table("eventsTable", [
    { label: "When", cell: e => when(e.createdAt) },
    { label: "Check", cell: e => eventBadge(e.type) },
    { label: "Detail", wrap: true, cell: e => e.detail || "" },
    { label: "Payment", cell: e => el("span", { class: "mono" }, short(e.paymentId)) },
    { label: "Payer phone", cell: e => el("span", { class: "mono" }, e.payerDeviceId || "") },
  ], rows, { empty: filter ? "Nothing recorded for this check." : "Nothing stopped yet." });
}

function renderLedger(rec) {
  const ok = rec.balanced;
  $("ledgerCard").replaceChildren(
    el("div", { class: "ledger-status" },
      el("div", { class: "ledger-icon " + (ok ? "ok" : "problem") }, ok ? ICON_OK() : ICON_BAD()),
      el("div", {},
        el("h2", {}, ok ? "The books balance." : "The books don't balance."),
        el("p", { class: "muted" }, `${count(rec.entries)} ledger entries checked at ${clock(rec.checkedAt)}. `
          + (ok ? "Every balance matches its ledger entries." : "Each problem below needs investigating before money moves again.")))),
    el("ul", { class: "ledger-checks" },
      ok ? [
        el("li", {}, "Every money movement's entries add up to zero"),
        el("li", {}, "The whole ledger adds up to zero"),
        el("li", {}, "Every customer's main and held balance matches its entries"),
        el("li", {}, "Every phone's offline wallet matches its entries"),
        el("li", {}, "The hold pool matches the payments on hold"),
      ] : rec.problems.map(p => el("li", { class: "problem" }, p))),
    el("div", { class: "ledger-actions" },
      el("button", { type: "button", class: "btn btn-quiet", onclick: () => refresh() }, "Check again"),
      el("span", { class: "muted small" }, "Checked automatically every few seconds while this page is open.")));
}

function renderAudit(log) {
  const NAMES = { SUSPEND_ACCOUNT: "Suspended account", REACTIVATE_ACCOUNT: "Reactivated account", CLEAR_REVIEW: "Cleared review",
    FREEZE_DEVICE: "Froze phone", FREEZE_DEVICE_STOLEN: "Froze phone (reported stolen)", UNFREEZE_DEVICE: "Unfroze phone" };
  table("auditTable", [
    { label: "When", cell: a => when(a.createdAt) },
    { label: "Action", cell: a => NAMES[a.action] || a.action },
    { label: "On", cell: a => two(a.targetType === "ACCOUNT" ? "Account" : "Phone", el("span", { class: "mono" }, a.targetId)) },
    { label: "Detail", wrap: true, cell: a => a.detail || "" },
    { label: "From", cell: a => two(a.ipAddress || "", (a.userAgent || "").slice(0, 40)) },
  ], log, { empty: "No changes made from this console yet." });
}

// ---------- drawer ----------

function facts(pairs) {
  return el("dl", { class: "facts" }, pairs.filter(Boolean).flatMap(([k, v]) => [el("dt", {}, k), el("dd", {}, v)]));
}

function section(title, content) {
  return el("section", {}, el("h3", {}, title), content);
}

function openDrawer(title, sub, ...content) {
  $("drawerTitle").textContent = title;
  $("drawerSub").textContent = sub || "";
  $("drawerBody").replaceChildren(...content.filter(Boolean));
  if (!$("drawer").open) $("drawer").showModal();
}

function miniTable(columns, rows, empty, onRow) {
  const box = el("div", { class: "card flush" });
  table(box, columns, rows, { empty, onRow });
  return box;
}

async function openAccount(id) {
  try {
    const { account: a, devices, payments, securityEvents, statement } = await api("/admin/accounts/" + encodeURIComponent(id));
    const suspended = a.status === "SUSPENDED";
    openDrawer(a.displayName, a.email,
      el("dl", { class: "mini-kpis" },
        el("div", {}, el("dt", {}, "Main balance"), el("dd", { class: Number(a.balance) < 0 ? "amount-neg" : null }, naira(a.balance))),
        el("div", {}, el("dt", {}, "Held for review"), el("dd", {}, naira(a.held))),
        el("div", {}, el("dt", {}, "Last sync"), el("dd", {}, ago(a.lastSyncAt)))),
      a.underReview ? el("p", { class: "notice warn" }, `Under review: ${a.reviewReason || "flagged by settlement"}. Held money stays held until the review is cleared.`) : null,
      el("div", { class: "actions" },
        el("button", { type: "button", class: "btn " + (suspended ? "btn-primary" : "btn-danger"),
          onclick: async e => { if (await act(e.currentTarget, `/admin/accounts/${a.id}/${suspended ? "reactivate" : "suspend"}`, null,
            suspended ? "Account reactivated" : "Account suspended")) openAccount(id); } }, suspended ? "Reactivate account" : "Suspend account"),
        a.underReview ? el("button", { type: "button", class: "btn btn-quiet",
          onclick: async e => { if (await act(e.currentTarget, `/admin/accounts/${a.id}/clear-review`, null, "Review cleared")) openAccount(id); } }, "Clear review") : null),
      section("Phones", miniTable([
        { label: "Phone", cell: d => two(d.label || "Unnamed phone", when(d.createdAt)) },
        { label: "Hardware", cell: d => levelBadge(d.hardwareLevel) },
        { label: "Offline wallet", num: true, cell: d => naira(d.offlineReserved) },
        { label: "Status", cell: d => statusBadge(d.status) },
        { label: "", cell: d => deviceAction(d) },
      ], devices, "No phone registered.")),
      section("Statement", miniTable([
        { label: "When", cell: s => when(s.createdAt) },
        { label: "What", cell: s => two(LEDGER_TYPE[s.type] || s.type, ACCOUNT_NAME[s.account] || s.account) },
        { label: "Amount", num: true, cell: s => el("span", { class: Number(s.amount) < 0 ? "amount-neg" : null }, naira(s.amount)) },
        { label: "Balance after", num: true, cell: s => s.balanceAfter == null ? "" : naira(s.balanceAfter) },
      ], statement, "No money has moved yet.")),
      section("Payments", miniTable([
        { label: "When", cell: p => when(p.settledAt || p.signedAt) },
        { label: "", cell: p => p.payer === a.displayName ? "Paid " + p.receiver : "From " + p.payer },
        { label: "Amount", num: true, cell: p => naira(p.amount) },
        { label: "", cell: p => fraudBadge(p.fraudFlag) || statusBadge(p.status) },
      ], payments, "No payments yet.", p => openPayment(p.paymentId))),
      section("Security events", miniTable([
        { label: "When", cell: e => when(e.createdAt) },
        { label: "Check", cell: e => eventBadge(e.type) },
        { label: "Detail", wrap: true, cell: e => e.detail || "" },
      ], securityEvents, "Nothing suspicious.")));
  } catch (err) { handle(err); }
}

const LEDGER_TYPE = { SIGNUP_BONUS: "Welcome money", WALLET_LOAD: "Loaded offline wallet", WALLET_UNLOAD: "Unloaded offline wallet",
  OFFLINE_PAYMENT: "Offline payment", HELD_CREDIT_RELEASE: "Held money released", PAYMENT_ON_HOLD: "Payment put on hold",
  HOLD_CLAIMED: "Held payment claimed", HOLD_RELEASED: "Unclaimed payment returned", STOLEN_DEVICE_REFUND: "Stolen-phone refund" };
const ACCOUNT_NAME = { USER_MAIN: "Main balance", USER_HELD: "Held balance", DEVICE_RESERVE: "Offline wallet", PAYMENT_HOLD: "Payment hold" };

async function openPayment(paymentId) {
  try {
    const p = await api("/admin/payments/" + encodeURIComponent(paymentId));
    openDrawer(`${naira(p.amount)} from ${p.payer}`, `to ${p.receiver}`,
      el("div", { class: "actions" }, statusBadge(p.status), fraudBadge(p.fraudFlag)),
      Number(p.bankAbsorbed) > 0 ? el("p", { class: "notice bad" }, `The payer's phone was reported stolen; the bank paid ${naira(p.bankAbsorbed)}.`) : null,
      facts([
        ["Payer", p.payer], ["Receiver", p.receiver], ["Amount", naira(p.amount)],
        Number(p.recoveredFromMain) > 0 && ["Taken from payer's main balance", naira(p.recoveredFromMain)],
        p.creditHeldUntil && ["Receiver's credit held until", when(p.creditHeldUntil)],
        ["Signed (payer's clock)", when(p.signedAt)],
        p.settledAt && ["Settled (bank's clock)", when(p.settledAt)],
        p.releasedAt && ["Returned to payer", when(p.releasedAt)],
        ["Counter", p.counter], ["Nonce", el("span", { class: "mono" }, p.nonce)],
        ["Certificate serial", el("span", { class: "mono" }, p.certificateSerial)],
        ["Payer phone", el("span", { class: "mono" }, p.payerDeviceId)],
        ["Receiver phone", el("span", { class: "mono" }, p.receiverDeviceId)],
        ["Uploaded by", p.submittedByUserId === p.payerUserId ? "The payer" : p.submittedByUserId === p.receiverUserId ? "The receiver" : p.submittedByUserId],
        ["Payment ID", el("span", { class: "mono" }, p.paymentId)],
      ]),
      el("div", { class: "actions" },
        el("button", { type: "button", class: "btn btn-quiet", onclick: () => openAccount(p.payerUserId) }, "Open payer"),
        el("button", { type: "button", class: "btn btn-quiet", onclick: () => openAccount(p.receiverUserId) }, "Open receiver")),
      section("Signed token, as scanned", el("p", { class: "raw" }, p.rawToken || "")));
  } catch (err) { handle(err); }
}

// ---------- freeze dialog ----------

let freezing = null;
function askFreeze(device) {
  freezing = device;
  $("freezeWho").textContent = `${device.displayName}'s ${device.label || "phone"}, holding ${naira(device.offlineReserved)} offline.`;
  $("freezeReason").value = "";
  $("freezeStolen").checked = false;
  $("freezeDialog").showModal();
}

$("freezeForm").addEventListener("submit", async e => {
  e.preventDefault();
  const button = $("freezeForm").querySelector("[type=submit]");
  const ok = await act(button, `/admin/devices/${freezing.deviceId}/freeze`,
    { reason: $("freezeReason").value, reportedStolen: $("freezeStolen").checked }, "Phone frozen and its certificates revoked");
  if (ok) {
    $("freezeDialog").close();
    if ($("drawer").open) openAccount(freezing.userId);
  }
});

document.querySelectorAll("dialog [data-close]").forEach(b => b.addEventListener("click", () => b.closest("dialog").close()));
document.querySelectorAll("dialog").forEach(d => d.addEventListener("click", e => { if (e.target === d) d.close(); }));

// ---------- loading and refreshing ----------

const LOADERS = {
  overview: async () => {
    const [stats, payments, events, accounts] = await Promise.all([
      api("/admin/stats"), api("/admin/payments"), api("/admin/security-events"), api("/admin/accounts")]);
    state.cache.payments = payments;
    renderOverview({ stats, payments, events, accounts });
  },
  payments: async () => renderPayments(state.cache.payments = await api("/admin/payments")),
  accounts: async () => renderAccounts(state.cache.accounts = await api("/admin/accounts")),
  devices: async () => renderDevices(state.cache.devices = await api("/admin/devices")),
  security: async () => renderEvents(state.cache.events = await api("/admin/security-events")),
  ledger: async () => { /* rendered from the shared reconciliation call below */ },
  audit: async () => renderAudit(await api("/admin/audit-log")),
};

let refreshing = false;
async function refresh() {
  if (!state.key || refreshing) return;
  refreshing = true;
  try {
    const [stats, rec] = await Promise.all([api("/admin/stats"), api("/admin/reconciliation"), LOADERS[state.view]()]);
    renderBooksChip(rec);
    renderNavCounts(stats);
    if (state.view === "ledger") renderLedger(rec);
    setLive("Live, updated " + clock(new Date()), "on");
  } catch (err) {
    if (err instanceof Unauthorized) return lock(err.message);
    setLive("Can't reach the server", "off");
  } finally {
    refreshing = false;
  }
}

function setLive(text, kind) {
  $("liveStatus").textContent = text;
  $("liveStatus").className = "live " + kind;
}

function show(view) {
  if (!LOADERS[view]) view = "overview";
  state.view = view;
  $("pageTitle").textContent = VIEWS[view][0];
  $("pageSub").textContent = VIEWS[view][1];
  document.title = "Owo Bank Operations: " + VIEWS[view][0];
  document.querySelectorAll("[data-panel]").forEach(p => { p.hidden = p.dataset.panel !== view; });
  document.querySelectorAll(".sidebar nav a").forEach(a => {
    if (a.dataset.view === view) a.setAttribute("aria-current", "page"); else a.removeAttribute("aria-current");
  });
  hideTip();
  refresh();
}

window.addEventListener("hashchange", () => { show(location.hash.slice(1)); $("main").focus({ preventScroll: true }); });

// filters: redraw from the cache at once, without waiting for the next refresh
document.querySelectorAll("[data-pay]").forEach(b => b.addEventListener("click", () => { setFilter("pay", b.dataset.pay); state.cache.payments && renderPayments(state.cache.payments); }));
document.querySelectorAll("[data-acc]").forEach(b => b.addEventListener("click", () => { setFilter("acc", b.dataset.acc); state.cache.accounts && renderAccounts(state.cache.accounts); }));
document.querySelectorAll("[data-dev]").forEach(b => b.addEventListener("click", () => { setFilter("dev", b.dataset.dev); state.cache.devices && renderDevices(state.cache.devices); }));
document.querySelectorAll("[data-range]").forEach(b => b.addEventListener("click", () => {
  state.range = b.dataset.range;
  document.querySelectorAll("[data-range]").forEach(x => x.setAttribute("aria-pressed", String(x === b)));
  if (state.cache.payments) volumeChart(state.cache.payments);
}));
$("paySearch").addEventListener("input", () => state.cache.payments && renderPayments(state.cache.payments));
$("accSearch").addEventListener("input", () => state.cache.accounts && renderAccounts(state.cache.accounts));
$("eventFilter").addEventListener("change", () => state.cache.events && renderEvents(state.cache.events));
CHECKS.forEach(([type, name]) => $("eventFilter").append(el("option", { value: type }, name)));

// ---------- sign in / out ----------

function lock(message) {
  state.key = "";
  store("owoAdminKey", null);
  document.querySelectorAll("dialog[open]").forEach(d => d.close());
  $("app").hidden = true;
  $("login").hidden = false;
  $("loginError").textContent = message || "";
  $("keyInput").value = "";
  $("keyInput").focus();
}

async function unlock(key) {
  state.key = key;
  await api("/admin/stats"); // throws Unauthorized for a wrong key
  store("owoAdminKey", key);
  $("login").hidden = true;
  $("app").hidden = false;
  show(location.hash.slice(1) || "overview");
}

$("loginForm").addEventListener("submit", async e => {
  e.preventDefault();
  const button = $("loginForm").querySelector("button");
  button.disabled = true;
  $("loginError").textContent = "";
  try {
    await unlock($("keyInput").value.trim());
  } catch (err) {
    state.key = "";
    $("loginError").textContent = err instanceof Unauthorized ? err.message : "Can't reach the server. Check that it is running.";
  } finally {
    button.disabled = false;
  }
});

$("lockBtn").addEventListener("click", () => lock());

setInterval(() => {
  // don't redraw underneath an open dialog, or while the tab is hidden
  if (document.hidden || document.querySelector("dialog[open]")) return;
  refresh();
}, REFRESH_MS);

const saved = recall("owoAdminKey");
if (saved) unlock(saved).catch(err => lock(err instanceof Unauthorized ? err.message : ""));
else lock();
