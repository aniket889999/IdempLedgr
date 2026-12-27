"use strict";

const app = document.getElementById("app");
const SESSION = "idempledgr.session";
const UNANSWERED = "idempledgr.unanswered-payment";
const LAST = "idempledgr.last-payment";
const TOUR = "idempledgr.guided-demo";
const THEME = "idempledgr.theme";
const SOURCE = "https://github.com/aniket889999/IdempLedgr";
const PEOPLE = {
  customer: { name: "Customer", does: "Send money and track payments", home: "home" },
  operator: { name: "Bank operator", does: "Watch the ledger and upload bank files", home: "overview" },
  reviewer: { name: "Reviewer", does: "Approve or refuse risky refunds", home: "approvals" }
};
const CONTACTS = [
  ["Asha Kirana Store", "asha-kirana@demo"],
  ["Ravi Sharma", "ravi@demo"],
  ["City Electricity", "city-electricity@demo"],
  ["Closed account", "closed-account@demo", "The bank always declines this one"]
];
const LINKS = { ONLINE: "Online", REPLIES_LOST: "Replies lost", OFFLINE: "Offline" };
// Each page has a menu name, a short name for the tab bar, and an icon.
const MENU = {
  home: ["Home", "Home", "M4 11 12 4l8 7v9h-5v-6H9v6H4z"],
  send: ["Send money", "Send", "M21 3 10 14M21 3l-7 18-4-7-7-4z"],
  payments: ["My payments", "Payments", "M5 3h14v18l-3-2-2 2-2-2-2 2-2-2-3 2zM9 8h6M9 12h6"],
  overview: ["Overview", "Overview", "M4 20V11M10 20V4M16 20v-7M21 20H3"],
  files: ["Bank files", "Files", "M6 3h8l4 4v14H6zM14 3v4h4M9 13h6M9 17h4"],
  approvals: ["Approvals", "Approvals", "M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6zM9 12l2 2 4-4"],
  compare: ["Why it matters", "Compare", "M12 4v16M8 20h8M5 7h14M5 7l-3 7h6zM19 7l-3 7h6z"],
  guide: ["Guided demo", "Guide", "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM10 8l6 4-6 4z"]
};
const ICONS = {
  brand: "M5 4h14v16H5zM5 12h14M9 16h6",
  person: "M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4 21c0-4 3.5-6 8-6s8 2 8 6",
  logout: "M14 4H5v16h9M10 12h11M17 8l4 4-4 4",
  theme: "M12 3a9 9 0 1 0 9 9 7 7 0 0 1-9-9z"
};
// The guided demo. Each step is ticked off when it really happens.
const STEPS = [
  { title: "Break the bank", text: "Set the bank connection to Replies lost. The bank still gets payments, but we won’t hear back.",
    link: "REPLIES_LOST", label: "Lose the replies" },
  { title: "Send ₹35 as the customer", text: "Choose Asha Kirana Store, enter 35 and pay. The bank may have paid, so the money is held and not refunded.",
    role: "customer", page: "send", needs: "REPLIES_LOST" },
  { title: "Try to cheat as the operator", text: "Get today’s bank file, select Make a fake file and upload it. The ledger refuses it.",
    role: "operator", page: "files", needs: "REPLIES_LOST" },
  { title: "Upload the real file", text: "Get today’s bank file again and upload it unchanged. The held payment completes while the connection is still broken.",
    role: "operator", page: "files", needs: "REPLIES_LOST" },
  { title: "Check as the customer", text: "Open the payment. It says Paid, and you were charged once.", role: "customer", page: "payment" },
  { title: "Fix the bank", text: "Set the bank connection back to Online.", link: "ONLINE", label: "Set to Online" }
];
const NAV = {
  CUSTOMER: ["home", "send", "payments", "compare", "guide"],
  OPERATOR: ["overview", "files", "compare", "guide"],
  REVIEWER: ["approvals", "overview", "compare", "guide"]
};

let session = JSON.parse(sessionStorage.getItem(SESSION) || "null");
let link = null;
let draft = null;
let tour = JSON.parse(localStorage.getItem(TOUR) || "null");
let suggested = null;
let leavePage = () => {};
const linkWatchers = new Set();

// ---------- helpers ----------

function h(tag, attributes, ...children) {
  const element = document.createElement(tag);
  for (const [name, value] of Object.entries(attributes || {})) {
    if (value === undefined || value === null || value === false) continue;
    if (name.startsWith("on")) element.addEventListener(name.slice(2), value);
    else element.setAttribute(name, value === true ? "" : value);
  }
  element.append(...children.flat().filter(child => child !== null && child !== undefined && child !== false));
  return element;
}

// Replaces the contents and skips parts that do not apply.
function fill(element, ...children) {
  element.replaceChildren(...children.flat().filter(child => child !== null && child !== undefined && child !== false));
}

function icon(path) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  const line = document.createElementNS("http://www.w3.org/2000/svg", "path");
  line.setAttribute("d", path);
  svg.append(line);
  return svg;
}

// Grey shapes that hold the place of the content while it loads.
const bone = (width, kind) => h("i", { class: "bone" + (kind ? " " + kind : ""), style: "width:" + width, "aria-hidden": "true" });
const skeleton = (...shapes) => h("div", { class: "skeleton", role: "status", "aria-label": "Loading" }, shapes.flat());
const repeat = (count, shape) => Array.from({ length: count }, (_, index) => shape(index));
const listSkeleton = rows => skeleton(repeat(rows, index => h("div", { class: "bone-row" }, bone("42px", "round"),
  h("div", {}, bone(["46%", "34%", "40%"][index % 3]), bone("24%", "thin")), h("div", { class: "end" }, bone("64px"), bone("48px", "thin")))));
const storySkeleton = () => skeleton(h("div", { class: "row between" }, bone("120px", "tall"), bone("80px")),
  h("div", { class: "bone-steps" }, repeat(3, () => h("div", {}, bone("28px", "dot"), bone("70%"), bone("50%", "thin")))), bone("62%", "tall"), bone("80%"), bone("72%"));
const taskSkeleton = () => skeleton(bone("34%", "tall"), bone("68%"), bone("170px", "button-size"));
const overviewSkeleton = () => skeleton(h("section", { class: "panel totals" }, repeat(4, () => h("div", {}, bone("60%", "thin"), bone("80%", "tall")))),
  h("section", { class: "panel" }, bone("30%", "tall"), repeat(5, () => h("div", { class: "bone-cells" }, bone("70%"), bone("60%"), bone("50%")))));

const empty = (path, title, text, action) => h("div", { class: "empty" }, icon(path), h("h3", {}, title), h("p", { class: "subtle" }, text), action);

/** Light until the user picks dark. */
function showTheme() {
  document.documentElement.dataset.theme = localStorage.getItem(THEME) || "light";
}
showTheme();

const themeButton = () => h("button", { type: "button", class: "icon-button", "aria-label": "Switch between light and dark", title: "Light or dark", onclick: () => {
  localStorage.setItem(THEME, document.documentElement.dataset.theme === "dark" ? "light" : "dark");
  showTheme();
} }, icon(ICONS.theme));

function money(value) {
  const paise = BigInt(value);
  const absolute = paise < 0n ? -paise : paise;
  return (paise < 0n ? "−" : "") + "₹" + new Intl.NumberFormat("en-IN").format(absolute / 100n) + "." +
    (absolute % 100n).toString().padStart(2, "0");
}

/** Turns "35" or "35.50" into whole paise, or null. Money never passes through floating point. */
function toPaise(value) {
  const match = /^(\d{1,9})(?:\.(\d{1,2}))?$/.exec(value.trim());
  if (!match) return null;
  const paise = BigInt(match[1]) * 100n + BigInt((match[2] || "").padEnd(2, "0"));
  return paise > 0n ? paise : null;
}

function duration(seconds) {
  if (seconds < 60) return seconds + "s";
  if (seconds < 3600) return Math.floor(seconds / 60) + "m " + seconds % 60 + "s";
  return Math.floor(seconds / 3600) + "h " + Math.floor(seconds % 3600 / 60) + "m";
}

const wait = millis => new Promise(resolve => setTimeout(resolve, millis));
const stateName = state => ({ PENDING: "Sending", UNKNOWN: "Held safely", PAID: "Paid", REFUNDED: "Refunded" })[state] || state;
const statePill = state => h("span", { class: "pill " + state.toLowerCase() }, stateName(state));
const contactName = reference => (CONTACTS.find(contact => contact[1] === reference) || [])[0] ||
  ({ "comparison-demo": "Comparison test", "load-test-recipient": "Load test" })[reference] || reference;
/** "Today, 6:54 pm" or "26 Dec, 6:54 pm". Seconds are optional. */
function dateAndTime(value, seconds) {
  const at = new Date(value);
  const today = new Date();
  const day = at.toDateString() === today.toDateString() ? "Today" : at.toLocaleDateString("en-IN",
    { day: "numeric", month: "short", year: at.getFullYear() === today.getFullYear() ? undefined : "numeric" });
  return day + ", " + at.toLocaleTimeString("en-IN", { hour: "numeric", minute: "2-digit", second: seconds ? "2-digit" : undefined });
}

function say(element, text, kind) {
  element.className = "message" + (kind ? " " + kind : "");
  element.textContent = text;
}

/** Calls the ledger. The browser sends the login cookie, which this script cannot read. */
async function api(path, options = {}) {
  const headers = { ...options.headers };
  let body = options.body;
  if (options.json !== undefined) {
    headers["Content-Type"] = "application/json";
    body = JSON.stringify(options.json);
  }
  const response = await fetch(path, { method: options.method || "GET", headers, body });
  const result = await response.json().catch(() => ({}));
  if (response.ok) return { status: response.status, body: result };
  if (response.status === 401 && session) signOut();
  const error = new Error(result.detail || "The ledger did not answer (" + response.status + ")");
  error.status = response.status;
  throw error;
}

/** Runs now and then every 1.5 seconds until the user leaves the page. */
function live(task) {
  let active = true;
  (async () => {
    while (active) {
      try { await task(() => active); } catch (error) { if (!session) return; }
      await wait(1500);
    }
  })();
  return () => { active = false; };
}

function go(page) {
  if (location.hash === "#/" + page) render();
  else location.hash = "#/" + page;
}

function signOut() {
  fetch("/demo/session", { method: "DELETE" }).catch(() => {});
  session = null;
  draft = null;
  sessionStorage.removeItem(SESSION);
  sessionStorage.removeItem(LAST);
  history.replaceState(null, "", "/#/login");
  render();
}

const brand = () => h("div", { class: "brand" }, h("i", {}, icon(ICONS.brand)), "IdempLedgr");

// ---------- landing page ----------

function landingPage() {
  const roleIcon = { customer: ICONS.person, operator: MENU.files[2], reviewer: MENU.approvals[2] };
  const demo = kind => h("button", { type: "button", class: kind, onclick: () => { suggested = "customer"; go("login"); } }, "Open the demo");
  const source = kind => h("a", { class: kind, href: SOURCE, target: "_blank", rel: "noopener" }, "Source code");
  const jump = (id, label) => h("button", { type: "button", onclick: () => document.getElementById(id).scrollIntoView() }, label);
  const card = (state, name, title, text) => h("div", { class: "panel" }, h("span", { class: "pill " + state }, name), h("h3", {}, title), h("p", { class: "subtle" }, text));
  const example = [["Asha Kirana Store", 3500, "UNKNOWN"], ["Ravi Sharma", 25000, "PAID"], ["City Electricity", 84000, "PAID"]];

  app.replaceChildren(h("div", { class: "landing" },
    h("section", { class: "hero" },
      h("header", { class: "top" }, brand(),
        h("nav", { "aria-label": "On this page" }, jump("problem", "The problem"), jump("how", "How it works"), jump("tests", "How it was tested")),
        h("div", { class: "row" }, themeButton(), demo("primary"))),
      h("div", { class: "pitch" }, h("h1", {}, "When the bank goes silent, we don’t guess"),
        h("p", {}, "A payment can succeed even when the bank’s reply is lost. IdempLedgr holds the money until the bank gives a final answer, so nobody pays twice."),
        h("div", { class: "row" }, demo("primary"), source("button"))),
      h("div", { class: "preview", role: "img", "aria-label": "The app showing a payment of ₹35 held safely while the bank is silent" },
        h("div", {}, h("p", { class: "subtle small" }, "Available balance"), h("p", { class: "big" }, money(965450)),
          h("ul", { class: "list" }, example.map(([name, paise, state]) => h("li", { class: "sample" },
            h("span", {}, h("strong", {}, name), h("span", { class: "subtle small money" }, money(paise))), statePill(state))))),
        h("div", {}, h("div", { class: "row between" }, h("p", { class: "big" }, money(3500)), statePill("UNKNOWN")), flow("UNKNOWN"),
          h("p", { class: "headline", style: "margin-top:22px" }, "Your money is safe. We are waiting for the bank’s final answer.")))),

    h("section", { class: "band", id: "problem" }, h("h2", {}, "One lost reply can pay the same money twice"),
      h("p", { class: "subtle" }, "We sent 20 payments of ₹35 through two ledgers and lost every reply. The bank had paid all 20."),
      h("div", { class: "cards two" },
        h("div", { class: "panel" }, h("p", {}, "A simple ledger that refunds on timeout"), h("p", { class: "big bad" }, "₹700 lost"), h("p", { class: "subtle" }, "It refunded 20 payments the bank had already paid.")),
        h("div", { class: "panel" }, h("p", {}, "IdempLedgr"), h("p", { class: "big good" }, "₹0 lost"), h("p", { class: "subtle" }, "It held all 20, then finished each one once."))),
      h("p", { class: "subtle small" }, "The simple ledger was written for this comparison. You can run it yourself in the demo.")),

    h("section", { class: "band", id: "how" }, h("h2", {}, "Only a final answer moves money"),
      h("div", { class: "cards" }, card("paid", "Paid", "The bank says paid", "The receiver has the money. The payment is finished."),
        card("refunded", "Refunded", "The bank says declined", "The money goes back to the sender, once."),
        card("unknown", "Held safely", "The bank says nothing", "Nobody can spend it, and we keep asking. A timeout is never a refund."))),

    h("section", { class: "band", id: "tests" }, h("h2", {}, "How it was tested"),
      h("div", { class: "cards" }, [["Crashes", "The real process is killed in the middle of a payment and started again. The money still adds up."],
        ["Repeated messages", "A TLA+ model checks 10,692 states of the ledger, with repeated messages and customer retries."],
        ["Fake bank files", "Every bank file is signed. Change one row and the ledger refuses the whole file."]].map(([title, text]) =>
        h("div", { class: "panel" }, h("h3", { style: "margin-top:0" }, title), h("p", { class: "subtle" }, text))))),

    h("section", { class: "band" }, h("h2", {}, "Try it yourself"), h("p", { class: "subtle" }, "Choose who you want to be. The login is filled in for you."),
      h("div", { class: "cards" }, Object.entries(PEOPLE).map(([id, person]) => h("button", { type: "button", onclick: () => { suggested = id; go("login"); } },
        icon(roleIcon[id]), h("span", {}, h("strong", {}, person.name), h("span", { class: "subtle" }, person.does)))))),
    h("footer", {}, h("span", {}, "Java, Spring Boot and PostgreSQL"), source())));
}

// ---------- sign in ----------

function loginPage() {
  const username = h("input", { id: "username", autocomplete: "username", required: true });
  const password = h("input", { id: "password", type: "password", autocomplete: "current-password", required: true });
  const message = h("p", { class: "message", role: "alert" });
  const submit = h("button", { class: "primary wide", type: "submit" }, "Log in");
  const choices = Object.entries(PEOPLE).map(([id, person]) => {
    const choice = h("button", { type: "button", "aria-pressed": "false", onclick: () => {
      username.value = id;
      password.value = id + "-demo";
      choices.forEach(other => other.setAttribute("aria-pressed", String(other === choice)));
      say(message, "Password filled in. Select Log in.");
      submit.focus();
    } }, icon({ customer: ICONS.person, operator: MENU.files[2], reviewer: MENU.approvals[2] }[id]),
      h("span", {}, h("strong", {}, person.name), h("span", { class: "subtle small does" }, person.does)));
    return choice;
  });
  const form = h("form", { onsubmit: async event => {
    event.preventDefault();
    submit.disabled = true;
    try {
      const { body } = await api("/demo/session", { method: "POST",
        json: { username: username.value, password: password.value } });
      session = body;
      sessionStorage.setItem(SESSION, JSON.stringify(session));
      go(PEOPLE[session.role.toLowerCase()].home);
    } catch (error) {
      say(message, error.message, "bad");
      submit.disabled = false;
    }
  } },
  h("label", { for: "username" }, "Username"), username,
  h("label", { for: "password" }, "Password"), password,
  message, submit);
  app.replaceChildren(h("main", { class: "login" },
    h("div", { class: "row between" }, h("a", { href: "#/", class: "plain-link", "aria-label": "IdempLedgr, back to the start page" }, brand()), themeButton()),
    h("section", { class: "signin" }, h("h1", {}, "Log in"),
      h("p", { class: "subtle" }, "Choose a user, or type your details."),
      h("div", { class: "people" }, choices), form)));
  if (suggested) choices[Object.keys(PEOPLE).indexOf(suggested)].click();
  suggested = null;
}

// ---------- signed-in shell ----------

function shell(current, page) {
  const nav = h("nav", { class: "tabs", "aria-label": "Main" }, NAV[session.role].map(id => {
    const [full, short, path] = MENU[id];
    return h("a", { href: "#/" + id, "aria-label": full, "aria-current": id === current ? "page" : null, "data-page": id },
      icon(path), h("span", { class: "full" }, full), h("span", { class: "short" }, short));
  }));
  const person = PEOPLE[session.role.toLowerCase()];
  const message = h("span", { class: "small", role: "status" });
  const buttons = Object.entries(LINKS).map(([mode, label]) => h("button", {
    type: "button", class: { REPLIES_LOST: "silent", OFFLINE: "off" }[mode], "data-mode": mode,
    onclick: async () => {
      message.textContent = "";
      try { await setLink(mode); } catch (error) { message.textContent = error.message; }
    }
  }, label));
  const watch = () => buttons.forEach(button =>
    button.setAttribute("aria-pressed", String(button.dataset.mode === link)));
  linkWatchers.clear();
  linkWatchers.add(watch);
  watch();
  app.replaceChildren(h("div", { class: "shell" },
    h("aside", { class: "side" }, brand(), nav,
      h("div", { class: "who" },
        h("div", {}, h("strong", {}, person.name), h("div", { class: "subtle small" }, "Signed in")),
        h("button", { type: "button", onclick: signOut, "aria-label": "Log out", title: "Log out" }, icon(ICONS.logout)))),
    h("div", { class: "controls" }, h("span", { class: "subtle small" }, h("span", { class: "full" }, "Bank connection"), h("span", { class: "short" }, "Bank")),
      h("div", { class: "switch", role: "group", "aria-label": "Bank connection" }, buttons), themeButton(), message),
    h("main", { class: "content" }, h("div", { id: "coach" }), h("div", { class: "page stack" }, page))));
  drawCoach();
}

function showLink(mode) {
  link = mode;
  linkWatchers.forEach(watch => watch());
  if (tour && STEPS[tour.step]?.link === mode) advance(tour.step);
  drawCoach();
}

const setLink = async mode => showLink((await api("/demo/bank-link", { method: "PUT", json: { mode } })).body.mode);

const refreshLink = async () => showLink((await api("/demo/bank-link")).body.mode);

// ---------- guided demo ----------

function saveTour(next) {
  tour = next;
  if (tour) localStorage.setItem(TOUR, JSON.stringify(tour)); else localStorage.removeItem(TOUR);
  drawCoach();
}

/** Ticks off a step, but only if it is the one the user is on. */
function advance(step, details) {
  if (tour && tour.step === step) saveTour({ ...tour, ...details, step: step + 1 });
}

function switchTo(person) {
  signOut();
  suggested = person;
  render();
}

function drawCoach() {
  const holder = document.getElementById("coach");
  if (!holder || !session) return;
  const [page] = location.hash.replace(/^#\//, "").split("/");
  // Draw only when something changed, so a button does not lose keyboard focus.
  const key = JSON.stringify([tour, page, session.role, link]);
  if (holder.dataset.key === key) return;
  holder.dataset.key = key;
  if (!tour || page === "guide") { fill(holder); return; }

  const step = STEPS[tour.step];
  let title, text, action;
  if (!step) {
    title = "You finished the guided demo";
    text = "Silence never caused a refund, a fake file was refused, and the customer was charged once.";
    action = h("a", { class: "button primary", href: "#/compare", onclick: () => saveTour(null) }, "See why it matters");
  } else {
    title = "Step " + (tour.step + 1) + " of " + STEPS.length + ": " + step.title;
    text = step.text;
    const wrongLink = step.needs && link && link !== step.needs;
    const useLink = (mode, label) => h("button", { type: "button", class: "primary", onclick: event => {
      event.currentTarget.disabled = true;
      setLink(mode).catch(() => { holder.dataset.key = ""; drawCoach(); });
    } }, label);
    if (step.link) action = useLink(step.link, step.label);
    else if (wrongLink) { text = "This step needs the bank connection on Replies lost."; action = useLink(step.needs, "Lose the replies"); }
    else if (session.role !== step.role.toUpperCase())
      action = h("button", { type: "button", class: "primary", onclick: () => switchTo(step.role) }, "Log in as " + PEOPLE[step.role].name);
    else if (page !== step.page)
      action = h("a", { class: "button primary", href: "#/" + (step.page === "payment" ? "payment/" + tour.payment : step.page) },
        step.page === "payment" ? "Open the payment" : "Open " + MENU[step.page][0]);
  }
  fill(holder, h("section", { class: "coach", "aria-label": "Guided demo" },
    h("div", { class: "bars", "aria-hidden": "true" }, STEPS.map((_, index) => h("i", { class: index < tour.step ? "on" : null }))),
    h("div", { class: "row" }, h("div", { role: "status" }, h("strong", {}, title), h("p", { class: "subtle" }, text)),
      h("div", { class: "actions" }, action, h("button", { type: "button", onclick: () => saveTour(null) }, step ? "Stop" : "Close")))));
}

// ---------- customer ----------

function paymentList(payments, limit) {
  if (payments.length === 0) return empty(MENU.payments[2], "No payments yet", "Send money, and you can follow it here.",
    h("a", { class: "button", href: "#/send" }, "Send money"));
  return h("ul", { class: "list" }, payments.slice(0, limit).map(payment => h("li", {},
    h("a", { href: "#/payment/" + payment.id },
      h("span", { class: "avatar", "aria-hidden": "true" }, contactName(payment.recipient).charAt(0).toUpperCase()),
      h("span", { style: "min-width:0" }, h("strong", {}, contactName(payment.recipient)),
        h("span", { class: "subtle small" }, dateAndTime(payment.createdAt))),
      h("span", { class: "end" }, h("span", { class: "money" }, money(payment.amountPaise)), statePill(payment.state))))));
}

function homePage() {
  const balance = h("strong", {}, bone("190px", "fill"));
  const held = h("strong", {}, bone("90px", "fill"));
  const recent = h("div", {}, listSkeleton(5));
  shell("home", [
    h("h1", {}, "Your account"),
    h("section", { class: "panel balance", "aria-label": "Balance" },
      h("div", {}, h("span", {}, "Available balance"), balance),
      h("div", {}, h("span", {}, "Held safely"), held),
      h("a", { class: "button primary", href: "#/send" }, "Send money")),
    h("section", { class: "panel" },
      h("div", { class: "row between" }, h("h2", {}, "Recent payments"), h("a", { href: "#/payments" }, "See all")), recent),
    h("section", { class: "panel row between" },
      h("div", {}, h("h2", {}, "New here?"), h("p", { class: "subtle" }, "Break the bank connection and see what happens to your money.")),
      h("a", { class: "button", href: "#/guide" }, "Start the guided demo"))
  ]);
  return live(async active => {
    const { body } = await api("/demo/wallet");
    if (!active()) return;
    balance.textContent = money(body.balancePaise);
    held.textContent = money(body.heldPaise);
    replaceKeepingFocus(recent, paymentList(body.payments, 5));
    await refreshLink();
  });
}

/** Refreshes a list without taking keyboard focus away from the link the user is on. */
function replaceKeepingFocus(holder, content) {
  if (holder.firstChild && holder.firstChild.isEqualNode(content)) return;
  const href = holder.contains(document.activeElement) ? document.activeElement.getAttribute("href") : null;
  holder.replaceChildren(content);
  if (href) [...holder.querySelectorAll("a")].find(item => item.getAttribute("href") === href)?.focus();
}

function paymentsPage() {
  const all = h("div", {}, listSkeleton(8));
  shell("payments", [h("h1", {}, "My payments"),
    h("p", { class: "subtle" }, "Select a payment to see where the money is. The latest 15 are shown."),
    h("section", { class: "panel" }, all)]);
  return live(async active => {
    const { body } = await api("/demo/wallet");
    if (active()) replaceKeepingFocus(all, paymentList(body.payments));
    await refreshLink();
  });
}

function sendPage() {
  const saved = JSON.parse(localStorage.getItem(UNANSWERED) || "null");
  if (saved) return reviewPage(saved, true);
  if (draft) return reviewPage(draft, false);
  const recipient = h("input", { id: "recipient", required: true, maxlength: "200", placeholder: "name@demo" });
  const amount = h("input", { id: "amount", class: "amount", required: true, inputmode: "decimal", placeholder: "35.00" });
  const message = h("p", { class: "message", role: "alert" });
  const contacts = CONTACTS.map(([name, reference, note]) => h("button", { type: "button", "aria-pressed": "false",
    onclick: event => {
      recipient.value = reference;
      contacts.forEach(other => other.setAttribute("aria-pressed", String(other === event.currentTarget)));
      amount.focus();
    } }, name, h("br"), h("small", {}, note || reference)));
  shell("send", [h("h1", {}, "Send money"),
    h("form", { class: "panel", onsubmit: event => {
      event.preventDefault();
      const paise = toPaise(amount.value);
      if (paise === null) { say(message, "Enter an amount in rupees, such as 35 or 35.50.", "bad"); return; }
      if (!recipient.value.trim()) { say(message, "Choose who to pay.", "bad"); return; }
      // The key is made once, so pressing Pay again can never create a second payment.
      draft = { key: crypto.randomUUID(), recipient: recipient.value.trim(), paise: paise.toString() };
      render();
    } },
    h("h2", {}, "1. Who are you paying?"), h("div", { class: "contacts" }, contacts),
    h("label", { for: "recipient" }, "Payment ID"), recipient,
    h("h2", { style: "margin-top:26px" }, "2. How much?"),
    h("label", { for: "amount" }, "Amount in rupees"), amount, message,
    h("button", { class: "primary wide", type: "submit" }, "Continue"))]);
  return live(refreshLink);
}

async function submitPayment(payment) {
  const { body: wallet } = await api("/demo/wallet");
  // The amount is written as digits, because JSON numbers in JavaScript lose precision when large.
  return api("/payments", { method: "POST",
    headers: { "Content-Type": "application/json", "Idempotency-Key": payment.key },
    body: '{"senderAccountId":' + JSON.stringify(wallet.accountId) + ',"recipientReference":' +
      JSON.stringify(payment.recipient) + ',"amountPaise":' + payment.paise + "}" });
}

function reviewPage(payment, unanswered) {
  const message = h("p", { class: "message", role: "status" }, unanswered
    ? "This payment got no answer from the ledger. Try again safely: it cannot debit you twice." : "");
  const cancel = h("button", { type: "button", onclick: () => { draft = null; go("send"); } }, "Change");
  cancel.hidden = unanswered;
  const pay = h("button", { type: "button", class: "primary", onclick: async () => {
    pay.disabled = cancel.disabled = true;
    say(message, "Sending…");
    // Remember it before sending, so a reload cannot lose a payment that has no answer yet.
    localStorage.setItem(UNANSWERED, JSON.stringify(payment));
    try {
      const { body } = await submitPayment(payment);
      localStorage.removeItem(UNANSWERED);
      draft = null;
      sessionStorage.setItem(LAST, JSON.stringify({ ...payment, id: body.id }));
      if (link === "REPLIES_LOST" && payment.recipient !== "closed-account@demo") advance(1, { payment: body.id });
      go("payment/" + body.id);
    } catch (error) {
      pay.disabled = cancel.disabled = false;
      // Only a 4xx says for certain that this request created no payment.
      if (error.status >= 400 && error.status < 500) {
        localStorage.removeItem(UNANSWERED);
        cancel.hidden = false;
        draft = payment;
        say(message, error.message, "bad");
      } else {
        cancel.hidden = true;
        pay.textContent = "Try again safely";
        say(message, "No answer from the ledger. Try again safely: it cannot debit you twice.", "bad");
      }
    }
  } }, unanswered ? "Try again safely" : "Pay " + money(payment.paise));
  shell("send", [h("h1", {}, "Check and pay"),
    h("section", { class: "panel" },
      h("p", { class: "subtle" }, "You are paying"),
      h("p", { class: "lost plain" }, money(payment.paise)),
      h("dl", { class: "facts" }, h("dt", {}, "To"), h("dd", {}, contactName(payment.recipient)),
        h("dt", {}, "Payment ID"), h("dd", {}, payment.recipient)),
      message, h("div", { class: "row" }, pay, cancel))]);
  return live(refreshLink);
}

function flow(state) {
  const silent = state === "UNKNOWN";
  const finished = state === "PAID" || state === "REFUNDED";
  const steps = [
    ["done", "✓", "Money left your account", "Taken once"],
    ["done", "✓", "Held safely", "Nobody can spend it"],
    finished ? ["done", "✓", "Bank answered", "The answer is final"]
      : ["wait", silent ? "?" : "3", silent ? "Bank is silent" : "Asking the bank", silent ? "We keep asking" : "Usually takes a moment"],
    state === "PAID" ? ["done", "✓", "Paid", "The receiver has it"]
      : state === "REFUNDED" ? ["refund", "↩", "Refunded", "The money is back"]
      : ["", "4", "Paid or refunded", "Only after a final answer"]
  ];
  return h("ol", { class: "flow" }, steps.map(([kind, mark, title, detail]) =>
    h("li", { class: kind || null, "data-mark": mark }, h("strong", {}, title), h("span", { class: "subtle small" }, detail))));
}

function paymentPage(id) {
  const holder = h("div", {}, storySkeleton());
  const last = JSON.parse(sessionStorage.getItem(LAST) || "null");
  const message = h("p", { class: "message", role: "status" });
  const again = last && last.id === id ? h("section", { class: "panel" },
    h("h2", {}, "What if you press Pay twice?"),
    h("p", { class: "subtle" }, "Send exactly the same request again and see if you are charged twice."),
    h("button", { type: "button", style: "margin-top:14px", onclick: async event => {
      const button = event.currentTarget;
      button.disabled = true;
      try {
        const { status, body } = await submitPayment(last);
        say(message, status === 200 && body.id === id ? "Same payment returned. You were not charged again."
          : "The ledger returned a different payment.", status === 200 && body.id === id ? "good" : "bad");
      } catch (error) { say(message, error.message, "bad"); }
      button.disabled = false;
    } }, "Send it again"), message) : null;
  shell("payments", [h("a", { href: "#/payments" }, "← My payments"), h("h1", {}, "Where is my money?"),
    h("section", { class: "panel" }, holder), again]);
  return live(async active => {
    let story;
    try { story = (await api("/payments/" + encodeURIComponent(id) + "/story")).body; }
    catch (error) {
      if (active() && session) holder.replaceChildren(h("p", { class: "message bad" }, error.message));
      return;
    }
    if (!active()) return;
    if (story.state === "PAID" && tour && tour.payment === id) advance(4);
    const seconds = story.nextCheckAt ? Math.max(0, Math.ceil((Date.parse(story.nextCheckAt) - Date.now()) / 1000)) : 0;
    fill(holder,
      h("div", { class: "row between" }, h("p", { class: "headline money" }, money(story.amountPaise)), statePill(story.state)),
      flow(story.state), h("p", { class: "headline", style: "margin-top:22px" }, story.headline),
      h("ol", { class: "timeline" }, story.steps.map(step => h("li", {}, step.text, h("time", { datetime: step.at }, dateAndTime(step.at, true))))),
      story.state === "UNKNOWN" && h("p", { class: "subtle small", style: "margin-top:14px" }, "Asked the bank again " + story.bankChecks +
        (story.bankChecks === 1 ? " time" : " times") + ". Next check " + (seconds ? "in " + duration(seconds) : "now") + "."));
    await refreshLink();
  });
}

// ---------- staff ----------

function badge(count) {
  const item = app.querySelector('[data-page="approvals"]');
  if (!item) return;
  item.querySelector(".count")?.remove();
  if (count) item.append(h("span", { class: "count" }, String(count)));
}

const taskCount = review => review.waitingDeclines.length + review.conflicts.length + review.overduePayments.length;

function overviewPage() {
  const holder = h("div", { class: "stack" }, overviewSkeleton());
  shell("overview", [h("h1", {}, "Ledger overview"),
    h("p", { class: "subtle" }, "Every rupee is in exactly one place. The ledger checks this all the time."), holder]);
  return live(async active => {
    const { body } = await api("/demo/state");
    if (!active()) return;
    const names = new Map(body.accounts.map(account => [account.id, account.label]));
    const broken = body.ledger.rules.filter(rule => rule.violations > 0).map(rule => rule.name + " (" + rule.violations + ")");
    fill(holder,
      h("section", { class: "panel totals" }, [["Total money", body.ledger.totalPaise], ["In customer accounts", body.ledger.customerPaise],
        ["Held safely", body.ledger.inTransitPaise], ["Paid out", body.ledger.settledPaise]].map(([label, value]) =>
        h("div", {}, h("span", {}, label), h("strong", {}, money(value))))),
      h("section", { class: "panel" }, h("div", { class: "row between" }, h("h2", {}, "All recent payments"),
        h("div", { class: "row" },
          h("span", { class: "pill " + (body.unknownPayments ? "warn" : "good") }, body.unknownPayments
            ? body.unknownPayments + " waiting for the bank, oldest " + duration(body.oldestUnknownSeconds) : "None waiting for the bank"),
          h("span", { class: "pill " + (body.ledger.healthy ? "good" : "bad") }, body.ledger.healthy
            ? "Ledger checks passed" : "Check failed: " + broken.join(", ")))),
        body.payments.length === 0 ? empty(MENU.overview[2], "No payments yet", "Payments from every customer show up here.") : h("div", { class: "table" }, h("table", {},
          h("thead", {}, h("tr", {}, ["Payment", "From", "To", "Amount", "Status"].map((name, index) => h("th", { scope: "col", class: index < 2 ? "optional" : null }, name)))),
          h("tbody", {}, body.payments.map(payment => h("tr", {}, h("td", { class: "optional" }, h("code", { title: payment.id }, payment.id.slice(0, 8))),
            h("td", { class: "optional" }, names.get(payment.senderAccountId) || "Account"), h("td", {}, contactName(payment.recipient)),
            h("td", { class: "money" }, money(payment.amountPaise)), h("td", {}, statePill(payment.state)))))))));
    badge(taskCount(body.review));
    await refreshLink();
  });
}

const RESULTS = {
  RESOLVED: "Payment completed", AWAITING_APPROVAL: "Decline waits for the reviewer", ALREADY_FINAL: "Already finished, and it matches",
  DUPLICATE: "Already imported. No money moved", UNKNOWN_REFERENCE: "Payment not known to this ledger", AMOUNT_MISMATCH: "Wrong amount",
  PAYMENT_PENDING: "Payment is still being sent", FINAL_ANSWER_CONFLICT: "Conflicts with the final answer", STORED_LINE_CONFLICT: "Conflicts with an earlier file"
};

function filesPage() {
  let genuine = null;
  let heldNow = [];
  const csv = h("textarea", { id: "csv", spellcheck: "false", placeholder: "Get today’s file first" });
  const message = h("p", { class: "message", role: "status" });
  const results = h("div", {});
  const originalText = h("p", { class: "subtle small" });
  const showOriginal = () => {
    originalText.textContent = !genuine ? "" : csv.value === genuine.csv ? "This is the bank’s original file, with its signature."
      : "This file was edited. The bank’s signature no longer matches it.";
  };
  csv.addEventListener("input", showOriginal);
  const upload = h("button", { type: "button", class: "primary", disabled: true, onclick: async () => {
    upload.disabled = true;
    results.replaceChildren();
    try {
      const { body } = await api("/settlement-files", { method: "POST", body: csv.value,
        headers: { "Content-Type": "text/csv", "X-Bank-Signature": genuine.signature } });
      const needsApproval = body.awaitingApproval ? " " + body.awaitingApproval + " wait for the reviewer." : "";
      say(message, "File accepted. " + body.resolved + (body.resolved === 1 ? " held payment" : " held payments") + " completed." + needsApproval, "good");
      if (tour && body.results.some(row => row.bankReference === tour.payment && ["RESOLVED", "ALREADY_FINAL", "DUPLICATE"].includes(row.result))) advance(3);
      const shown = body.results.filter(row => !["DUPLICATE", "ALREADY_FINAL"].includes(row.result));
      results.replaceChildren(shown.length === 0 ? h("p", { class: "subtle" }, body.rows + " rows checked. Nothing else needed to change.")
        : h("div", { class: "table" }, h("table", {}, h("thead", {}, h("tr", {}, h("th", { scope: "col" }, "Payment"), h("th", { scope: "col" }, "Result"))),
          h("tbody", {}, shown.map(row => h("tr", {}, h("td", {}, h("code", {}, row.bankReference.slice(0, 8))), h("td", {}, RESULTS[row.result] || row.result)))))));
    } catch (error) {
      say(message, "File refused. " + error.message + ".", "bad");
      if (error.status === 422) advance(2);
    }
    upload.disabled = false;
  } }, "Upload to the ledger");
  const tamper = h("button", { type: "button", disabled: true, onclick: () => {
    const target = heldNow[0];
    const reference = target ? target.id : crypto.randomUUID();
    const rows = csv.value.trimEnd().split("\n").filter(row => !row.startsWith(reference));
    csv.value = [...rows, reference + ",CREDITED," + (target ? target.amountPaise : "3500")].join("\n") + "\n";
    say(message, "Added a fake row that says the bank paid " + reference.slice(0, 8) + ". Now upload it.");
    results.replaceChildren();
    showOriginal();
  } }, "Make a fake file");
  const get = h("button", { type: "button", onclick: async () => {
    try {
      genuine = (await api("/demo/bank-file")).body;
      csv.value = genuine.csv;
      upload.disabled = tamper.disabled = false;
      results.replaceChildren();
      const rows = genuine.csv.trimEnd().split("\n").length - 1;
      say(message, "The bank’s signed file has " + rows + (rows === 1 ? " payment." : " payments."));
      showOriginal();
    } catch (error) { say(message, error.message, "bad"); }
  } }, "Get today’s bank file");
  const held = h("p", { class: "subtle" }, bone("220px"));
  shell("files", [h("h1", {}, "Bank files"),
    h("p", { class: "subtle" }, "The bank sends a signed list of what it really paid. It can finish held payments even when the live connection is down."),
    h("section", { class: "panel" }, held, h("div", { class: "row", style: "margin-top:14px" }, get, tamper, upload), message, results,
      h("label", { for: "csv" }, "File contents"), csv, originalText)]);
  return live(async active => {
    const { body } = await api("/demo/state");
    if (!active()) return;
    heldNow = body.payments.filter(payment => payment.state === "UNKNOWN");
    held.textContent = body.unknownPayments === 0 ? "No payment is held right now."
      : body.unknownPayments + (body.unknownPayments === 1 ? " payment is" : " payments are") + " held and waiting for the bank.";
    await refreshLink();
  });
}

function approvalsPage() {
  const message = h("p", { class: "message", role: "status" });
  const holder = h("div", {}, taskSkeleton());
  let shown = "";
  shell("approvals", [h("h1", {}, "Approvals"),
    h("p", { class: "subtle" }, "A bank file alone can never refund money. You approve it, and the ledger asks the bank one more time."),
    h("section", { class: "panel" }, message, holder)]);
  const approve = async (item, button) => {
    button.disabled = true;
    try {
      const { body } = await api("/settlement-declines/" + item.bankReference + "/approval", { method: "POST" });
      say(message, body.result === "REFUNDED" ? "The bank confirmed the decline. " + money(item.amountPaise) + " went back to the sender."
        : "The bank says it was paid, so nothing was refunded.", "good");
    } catch (error) { say(message, error.message, "bad"); button.disabled = false; }
  };
  const close = async (item, note, button) => {
    button.disabled = true;
    try {
      await api("/review/conflicts/" + item.id + "/resolution", { method: "POST", json: { note } });
      say(message, "Conflict closed. No money moved.", "good");
    } catch (error) { say(message, error.message, "bad"); button.disabled = false; }
  };
  return live(async active => {
    const { body } = await api("/review");
    if (!active()) return;
    badge(taskCount(body));
    // Redraw only when something changed, so a half-written note is not lost.
    const key = JSON.stringify([body.waitingDeclines.map(item => item.bankReference), body.conflicts.map(item => item.id),
      body.overduePayments.map(item => item.paymentId)]);
    if (key !== shown) {
      shown = key;
      const tasks = [
        ...body.waitingDeclines.map(item => h("div", { class: "task" }, h("h3", {}, "Refund " + money(item.amountPaise) + "?"),
          h("p", { class: "subtle" }, "A bank file says payment " + item.bankReference.slice(0, 8) + " was declined. Uploaded by " + item.requestedBy + "."),
          h("button", { type: "button", class: "primary", style: "margin-top:12px", onclick: event => approve(item, event.currentTarget) }, "Approve and ask the bank"))),
        ...body.conflicts.map(item => {
          const note = h("input", { "aria-label": "Note", placeholder: "What did you do about it?", maxlength: "1000" });
          return h("div", { class: "task" }, h("h3", {}, "Conflict: " + (RESULTS[item.reason] || item.reason)),
            h("p", { class: "subtle" }, "Payment " + item.bankReference.slice(0, 8) + ". The bank says " + item.bankAnswer +
              ", and the ledger says " + (item.ledgerState || "no such payment") + "."),
            h("div", { class: "row", style: "margin-top:12px" }, h("div", { style: "flex:1 1 220px" }, note),
              h("button", { type: "button", onclick: event => close(item, note.value, event.currentTarget) }, "Close with note")));
        }),
        ...body.overduePayments.map(item => h("div", { class: "task" }, h("h3", {}, money(item.amountPaise) + " held for " + duration(item.unknownSeconds)),
          h("p", { class: "subtle" }, "Payment " + item.paymentId.slice(0, 8) + ". Contact the bank. The money stays held.")))
      ];
      holder.replaceChildren(...(tasks.length ? tasks : [empty(MENU.approvals[2], "Nothing needs your approval", "Declines from a bank file and conflicts show up here.")]));
    }
    await refreshLink();
  });
}

// ---------- comparison and guide ----------

function comparePage() {
  const message = h("p", { class: "message", role: "status" });
  let busy = false;
  const side = title => {
    const parts = { lost: h("p", { class: "lost" }, "—"), detail: h("p", { class: "subtle" }), tiles: h("div", { class: "tiles", "aria-hidden": "true" }) };
    parts.tiles.append(...Array.from({ length: 20 }, () => h("i")));
    parts.root = h("div", {}, h("h3", {}, title), parts.lost, h("p", { class: "subtle" }, "lost by paying twice"), parts.tiles, parts.detail);
    return parts;
  };
  const simple = side("A simple ledger that refunds on timeout");
  const ours = side("IdempLedgr");
  // Explains the test until there is a result to show.
  const plan = h("ol", { class: "steps", style: "margin-top:22px" }, [
    ["Both ledgers send 20 payments", "The bank pays all 20, but every reply is lost."],
    ["Each ledger decides what to do", "The simple one refunds after a timeout. IdempLedgr holds the money and keeps asking."],
    ["We check the bank’s own records", "Any payment that was both paid and refunded is money lost."]
  ].map(([title, text]) => h("li", {}, h("div", {}, h("h3", {}, title), h("p", { class: "subtle" }, text)))));
  const sides = h("div", { class: "sides", hidden: true }, simple.root, ours.root);
  const fill = (parts, data, done, waiting) => {
    const states = ["waiting", "paid", "refunded"].flatMap(state => Array(data[state]).fill(state));
    [...parts.tiles.children].forEach((tile, index) => { tile.className = states[index] || ""; });
    parts.lost.textContent = done ? money(data.lostPaise) : "…";
    parts.lost.className = "lost" + (done ? (data.lostPaise === "0" ? " good" : " bad") : "");
    parts.detail.textContent = [data.waiting && data.waiting + " " + waiting, data.paid && data.paid + " paid once",
      data.refunded && data.refunded + " refunded" + (done ? ", but the bank had already paid " + data.refundedButCredited : "")]
      .filter(Boolean).join(" · ");
  };
  const show = report => {
    busy = report.phase === "REPLIES_LOST" || report.phase === "BANK_BACK";
    if (report.phase !== "READY") {
      plan.hidden = true;
      sides.hidden = false;
      fill(simple, report.simpleLedger, report.phase === "DONE", "waiting");
      fill(ours, report.idempLedgr, report.phase === "DONE", "held safely");
      say(message, { REPLIES_LOST: "The bank gets every payment, but its replies are being lost…", BANK_BACK: "Replies are back. Checking what the bank really did…",
        DONE: "Checked against the bank’s own records.", FAILED: "The comparison did not finish, so no result is shown. Run it again." }[report.phase]);
    }
    enable();
  };
  const run = h("button", { type: "button", class: "primary", onclick: async () => {
    busy = true;
    enable();
    try { show((await api("/demo/comparison", { method: "POST" })).body); }
    catch (error) { busy = false; say(message, error.message, "bad"); enable(); }
  } }, "Run comparison");
  const enable = () => { run.disabled = busy || link !== "ONLINE"; run.title = link === "ONLINE" || busy ? "" : "Set the bank to Online first"; };
  shell("compare", [h("h1", {}, "Why it matters"),
    h("p", { class: "subtle" }, "Send the same 20 payments of ₹35 through two ledgers while the bank’s replies are lost."),
    h("section", { class: "panel" }, run, plan, sides, message,
      h("p", { class: "subtle small" }, "The simple ledger was written for this demo. It is not any real company’s system."))]);
  linkWatchers.add(enable);
  enable();
  const poll = live(async active => {
    await refreshLink();
    do {
      const { body } = await api("/demo/comparison");
      if (!active()) return;
      show(body);
      if (busy) await wait(400);
    } while (busy && active());
  });
  return poll;
}

function guidePage() {
  const at = tour ? tour.step : -1;
  const start = h("button", { type: "button", class: "primary", onclick: () => {
    saveTour({ step: 0 });
    go(PEOPLE[session.role.toLowerCase()].home);
  } }, at < 0 ? "Start" : "Start again");
  const resume = at >= 0 && at < STEPS.length && h("a", { class: "button primary", href: "#/" + PEOPLE[session.role.toLowerCase()].home }, "Continue");
  if (resume) start.classList.remove("primary");
  shell("guide", [h("h1", {}, "Guided demo"), h("p", { class: "subtle" }, "Six steps, about two minutes. The guide stays with you on every page and ticks off each step when it happens."),
    h("div", { class: "row" }, resume, start),
    h("section", { class: "panel" }, h("ol", { class: "steps" }, STEPS.map(({ title, text }, index) =>
      h("li", { class: index < at ? "done" : index === at ? "now" : null }, h("div", {}, h("h3", {}, title), h("p", { class: "subtle" }, text)))))),
    h("section", { class: "panel" }, h("h2", {}, "The one rule"), h("p", { class: "subtle", style: "margin:4px 0 20px" }, "Money moves only when the bank gives a final answer."),
      h("div", { class: "rules" }, [["Bank says paid", "Paid", "The receiver has the money."], ["Bank says declined", "Refunded", "The money goes back once."],
        ["Bank says nothing", "Held", "We keep asking. Nobody loses money."]].map(([when, then, detail]) =>
        h("div", {}, h("span", { class: "subtle small" }, when), h("strong", {}, then), h("span", { class: "subtle" }, detail))))),
    h("section", { class: "panel" }, h("h2", {}, "Go further: break two banks"),
      h("p", { class: "subtle" }, "A second demo has two banks and a switch. Crash them mid-payment and watch the money. Run this in the project folder, then open http://localhost:8090."),
      h("code", { class: "command" }, "./run.sh demo"))]);
  return live(refreshLink);
}

// ---------- routing ----------

const PAGES = { home: homePage, send: sendPage, payments: paymentsPage, overview: overviewPage, files: filesPage,
  approvals: approvalsPage, compare: comparePage, guide: guidePage };

function render() {
  leavePage();
  leavePage = () => {};
  linkWatchers.clear();
  document.title = "IdempLedgr";
  if (!session) {
    // The bare address shows the landing page. Every other page needs a login first.
    if (location.hash.replace(/^#\/?/, "")) loginPage(); else landingPage();
    window.scrollTo(0, 0);
    return;
  }
  const [page, id] = location.hash.replace(/^#\//, "").split("/");
  if (page === "payment" && id && session.role === "CUSTOMER") { leavePage = paymentPage(id); }
  else if (NAV[session.role].includes(page)) { leavePage = PAGES[page](); }
  else {
    // Replaces the address, so the Back button is not caught in a loop.
    history.replaceState(null, "", "#/" + PEOPLE[session.role.toLowerCase()].home);
    render();
    return;
  }
  document.title = (page === "payment" ? "Where is my money?" : MENU[page][0]) + " · IdempLedgr";
  window.scrollTo(0, 0);
}

window.addEventListener("hashchange", render);
render();
