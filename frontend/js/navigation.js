import { activateTab } from "./workspaces.js";

const createUiClientId = () => {
  if (typeof globalThis.crypto?.randomUUID === "function") {
    return globalThis.crypto.randomUUID();
  }
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
};

window.irisUiClientId = window.irisUiClientId || createUiClientId();
window.irisRouteController = new AbortController();

let chatStreamController = new AbortController();
window.irisChatStreamController = chatStreamController;

export const resetChatStreamController = () => {
  chatStreamController.abort();
  chatStreamController = new AbortController();
  window.irisChatStreamController = chatStreamController;
  return chatStreamController;
};

const syncRoute = (path, replace = false) => {
  if (!path || window.location.pathname === path) return;
  const method = replace ? "replaceState" : "pushState";
  window.history[method]({ irisRoute: path }, "", path);
};

const routerStatePath = () =>
  document.getElementById("router-state")?.dataset.routePath || "";

let routerInitialized = false;

const closeSessions = () => {
  const workspace = document.querySelector(".chat-workspace--sessions-open");
  if (!workspace) return;
  workspace.classList.remove("chat-workspace--sessions-open");
  workspace.querySelector(".chat-sessions-toggle").setAttribute("aria-expanded", "false");
};

const revealTab = () => {
  const tab = document.querySelector("#shell-nav [aria-selected=true]");
  if (!tab) return;
  const list = tab.parentElement;
  list.scrollLeft = tab.offsetLeft - (list.clientWidth - tab.offsetWidth) / 2;
};
window.addEventListener("resize", revealTab);

const syncRouterState = () => {
  const path = routerStatePath();
  if (!path) return;
  syncRoute(path, !routerInitialized);
  routerInitialized = true;
  requestAnimationFrame(revealTab);
  const links = [...document.querySelectorAll("#sessions-panel .session-link")];
  const selected = links.find(link => link.dataset.route === path);
  if (!selected) return;
  for (const link of links) {
    link.classList.toggle("session-link--active", link === selected);
    if (link === selected) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
};

class IrisRouterState extends HTMLElement {
  static observedAttributes = ["data-route-path"];
  connectedCallback() { syncRouterState(); }
  attributeChangedCallback() { if (this.isConnected) syncRouterState(); }
}
customElements.define("iris-router-state", IrisRouterState);

const closeToolDetail = () => {
  const sidebar = document.getElementById("tool-detail-sidebar");
  if (!(sidebar instanceof HTMLElement)) return;
  sidebar.hidden = true;
  sidebar.removeAttribute("data-open");
};

const openToolDetail = (trigger) => {
  const templateId = trigger.dataset.toolDetailTemplate;
  const template = templateId ? document.getElementById(templateId) : null;
  const sidebar = document.getElementById("tool-detail-sidebar");
  const title = document.getElementById("tool-detail-sidebar-title");
  const status = document.getElementById("tool-detail-sidebar-status");
  const body = document.getElementById("tool-detail-sidebar-body");
  if (
    !(template instanceof HTMLTemplateElement)
    || !(sidebar instanceof HTMLElement)
    || !(title instanceof HTMLElement)
    || !(status instanceof HTMLElement)
    || !(body instanceof HTMLElement)
  ) return;
  title.textContent = trigger.dataset.toolDetailTitle || "Tool detail";
  status.textContent = trigger.dataset.toolDetailStatus || "";
  body.replaceChildren(template.content.cloneNode(true));
  sidebar.hidden = false;
  sidebar.dataset.open = "true";
};

document.addEventListener("click", (event) => {
  const target = event.target;
  if (!(target instanceof Element)) return;

  const toggle = target.closest(".chat-sessions-toggle");
  if (toggle) {
    const workspace = toggle.closest(".chat-workspace");
    const open = workspace.classList.toggle("chat-workspace--sessions-open");
    toggle.setAttribute("aria-expanded", String(open));
    if (open) workspace.querySelector("#sessions-panel").dispatchEvent(new Event("iris-open"));
    return;
  }
  const close = target.closest("[data-tool-detail-close]");
  if (close) {
    closeToolDetail();
    return;
  }

  const detail = target.closest("[data-tool-detail]");
  if (detail instanceof HTMLElement) {
    openToolDetail(detail);
    return;
  }

  const route = target.closest("[data-route]");
  if (!route?.dataset.route) return;
  window.irisRouteController.abort();
  window.irisRouteController = new AbortController();
  if (activateTab(route)) {
    event.preventDefault();
    event.stopImmediatePropagation();
    return;
  }
  if (route.matches(".session-link[aria-current=page]")) closeSessions();
}, true);

document.addEventListener("datastar-fetch", ({detail: {el, type}}) => {
  if (!el?.matches?.("[data-route], #create-session-form")) return;
  if (type === "started") {
    el.setAttribute("aria-busy", "true");
    document.getElementById("connection-notice").hidden = true;
  }
  if (type === "finished") el.removeAttribute("aria-busy");
  if (type === "datastar-patch-elements") {
    if (el.matches(".session-link, #create-session-form")) closeSessions();
    requestAnimationFrame(revealTab);
  }
  if (type === "error" || type === "retries-failed") {
    const notice = document.getElementById("connection-notice");
    notice.hidden = false;
    notice.textContent = el.matches("#create-session-form")
      ? "Could not create session. Check the project and try again."
      : "Could not open this page. Please try again.";
  }
});

window.addEventListener("popstate", () => {
  window.location.reload();
});

document.addEventListener("keydown", (event) => {
  if (event.key === "Escape") { closeToolDetail(); closeSessions(); }
  const target = event.target;
  if (!(target instanceof Element)) return;
  const current = target.closest("#shell-nav .ui-card-tab[role=tab]");
  if (!(current instanceof HTMLButtonElement)) return;
  const tablist = current.closest("[role=tablist]");
  if (!(tablist instanceof HTMLElement)) return;
  const tabs = [...tablist.querySelectorAll(".ui-card-tab[role=tab]")];
  const index = tabs.indexOf(current);
  const nextIndex = {
    ArrowLeft: (index - 1 + tabs.length) % tabs.length,
    ArrowRight: (index + 1) % tabs.length,
    Home: 0,
    End: tabs.length - 1,
  }[event.key];
  if (nextIndex === undefined) return;
  event.preventDefault();
  tabs[nextIndex].focus();
  tabs[nextIndex].click();
});
