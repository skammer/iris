// In the pinned Pi checkout, run npm ci --ignore-scripts, npm run hydrate:model-data,
// and npm run build:offline. From Iris, run: node scripts/pi-durable-probe.mjs
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { appendFileSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath, pathToFileURL } from "node:url";

const revision = "cead615b48b80d1c61eecab2f0b576d16eeaf4c5";
const checkout = resolve(process.env.IRIS_PI_CHECKOUT ?? fileURLToPath(
  new URL("../tmp/pi-mono/", import.meta.url),
));
const requestId = "iris-review-1";
const taskPrompt = "Review the three fixture evidence lines.";
const evidence = ["Policy requires a read-only review.", "Evidence is paginated.", "Deployment needs review."];
const toolName = "review_evidence";
const fixtureToolCall = { scope: "assigned-snapshot" };

async function loadPi() {
  const source = (file) => import(pathToFileURL(join(checkout, file)).href);
  const [durable, storage, models, provider, schema, chord] = await Promise.all([
    source("packages/durable/dist/index.js"),
    source("packages/durable/dist/storage/sqlite/node.js"),
    source("packages/ai/dist/models.js"),
    source("packages/ai/dist/providers/faux.js"),
    source("packages/schema/dist/index.js"),
    source("packages/chord/dist/context/index.js"),
  ]);
  return { ...durable, ...storage, ...models, ...provider, ...schema, context: chord.BACKGROUND_CONTEXT };
}

function readEvidence(scope, offset) {
  if (scope !== "assigned-snapshot") throw new Error("Evidence scope denied");
  const limit = 2;
  const rows = evidence.slice(offset, offset + limit);
  const nextOffset = offset + rows.length;
  return { offset, rows, nextOffset: nextOffset === evidence.length ? null : nextOffset };
}

function record(dir, event) {
  appendFileSync(join(dir, "effects.ndjson"), JSON.stringify(event) + "\n");
}

function effects(dir) {
  return readFileSync(join(dir, "effects.ndjson"), "utf8").trim().split("\n").map((line) => JSON.parse(line));
}

function disposition(entry) {
  const result = entry.model[0];
  if (entry.data?.diagnostics.some(({ code }) => code === "interrupted")) return "outcome-unknown";
  return result.details?.status ?? (result.isError ? "failed" : "completed");
}

async function eventually(check) {
  const end = Date.now() + 10000;
  while (Date.now() < end) {
    const value = await check();
    if (value) return value;
    await delay(5);
  }
  throw new Error("Timed out waiting for durable checkpoint");
}

async function runPhase(phase, dir, variant) {
  const pi = await loadPi();
  const { context } = pi;
  const approval = pi.defineSignal({
    name: "iris.review.approval",
    version: 1,
    schema: pi.obj({ decision: pi.oneOf(["approve", "deny"]) }),
  });
  const evidenceEntry = pi.defineEntry("iris.review.evidence");
  const ownedReview = pi.defineTask({
    name: "iris.review.owned-check",
    version: 1,
    initial: () => ({ phase: "wait" }),
    phases: {
      wait: (_task, runtime, ctx) => runtime.sleepUntil(runtime.now() + 3600000, { phase: "wait" }, ctx),
    },
    abort: (_task, runtime, ctx) => runtime.commit(() => ({
      status: "terminal", outcome: { status: "aborted" },
    }), ctx),
  });
  const review = pi.defineTool({
    name: toolName,
    description: "Read the assigned evidence snapshot and wait for the review decision",
    parameters: pi.obj({ scope: pi.str() }),
    replay: variant === "unsafe" ? "unsafe" : "safe",
    async execute({ scope }, api, ctx) {
      if (scope !== "assigned-snapshot" || variant === "revoked") {
        return { output: [{ type: "text", text: "Evidence authority denied" }],
          isError: true, details: { status: "denied" } };
      }
      const artifact = await api.commit(async (tx) => {
        const previous = await tx.scanEntries({ conversationId: api.conversationId }, 20);
        const stored = previous.items.find((entry) => evidenceEntry.is(entry) && entry.byTaskId === api.taskId);
        if (stored) return stored;
        const pages = [];
        let cursor = 0;
        do {
          const page = readEvidence(scope, cursor);
          pages.push(page);
          cursor = page.nextOffset;
        } while (cursor !== null);
        return tx.appendEntry(api.conversationId, { kind: evidenceEntry.kind, data: { pages } });
      }, ctx);
      const facts = { artifactId: artifact.id, pages: artifact.data.pages };
      record(dir, { kind: "attempt", checkpoint: api.checkpoint ?? null });
      await api.details(facts, ctx);
      if (phase === "crash") {
        process.kill(process.pid, "SIGKILL");
      }
      if (variant === "safe" || variant === "unsafe") {
        return { output: [{ type: "text", text: "Evidence recovered" }],
          details: { status: "completed", ...facts } };
      }
      if (variant === "cancel") {
        const child = await api.createTask(ownedReview, null, {
          key: "review-check", ownership: { kind: "task", taskId: api.taskId },
        }, ctx);
        return { wait: { on: [child], policy: "allSettled" } };
      }
      const result = await api.readSignal(approval, "review", ctx);
      if (result && "value" in result) {
        const allowed = result.value.decision === "approve";
        return { output: [{ type: "text", text: allowed ? "Evidence approved" : "Evidence denied" }],
          isError: !allowed, details: { status: allowed ? "completed" : "denied", ...facts } };
      }
      return { sleep: { signals: [approval.key("review")], checkpoint: { phase: "review-approved" } } };
    },
  });
  const registry = pi.createRegistry();
  registry.install(pi.defineExtension({ name: "iris.review", tools: [review], tasks: [ownedReview] }));
  const modelFixture = pi.fauxProvider();
  const models = pi.createModels();
  models.setProvider(modelFixture.provider);
  modelFixture.setResponses([
    ...(phase === "crash-admission" ? [() => new Promise(() => {})] : []),
    ...(["admit", "crash", "resume-admission"].includes(phase)
      ? [pi.fauxAssistantMessage(pi.fauxToolCall(toolName, fixtureToolCall), { stopReason: "toolUse" })]
      : []),
    pi.fauxAssistantMessage("Review settled."),
  ]);

  const harness = await pi.Harness.open(await pi.openNodeSqliteStorage(join(dir, "review.db")),
    { models, registry, onWake() {} }, context);
  try {
    const conversation = await harness.root(context, {
      agent: { model: { provider: "faux", modelId: "faux-1" } },
    });
    const args = { type: "input", content: taskPrompt, requestId };
    if (["admit", "crash", "crash-admission"].includes(phase)) {
      const submission = await conversation.submit(args, context);
      const duplicate = await conversation.submit({ ...args, content: "Duplicate must not replace input" }, context);
      assert.equal(duplicate.id, submission.id);
      if (phase === "crash-admission") {
        writeFileSync(join(dir, "admission.json"), JSON.stringify({ submission: submission.id }));
        process.kill(process.pid, "SIGKILL");
      }
      if (phase === "crash") {
        await submission.wait(context);
        assert.fail("Expected process exit after persisting intent");
      }
      const toolTask = await eventually(async () => {
        const { tasks } = await harness.inspect(context);
        if (variant === "cancel") {
          return tasks.find((task) => task.record.kind === ownedReview.definition.name
            && task.state.kind === "sleeping");
        }
        return tasks.find((task) => task.record.kind === "pi.tool" && task.state.kind === "sleeping");
      });
      return { submission: submission.id, tool: toolTask.record.id, parked: true };
    }

    const [previousId, taskId, decision] = process.argv.slice(6);
    const observer = await conversation.watch(context);
    if (phase === "release") {
      assert.ok(observer.value.entries.some(pi.UserEntry.is));
      assert.equal(await harness.signal(Number(taskId), approval, "review", { decision }, context), "delivered");
    }
    const submission = await conversation.submit({ ...args, content: "Retry must not replace input" }, context);
    if (previousId) assert.equal(submission.id, Number(previousId));
    if (phase === "cancel") {
      await conversation.abort(context);
      const settled = await submission.wait(context);
      const owned = await harness.getTask(Number(taskId), context);
      assert.equal(settled.status, "unanswered");
      assert.equal(owned.state.status, "terminal");
      assert.equal(owned.state.outcome.status, "aborted");
      await observer.stop();
      return { status: settled.status, child: owned.state.outcome.status };
    }
    const settled = await submission.wait(context);
    assert.equal(settled.status, "done");
    const page = await conversation.entries({}, 20, undefined, context);
    await observer.stop();
    assert.equal(page.items.filter(pi.UserEntry.is).length, 1);
    const stored = page.items.find(pi.ToolResultEntry.is);
    assert.ok(stored, "tool result survives in SQLite");
    const artifacts = page.items.filter(evidenceEntry.is);
    assert.equal(artifacts.length, 1, "evidence is stored once across retries");
    const result = stored.model[0];
    const usage = await harness.snapshot(pi.UsageDoc, conversation.id, context);
    const totalTokens = usage?.models["faux/faux-1"]?.totalTokens;
    assert.ok(totalTokens > 0, "provider usage remains in the persisted ledger");
    return { status: settled.status,
      isError: result.isError, evidenceText: result.content.map((part) => part.text).join(""),
      pages: artifacts[0].data.pages, effects: effects(dir).length,
      disposition: disposition(stored) };
  } finally {
    await harness.close(context);
  }
}

function child(phase, dir, variant, ...args) {
  const run = spawnSync(process.execPath,
    [...process.execArgv, import.meta.filename, "--phase", phase, dir, variant, ...args],
    { encoding: "utf8", timeout: 20000 });
  if (phase.startsWith("crash")) {
    assert.equal(run.signal, "SIGKILL", run.stderr);
    return;
  }
  assert.equal(run.status, 0, run.error?.message ?? run.stderr);
  return JSON.parse(run.stdout);
}

async function main() {
  const git = spawnSync("git", ["-C", checkout, "rev-parse", "HEAD"], { encoding: "utf8" });
  assert.equal(git.stdout?.trim(), revision, git.stderr || "Pi revision does not match the report");
  const directories = [];
  const temp = () => {
    const dir = mkdtempSync(join(tmpdir(), "iris-pi-probe-"));
    directories.push(dir);
    return dir;
  };
  try {
    const cases = {};
    for (const [name, decision, variant] of [
      ["approved", "approve", "review"], ["denied", "deny", "review"], ["revoked", "approve", "revoked"],
    ]) {
      const dir = temp();
      const parked = child("admit", dir, "review");
      assert.equal(parked.parked, true);
      const settled = child("release", dir, variant, parked.submission, parked.tool, decision);
      assert.equal(settled.isError, name !== "approved");
      assert.equal(settled.effects, name === "revoked" ? 1 : 2);
      if (name === "approved") {
        assert.equal(settled.evidenceText, "Evidence approved");
        assert.deepEqual(settled.pages, [
          { offset: 0, rows: evidence.slice(0, 2), nextOffset: 2 },
          { offset: 2, rows: evidence.slice(2), nextOffset: null },
        ]);
      }
      assert.equal(settled.disposition, name === "approved" ? "completed" : "denied");
      cases[name] = { status: settled.status, attempts: settled.effects, result: settled.disposition };
    }
    for (const variant of ["safe", "unsafe"]) {
      const dir = temp();
      child("crash", dir, variant);
      const settled = child("recover", dir, variant);
      assert.equal(settled.isError, variant === "unsafe");
      assert.equal(settled.effects, variant === "unsafe" ? 1 : 2);
      assert.equal(settled.pages.length, 2);
      assert.equal(settled.disposition, variant === "unsafe" ? "outcome-unknown" : "completed");
      cases[variant] = { status: settled.status, attempts: settled.effects, result: settled.disposition };
    }
    const interrupted = temp();
    child("crash-admission", interrupted, "safe");
    const admission = JSON.parse(readFileSync(join(interrupted, "admission.json"), "utf8"));
    const resumed = child("resume-admission", interrupted, "safe", admission.submission);
    assert.equal(resumed.effects, 1);
    assert.equal(resumed.isError, false);
    cases.admission = { status: resumed.status, attempts: resumed.effects };
    const cancelling = temp();
    const parked = child("admit", cancelling, "cancel");
    cases.cancelled = child("cancel", cancelling, "cancel", parked.submission, parked.tool);
    console.log(JSON.stringify({ revision, provider: "faux", storage: "separate SQLite",
      persistedUsageChecked: true, cases }));
  } finally {
    for (const dir of directories) rmSync(dir, { recursive: true, force: true });
  }
}

if (process.argv[2] === "--phase") {
  const [, , , phase, dir, variant] = process.argv;
  const outcome = await runPhase(phase, dir, variant);
  console.log(JSON.stringify(outcome));
} else {
  await main();
}
