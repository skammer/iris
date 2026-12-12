// One detached panel per inactive tab. Disconnecting stops component lifetimes,
// including the chat stream and Datastar intervals, without losing form state.
const panels = new Map();
let pendingTab;
const current = () => document.getElementById("workspace-content");
const router = () => document.getElementById("router-state");

function swap(next) {
  const panel = current();
  const id = panel.getAttribute("aria-labelledby");
  const session = panel.querySelector("agent-chat-panel")?.dataset.sessionId;
  const path = session ? "/chat/" + session : router().dataset.routePath;
  const scroll = [];
  for (const el of panel.querySelectorAll(".panel, .scroll-fade, chat-stream, .session-list, .memory-browser-preview")) {
    if (el.scrollTop || el.scrollLeft) scroll.push([el, el.scrollTop, el.scrollLeft]);
  }
  panels.set(id, { panel, path, scroll });
  panel.replaceWith(next);
}

function refresh(panel) {
  window.irisRefreshController?.abort();
  const controller = window.irisRefreshController = new AbortController();
  // Give the cached content a frame before starting requests. User input
  // takes priority over background patches, including slow responses.
  requestAnimationFrame(() => {
    if (controller.signal.aborted || !panel.isConnected) return;
    for (const el of panel.querySelectorAll("[data-refresh-url]")) {
      if (!el.querySelector("details[open]:not(.memory-tree-folder), dialog[open]") &&
          !el.contains(document.activeElement) && !el.dataset.edited) {
        el.dispatchEvent(new Event("iris-refresh"));
      }
    }
    const sidebar = panel.querySelector("#sessions-panel");
    if (sidebar?.getClientRects().length && !sidebar.querySelector("details[open]")) {
      sidebar.dispatchEvent(new Event("iris-open"));
    }
  });
}

document.addEventListener("input", ({target}) => {
  const section = target.closest("[data-refresh-url]");
  if (section) section.dataset.edited = "true";
  window.irisRefreshController?.abort();
}, true);

export function activateTab(route) {
  pendingTab = null;
  window.irisRefreshController?.abort();
  if (!route.matches("#shell-nav [role=tab]")) return false;
  const saved = panels.get(route.id);
  if (!saved && route.getAttribute("aria-selected") !== "true") {
    pendingTab = route;
    return false;
  }
  document.getElementById("connection-notice").hidden = true;
  if (saved) {
    panels.delete(route.id);
    swap(saved.panel);
    for (const tab of document.querySelectorAll("#shell-nav [role=tab]")) {
      tab.setAttribute("aria-selected", String(tab === route));
      tab.tabIndex = tab === route ? 0 : -1;
    }
    router().dataset.routePath = saved.path;
    for (const [el, top, left] of saved.scroll) el.scrollTo(left, top);
  }
  refresh(current());
  return true;
}

document.addEventListener("click", ({ target }) => {
  if (target.closest?.("#workspace-content")) window.irisRefreshController?.abort();
}, true);

document.addEventListener("datastar-fetch", event => {
  const { el, type } = event.detail;
  if (type === "datastar-patch-elements" && el?.matches?.("#shell-nav [role=tab]")) {
    if (el !== pendingTab) return event.stopImmediatePropagation();
    pendingTab = null;
    // Keep the old URL and panel on a failed cold load. On success leave a
    // target for Datastar to morph without destroying the previous panel.
    const placeholder = document.createElement("div");
    placeholder.id = "workspace-content";
    swap(placeholder);
  }
  if (type === "error" && el?.isConnected && el.matches("[data-refresh-url]")) {
    const notice = document.getElementById("connection-notice");
    notice.hidden = false;
    notice.textContent = "Showing saved data. Select the tab again to refresh.";
  }
}, true);
