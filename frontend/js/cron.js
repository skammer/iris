// The job list owns one dialog. Only the selected revision is requested.
document.addEventListener("click", event => {
  const trigger = event.target.closest("[data-edit-job]");
  const dialog = document.querySelector("#cron-editor");
  if (!dialog) return;
  if (trigger) {
    dialog.querySelector("h2").textContent = "Edit · " + trigger.dataset.jobName;
    const slot = document.createElement("div");
    slot.id = "cron-job-detail-" + trigger.dataset.editJob;
    slot.textContent = "Loading editor…";
    dialog.querySelector(".cron-dialog__body").replaceChildren(slot);
    dialog.showModal();
    dialog.querySelector(".cron-dialog__body").scrollTop = 0;
  } else if (event.target.closest("[data-close-editor]")) {
    dialog.close();
  }
}, true);

document.addEventListener("change", ({ target }) => {
  const form = target.closest(".cron-edit-form, #cron-create-form");
  if (!form) return;
  const show = (label, visible) => {
    label.hidden = !visible;
    label.querySelector("input, select").disabled = !visible;
  };
  if (target.name === "schedule_kind") {
    for (const label of form.querySelectorAll("[data-schedule]")) {
      show(label, label.dataset.schedule.split(" ").includes(target.value));
    }
  } else if (target.name === "cron_preset" && target.value) {
    form.elements.cron_expression.value = target.value;
  } else if (target.name === "cron_expression" && form.elements.cron_preset) {
    form.elements.cron_preset.value = "";
  } else if (target.name === "notify_policy") {
    show(form.querySelector("[data-telegram]"), target.value !== "never");
  }
  const preview = form.querySelector("#cron-preview");
  if (preview) preview.textContent = "Preview schedule before saving.";
});

document.addEventListener("submit", event => {
  const form = event.target;
  if (!form.matches(".cron-edit-form, #cron-create-form, .cron-inline-form")) return;
  if (form.matches("[aria-busy=true]") ||
      (event.submitter?.value === "delete" && !confirm("Delete job “" + form.elements.namedItem("name").value + "”?"))) {
    event.preventDefault();
    event.stopImmediatePropagation();
  }
}, true);

document.addEventListener("datastar-fetch", ({ detail: { el, type, argsRaw } }) => {
  if (el?.matches?.("[data-edit-job]")) {
    const dialog = document.querySelector("#cron-editor[open]");
    if (type === "finished" && dialog?.querySelector(".cron-dialog__body > div")?.id === "cron-job-detail-" + el.dataset.editJob && !dialog.querySelector("form")) {
      dialog.querySelector(".cron-dialog__body").textContent = "Job unavailable. Close and reopen the editor to retry.";
    }
    return;
  }
  const form = el?.closest?.(".cron-edit-form, #cron-create-form, .cron-inline-form");
  if (!form) return;
  // Close the native modal before the workspace patch removes its open
  // attribute. Otherwise the invisible top layer keeps the page inert.
  if (type === "datastar-patch-elements" && el === form) form.closest("dialog")?.close();
  const error = form.querySelector(".form-error") || document.querySelector("#connection-notice");
  if (type === "started") {
    form.setAttribute("aria-busy", "true");
    error.hidden = true;
  }
  if (type === "error" || type === "retries-failed") {
    error.hidden = false;
    error.textContent = argsRaw?.status === "409"
      ? "This job changed. Copy your edits and reopen it to load the latest version."
      : "Request failed. Check the schedule and delivery settings, then retry.";
  }
  if (type === "finished") form.removeAttribute("aria-busy");
}, true);
