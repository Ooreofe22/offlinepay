// Owo bank console. Plain JavaScript, no build step: Spring Boot serves this file as it is.
// Every value from the server is written with textContent, never innerHTML, so account
// names and token details can't inject markup into the page.
"use strict";

const REFRESH_MS = 3000;

// Settlement checks in the order SettlementService runs them, with names a person understands.
const CHECKS = [
  ["MALFORMED_TOKEN", "Unreadable token"],
  ["FORGED_CERTIFICATE", "Certificate not issued by the bank"],
  ["CERTIFICATE_DEVICE_MISMATCH", "Certificate for another device"],
  ["TAMPERED_TOKEN", "Payment edited after signing"],
  ["UNKNOWN_DEVICE", "Unknown device"],
  ["KEY_MISMATCH", "Key doesn't match the device"],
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

const state = {
  key: "",
  view: "overview",
  paymentFilter: "all",
  seenPayments: new Set(),
  seenEvents: new Set(),
  cache: {},
};

// ---------- small helpers ----------

const $ = id => document.getElementById(id);

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === "class") node.className = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v === true ? "" : v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return node;
}

const nairaFmt = new Intl.NumberFormat("en-NG", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const naira = n => "₦" + nairaFmt.format(Number(n || 0));
const clock = t => t ? new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false }) : "";
const when = t => t ? new Date(t).toLocaleString([], { dateStyle: "medium", timeStyle: "short" }) : "";
const short = s => s ? s.slice(0, 10) + "…" : "";
const plural = (n, one, many) => n + " " + (n === 1 ? one : many);

function pill(text, kind) { return el("span", { class: "pill " + kind }, text); }
function statusPill(s) {
  return pill(s === "ACTIVE" ? "Active" : s === "FROZEN" ? "Frozen" : s === "SUSPENDED" ? "Suspended" : "Replaced",
    s === "ACTIVE" ? "ok" : s === "REVOKED" ? "neutral" : "bad");
}
function flagPill(flag) {
  return flag === "NONE" ? pill("Clean", "ok") : pill(flag === "DOUBLE_SPEND" ? "Double-spend" : "Overspend", "bad");
}
function eventPill(type) { return pill(CHECK_NAME[type] || type, isFraud(type) ? "bad" : "warn"); }

let toastTimer;
function toast(message, isError) {
  const t = $("toast");
  t.textContent = message;
  t.className = "toast show" + (isError ? " error" : "");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.className = "toast"; }, 3200);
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
    if (err instanceof Unauthorized) return lock(err.message);
    toast(err.message, true);
    return false;
  } finally {
    button.disabled = false;
  }
}

// ---------- tables ----------

function table(target, columns, rows, { onRow, empty } = {}) {
  const box = $(target);
  if (!rows.length) {
    box.replaceChildren(el("p", { class: "empty", style: "padding: 1rem" }, empty || "Nothing here yet."));
    return;
  }
  const head = el("tr", {}, columns.map(c => el("th", { class: c.num ? "num" : null, scope: "col" }, c.label)));
  const body = rows.map(row => {
    const tr = el("tr", onRow ? { class: "clickable", tabindex: "0" } : {},
      columns.map(c => el("td", { class: [c.num && "num", c.wrap && "wrap", c.mono && "mono"].filter(Boolean).join(" ") || null }, c.cell(row))));
    if (onRow) {
      tr.addEventListener("click", e => { if (!e.target.closest("button")) onRow(row); });
      tr.addEventListener("keydown", e => { if (e.key === "Enter") onRow(row); });
    }
    return tr;
  });
  box.replaceChildren(el("table", {}, el("thead", {}, head), el("tbody", {}, body)));
}

// ---------- views ----------

function renderOverview({ stats, payments, events }) {
  const rejected = CHECKS.filter(([t]) => !isFraud(t)).reduce((n, [t]) => n + (stats.securityEventsByType[t] || 0), 0);
  const frauds = stats.doubleSpends + stats.overspends;

  const fraudLine = frauds === 0
    ? el("span", {}, "No double-spends or overspends caught yet.")
    : el("span", {}, el("b", { class: "bad" }, plural(stats.doubleSpends, "double-spend", "double-spends")), " and ",
        el("b", { class: "bad" }, plural(stats.overspends, "overspend", "overspends")),
        " caught after sync. Receivers were paid, ", plural(stats.frozenDevices, "device is", "devices are"), " frozen.");

  $("statement").replaceChildren(
    el("span", {}, el("b", { class: "ok" }, naira(stats.settledVolume)), " settled across ",
      el("b", {}, plural(stats.settledPayments, "offline payment", "offline payments")), "."),
    el("span", {}, el("b", { class: rejected ? "warn" : null }, plural(rejected, "bad token", "bad tokens")),
      " rejected at settlement, with no money moved."),
    fraudLine);

  feed("feedPayments", payments.slice(0, 8), state.seenPayments, p => p.paymentId,
    p => [el("time", {}, clock(p.settledAt)), el("span", { class: "what" }, p.payer + " paid " + p.receiver),
      el("span", { class: "amt" }, p.fraudFlag === "NONE" ? naira(p.amount) : flagPill(p.fraudFlag))],
    "No payments yet. They appear here when a phone syncs.");

  feed("feedEvents", events.slice(0, 8), state.seenEvents, e => e.id,
    e => [el("time", {}, clock(e.createdAt)), el("span", { class: "what" }, e.detail || ""), eventPill(e.type)],
    "Nothing suspicious yet. Rejected tokens appear here.");

  const max = Math.max(1, ...CHECKS.map(([t]) => stats.securityEventsByType[t] || 0));
  $("checkBars").replaceChildren(...CHECKS.map(([type, name]) => {
    const n = stats.securityEventsByType[type] || 0;
    return el("div", { class: "bar" + (isFraud(type) ? " fraud" : "") + (n === 0 ? " zero" : "") },
      el("span", {}, name),
      el("span", { class: "bar-track", "aria-hidden": "true" }, el("span", { class: "bar-fill", style: `display:block;width:${(n / max) * 100}%` })),
      el("span", { class: "bar-count" }, n));
  }));
}

/** A short live list; rows that weren't there on the previous refresh flash once. */
function feed(target, items, seen, idOf, cells, empty) {
  const list = $(target);
  if (!items.length) { list.replaceChildren(el("li", { class: "empty" }, empty)); return; }
  const firstRender = seen.size === 0;
  list.replaceChildren(...items.map(item => {
    const id = idOf(item);
    const li = el("li", { class: !firstRender && !seen.has(id) ? "new" : null }, cells(item));
    seen.add(id);
    return li;
  }));
}

function renderAccounts(accounts) {
  const q = $("accountSearch").value.trim().toLowerCase();
  const rows = q ? accounts.filter(a => (a.displayName + " " + a.email).toLowerCase().includes(q)) : accounts;
  table("accountsTable", [
    { label: "Name", cell: a => a.displayName },
    { label: "Email", cell: a => a.email },
    { label: "Main balance", num: true, cell: a => naira(a.balance) },
    { label: "Status", cell: a => statusPill(a.status) },
    { label: "Joined", cell: a => when(a.createdAt) },
  ], rows, { onRow: a => openAccount(a.id), empty: q ? "No account matches that search." : "No accounts yet. They appear when someone signs up in the app." });
}

function renderDevices(devices) {
  table("devicesTable", [
    { label: "Owner", cell: d => d.displayName },
    { label: "Phone", cell: d => d.label || "Unnamed" },
    { label: "Offline wallet", num: true, cell: d => naira(d.offlineReserved) },
    { label: "Last counter", num: true, cell: d => d.highestCounterSeen < 0 ? "None" : d.highestCounterSeen },
    { label: "Certificate expires", cell: d => when(d.certificateExpiresAt) || "No certificate" },
    { label: "Status", cell: d => statusPill(d.status) },
    { label: "Why frozen", wrap: true, cell: d => d.frozenReason || "" },
    { label: "", cell: d => deviceAction(d) },
  ], devices, { onRow: d => openAccount(d.userId), empty: "No devices yet. A phone appears here once it registers its key." });
}

function deviceAction(d) {
  if (d.status === "ACTIVE") {
    return el("button", { type: "button", class: "btn small", onclick: () => askFreeze(d) }, "Freeze");
  }
  if (d.status === "FROZEN") {
    return el("button", { type: "button", class: "btn small",
      onclick: e => act(e.currentTarget, `/admin/devices/${d.deviceId}/unfreeze`, null, "Device unfrozen") }, "Unfreeze");
  }
  return "";
}

function renderPayments(payments) {
  const rows = state.paymentFilter === "flagged" ? payments.filter(p => p.fraudFlag !== "NONE") : payments;
  table("paymentsTable", [
    { label: "Settled", cell: p => when(p.settledAt) },
    { label: "From", cell: p => p.payer },
    { label: "To", cell: p => p.receiver },
    { label: "Amount", num: true, cell: p => naira(p.amount) },
    { label: "Counter", num: true, cell: p => p.counter },
    { label: "Result", cell: p => flagPill(p.fraudFlag) },
    { label: "Taken from main balance", num: true, cell: p => Number(p.recoveredFromMain) > 0 ? naira(p.recoveredFromMain) : "" },
  ], rows, { onRow: p => openPayment(p.paymentId),
    empty: state.paymentFilter === "flagged" ? "No fraud caught yet." : "No payments yet. They appear when a phone syncs." });
}

function renderEvents(events) {
  const filter = $("eventFilter").value;
  const rows = filter ? events.filter(e => e.type === filter) : events;
  table("eventsTable", [
    { label: "Time", cell: e => when(e.createdAt) },
    { label: "Check", cell: e => eventPill(e.type) },
    { label: "Detail", wrap: true, cell: e => e.detail || "" },
    { label: "Payment", mono: true, cell: e => short(e.paymentId) },
    { label: "Payer device", mono: true, cell: e => e.payerDeviceId || "" },
  ], rows, { empty: filter ? "Nothing recorded for this check." : "Nothing recorded yet." });
}

// ---------- detail drawer ----------

function facts(pairs) {
  return el("dl", { class: "facts" }, pairs.filter(Boolean).flatMap(([k, v]) => [el("dt", {}, k), el("dd", {}, v)]));
}

function openDrawer(title, ...content) {
  $("drawerTitle").textContent = title;
  $("drawerBody").replaceChildren(...content);
  if (!$("drawer").open) $("drawer").showModal();
}

async function openAccount(id) {
  try {
    const { account: a, devices, payments, securityEvents } = await api("/admin/accounts/" + encodeURIComponent(id));
    const suspended = a.status === "SUSPENDED";
    const toggle = el("button", { type: "button", class: "btn " + (suspended ? "primary" : "danger"),
      onclick: async e => { if (await act(e.currentTarget, `/admin/accounts/${a.id}/${suspended ? "reactivate" : "suspend"}`, null,
          suspended ? "Account reactivated" : "Account suspended")) openAccount(id); } },
      suspended ? "Reactivate account" : "Suspend account");

    openDrawer(a.displayName,
      facts([["Email", a.email], ["Status", statusPill(a.status)], ["Main balance", naira(a.balance)],
        ["Joined", when(a.createdAt)], ["Account ID", el("span", { class: "mono" }, a.id)]]),
      el("p", { class: "muted" }, suspended ? "A suspended account can't load its offline wallet or register a phone."
        : "Suspending stops new offline loads and phone registrations. Payments already signed still settle."),
      el("div", { class: "actions" }, toggle),
      el("h3", {}, "Phones"),
      devices.length ? el("div", { class: "table-wrap" }, el("table", {}, el("tbody", {}, devices.map(d =>
        el("tr", {}, el("td", {}, d.label || "Unnamed"), el("td", { class: "num" }, naira(d.offlineReserved)),
          el("td", {}, statusPill(d.status)), el("td", {}, deviceAction(d))))))) : el("p", { class: "empty" }, "No phone registered."),
      el("h3", {}, "Payments"),
      payments.length ? el("div", { class: "table-wrap" }, el("table", {}, el("tbody", {}, payments.map(p =>
        el("tr", { class: "clickable", onclick: () => openPayment(p.paymentId) },
          el("td", {}, p.payer === a.displayName ? "Paid " + p.receiver : "From " + p.payer),
          el("td", { class: "num" }, naira(p.amount)), el("td", {}, flagPill(p.fraudFlag)), el("td", {}, when(p.settledAt))))))) : el("p", { class: "empty" }, "No payments yet."),
      el("h3", {}, "Security events"),
      securityEvents.length ? el("div", { class: "table-wrap" }, el("table", {}, el("tbody", {}, securityEvents.map(e =>
        el("tr", {}, el("td", {}, eventPill(e.type)), el("td", { class: "wrap" }, e.detail || ""), el("td", {}, when(e.createdAt))))))) : el("p", { class: "empty" }, "Nothing suspicious."));
  } catch (err) {
    if (err instanceof Unauthorized) return lock(err.message);
    toast(err.message, true);
  }
}

async function openPayment(paymentId) {
  try {
    const p = await api("/admin/payments/" + encodeURIComponent(paymentId));
    openDrawer(naira(p.amount) + " from " + p.payer,
      facts([
        ["Result", flagPill(p.fraudFlag)],
        ["Payer", p.payer], ["Receiver", p.receiver], ["Amount", naira(p.amount)],
        Number(p.recoveredFromMain) > 0 && ["Taken from payer's main balance", naira(p.recoveredFromMain)],
        ["Signed (payer's clock)", when(p.signedAt)], ["Settled (bank's clock)", when(p.settledAt)],
        ["Counter", p.counter], ["Nonce", el("span", { class: "mono" }, p.nonce)],
        ["Certificate serial", el("span", { class: "mono" }, p.certificateSerial)],
        ["Payer device", el("span", { class: "mono" }, p.payerDeviceId)],
        ["Receiver device", el("span", { class: "mono" }, p.receiverDeviceId)],
        ["Sent in by", p.submittedByUserId === p.payerUserId ? "The payer" : p.submittedByUserId === p.receiverUserId ? "The receiver" : p.submittedByUserId],
        ["Payment ID", el("span", { class: "mono" }, p.paymentId)],
      ]),
      el("div", { class: "actions" },
        el("button", { type: "button", class: "btn", onclick: () => openAccount(p.payerUserId) }, "Open payer"),
        el("button", { type: "button", class: "btn", onclick: () => openAccount(p.receiverUserId) }, "Open receiver")),
      el("h3", {}, "Signed token, as scanned"),
      el("p", { class: "raw" }, p.rawToken || ""));
  } catch (err) {
    if (err instanceof Unauthorized) return lock(err.message);
    toast(err.message, true);
  }
}

// ---------- freeze dialog ----------

let freezing = null;
function askFreeze(device) {
  freezing = device;
  $("freezeWho").textContent = `${device.displayName}'s ${device.label || "phone"}, holding ${naira(device.offlineReserved)} offline.`;
  $("freezeReason").value = "";
  $("freezeDialog").showModal();
}

$("freezeForm").addEventListener("submit", async e => {
  e.preventDefault();
  const button = e.submitter || $("freezeForm").querySelector("[type=submit]");
  const ok = await act(button, `/admin/devices/${freezing.deviceId}/freeze`, { reason: $("freezeReason").value }, "Device frozen");
  if (ok) {
    $("freezeDialog").close();
    if ($("drawer").open) openAccount(freezing.userId);
  }
});

document.querySelectorAll("dialog [data-close]").forEach(b => b.addEventListener("click", () => b.closest("dialog").close()));
// Click on the dimmed backdrop closes a dialog
document.querySelectorAll("dialog").forEach(d => d.addEventListener("click", e => { if (e.target === d) d.close(); }));

// ---------- loading and refreshing ----------

const LOADERS = {
  overview: async () => {
    const [stats, payments, events] = await Promise.all([api("/admin/stats"), api("/admin/payments"), api("/admin/security-events")]);
    renderOverview({ stats, payments, events });
  },
  accounts: async () => renderAccounts(state.cache.accounts = await api("/admin/accounts")),
  devices: async () => renderDevices(await api("/admin/devices")),
  payments: async () => renderPayments(state.cache.payments = await api("/admin/payments")),
  security: async () => renderEvents(state.cache.events = await api("/admin/security-events")),
};

let refreshing = false;
async function refresh() {
  if (!state.key || refreshing) return;
  refreshing = true;
  try {
    await LOADERS[state.view]();
    setLive("Live, updated " + clock(new Date()), "on");
  } catch (err) {
    if (err instanceof Unauthorized) return lock(err.message);
    setLive("Can't reach the server", "off");
  } finally {
    refreshing = false;
  }
}

function setLive(text, kind) {
  const live = $("liveStatus");
  live.textContent = text;
  live.className = "live " + kind;
}

function show(view) {
  if (!LOADERS[view]) view = "overview";
  state.view = view;
  document.querySelectorAll("[data-panel]").forEach(p => { p.hidden = p.dataset.panel !== view; });
  document.querySelectorAll(".rail a").forEach(a => a.toggleAttribute("aria-current", a.dataset.view === view));
  document.querySelectorAll(".rail a[aria-current]").forEach(a => a.setAttribute("aria-current", "page"));
  refresh();
}

window.addEventListener("hashchange", () => { show(location.hash.slice(1)); $("main").focus(); });

// Re-filter from the cache while typing, without waiting for the next refresh
$("accountSearch").addEventListener("input", () => state.cache.accounts && renderAccounts(state.cache.accounts));
$("eventFilter").addEventListener("change", () => state.cache.events && renderEvents(state.cache.events));
CHECKS.forEach(([type, name]) => $("eventFilter").append(el("option", { value: type }, name)));
document.querySelectorAll("[data-filter]").forEach(b => b.addEventListener("click", () => {
  state.paymentFilter = b.dataset.filter;
  document.querySelectorAll("[data-filter]").forEach(x => x.setAttribute("aria-pressed", String(x === b)));
  if (state.cache.payments) renderPayments(state.cache.payments);
}));

// ---------- sign in / lock ----------

function lock(message) {
  state.key = "";
  store("owoAdminKey", null);
  state.seenPayments.clear();
  state.seenEvents.clear();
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
  // Don't redraw tables underneath an open dialog or while the tab is hidden
  if (document.hidden || document.querySelector("dialog[open]")) return;
  refresh();
}, REFRESH_MS);

const saved = recall("owoAdminKey");
if (saved) unlock(saved).catch(err => lock(err instanceof Unauthorized ? err.message : ""));
else lock();
