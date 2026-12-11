import { attachSkillAutocomplete } from "./autocomplete.js";

import { showAcceptedPrompt } from "./stream.js";

// Route patches can keep the file input alive across different recipients.
const uploadSession = new WeakMap();

function attachSubmission(form, input, signal) {
  const upload = form.elements.image;
  const sessionId = form.elements.session_id.value;
  if (uploadSession.has(upload) && uploadSession.get(upload) !== sessionId) upload.value = "";
  uploadSession.set(upload, sessionId);
  const files = form.querySelector(".chat-files");
  const error = form.querySelector(".chat-error");
  const send = form.querySelector("button[type=submit]");
  let pending = false;
  let accepted = false;
  const showError = text => {
    error.hidden = false;
    error.textContent = text;
  };
  const renderFiles = () => {
    files.replaceChildren(...Array.from(upload.files, (file, index) => {
      const remove = document.createElement("button");
      remove.type = "button";
      remove.textContent = file.name + " ×";
      remove.setAttribute("aria-label", "Remove " + file.name);
      remove.addEventListener("click", () => {
        const keep = new DataTransfer();
        Array.from(upload.files).forEach((item, i) => { if (i !== index) keep.items.add(item); });
        upload.files = keep.files;
        renderFiles();
      });
      return remove;
    }));
  };
  upload.addEventListener("change", renderFiles, { signal });
  form.addEventListener("submit", event => {
    const empty = !input.value.trim() && !upload.files.length;
    if (pending || send.disabled || empty) {
      event.preventDefault();
      event.stopImmediatePropagation();
      if (empty && !pending) {
        showError("Write a message or attach an image.");
        input.focus();
      }
    }
  }, { capture: true, signal });
  const lockDraft = locked => {
    input.readOnly = locked;
    files.inert = locked;
    upload.parentElement.inert = locked;
  };
  document.addEventListener("datastar-fetch", ({detail: {el, type, argsRaw}}) => {
    if (el !== form || (type !== "started" && !pending)) return;
    if (type === "started") {
      pending = true;
      accepted = false;
      error.hidden = true;
      lockDraft(true);
    } else if (type === "datastar-iris-accepted" && !accepted) {
      accepted = true;
      showAcceptedPrompt(form);
      form.reset();
      renderFiles();
      lockDraft(false);
    } else if (type === "error" || type === "retries-failed") {
      showError(accepted ? "Reply interrupted. Check the conversation before retrying."
        : "Send failed" + (argsRaw?.status ? " (" + argsRaw.status + ")" : "") + ". Your draft is here. Try again.");
    } else if (type === "finished") {
      pending = false;
      lockDraft(false);
      if (!accepted && error.hidden) showError("Delivery unconfirmed. Check the conversation before retrying.");
    }
  }, { signal });
  lockDraft(false);
  renderFiles();
}

// Session-scoped, tab-local drafts survive navigation and explicit reloads.
class IrisChatComposer extends HTMLElement {
  static observedAttributes = ["data-session-id"];
  #cleanup;
  #revision = 0;
  connectedCallback() { this.#attach(); }
  attributeChangedCallback() { if (this.isConnected) this.#attach(); }
  disconnectedCallback() { this.#revision++; this.#cleanup?.(); this.#cleanup = null; }
  #attach() {
    const revision = ++this.#revision;
    this.#cleanup?.();
    this.#cleanup = null;
    queueMicrotask(() => {
      if (!this.isConnected || revision !== this.#revision) return;
      const form = this.querySelector("form"), input = form?.querySelector("textarea");
      if (!input) return;
      const key = `iris:draft:${this.dataset.sessionId}`;
      const lifetime = new AbortController();
      const save = () => { try {
        if (input.value) sessionStorage.setItem(key, input.value);
        else sessionStorage.removeItem(key);
      } catch (_) { /* Storage may be disabled; live composer still works. */ } };
      try { input.value = sessionStorage.getItem(key) || ""; } catch (_) { input.value = ""; }
      attachSubmission(form, input, lifetime.signal);
      const cleanupAutocomplete = attachSkillAutocomplete(form);
      input.addEventListener("input", save, { signal: lifetime.signal });
      form.addEventListener("reset", () => queueMicrotask(() => {
        if (!lifetime.signal.aborted) save();
      }), { signal: lifetime.signal });
      window.addEventListener("pagehide", save, { signal: lifetime.signal });
      // Input events already persisted the draft. By teardown the patch may
      // have cleared or reassigned the textarea to a different conversation.
      this.#cleanup = () => { lifetime.abort(); cleanupAutocomplete(); };
    });
  }
}
customElements.define("iris-chat-composer", IrisChatComposer);
