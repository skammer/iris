// Treat deltas as text only. The persisted transcript supplies the definitive
// Markdown, media, tool results and usage when the turn ends.
function appendDelta(panel, patch) {
  const stream = panel.querySelector("chat-stream");
  if (!stream || stream.dataset.history === "true") return;
  let article = stream.querySelector("#streaming-message");
  if (!article) return;
  if (patch.reset || !article.matches("[data-live-text]")) {
    const next = document.createElement("article");
    next.id = article.id;
    next.className = "message message--assistant message--streaming";
    next.dataset.liveText = "";
    next.innerHTML = '<div class="message-role assistant">assistant</div>' +
      '<details class="message-thinking" hidden><summary>thinking</summary><div class="code"></div></details>' +
      '<div class="message-content live-text"></div><div class="meta">streaming…</div>';
    article.replaceWith(next);
    article = next;
  }
  if (patch.thinking) {
    const thinking = article.querySelector("details");
    thinking.hidden = false;
    thinking.querySelector(".code").append(patch.thinking);
  }
  if (patch.content) article.querySelector(".message-content").append(patch.content);
}

export function showAcceptedPrompt(form) {
  const stream = form.closest("agent-chat-panel").querySelector("chat-stream");
  const target = stream?.querySelector("#streaming-message");
  if (!target || stream.dataset.history === "true") return;
  const message = document.createElement("article");
  message.className = "message message--user";
  message.innerHTML = '<div class="message-role user">user</div><div class="message-content live-text"></div>';
  message.lastElementChild.textContent = [
    form.elements.prompt.value.trim(), ...Array.from(form.elements.image.files, file => file.name)
  ].filter(Boolean).join("\n");
  stream.querySelector(":scope > .empty")?.remove();
  target.before(message);
}

// A route patch can reuse the same form node for a different conversation.
// The submit indicator allows only one active request per form.
const submittingSession = new WeakMap();
document.addEventListener("datastar-fetch", event => {
  const { type, el, argsRaw } = event.detail;
  if (!el?.matches?.("agent-chat-panel, #chat-form")) return;
  const panel = el.closest("agent-chat-panel");
  if (type === "started" && el.id === "chat-form") {
    submittingSession.set(el, el.elements.session_id.value);
  }
  if (type === "finished") {
    submittingSession.delete(el);
    return; // Let Datastar release its submit indicator.
  }
  if (!el.isConnected || !panel ||
      (submittingSession.has(el) && submittingSession.get(el) !== panel.dataset.sessionId)) {
    event.stopImmediatePropagation();
    return;
  }
  if (type === "datastar-iris-delta") appendDelta(panel, JSON.parse(argsRaw.payload));
}, true);
