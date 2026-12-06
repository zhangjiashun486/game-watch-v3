"use strict";

const elements = {
  alertList: document.querySelector("#alert-list"),
  alertCount: document.querySelector("#alert-count"),
  alertStatus: document.querySelector("#alert-status"),
  loadMore: document.querySelector("#load-more"),
  batchList: document.querySelector("#batch-list"),
  batchCount: document.querySelector("#batch-count"),
  evidence: document.querySelector("#evidence-content"),
  dataStatus: document.querySelector("#data-status"),
  notice: document.querySelector("#notice"),
  replayStatus: document.querySelector("#replay-status"),
  dialog: document.querySelector("#import-dialog"),
  importForm: document.querySelector("#import-form"),
  importError: document.querySelector("#import-error"),
  refreshButton: document.querySelector("#refresh-button"),
  openImport: document.querySelector("#open-import"),
  closeImport: document.querySelector("#close-import"),
  nav: [...document.querySelectorAll("[data-view]")],
  filters: [...document.querySelectorAll("[data-filter]")],
  demo: [...document.querySelectorAll("[data-demo]")],
  alertsPage: document.querySelector("#view-alerts"),
  importsPage: document.querySelector("#view-imports"),
  title: document.querySelector("#page-title"),
  description: document.querySelector("#page-description")
};

const jobLabels = { QUEUED: "已排队", RUNNING: "处理中", APPLIED: "已导入", FAILED: "导入失败" };
const stateLabels = { OPEN: "待复核", REVIEWED: "已复核" };
const sourceLabels = { SOURCE: "来源快照", SIMULATED: "模拟快照" };
const ruleLabels = { RATING_DROP: "评分下降", REVIEW_SURGE: "评论量上涨", TAGS_CHANGED: "标签变动" };
const alertPageSize = 100;
const replaySteps = [
  { step: "baseline", label: "回放基线", asOf: "2026-09-01T00:00:00Z", caption: "09-01 基准快照" },
  { step: "followup", label: "模拟变化", asOf: "2026-09-08T00:00:00Z", caption: "09-08 模拟快照" },
  { step: "late", label: "模拟晚到", asOf: "2026-08-28T00:00:00Z", caption: "08-28 模拟快照" }
];
const state = {
  view: "alerts",
  filter: "OPEN",
  jobs: null,
  alerts: null,
  alertPages: 0,
  alertCursor: null,
  alertRequest: null,
  alertError: "",
  selectedId: null,
  refreshRequest: null,
  detailRequest: null,
  reviewRequests: new Set(),
  poll: null,
  batchSubmitting: false
};

const numberFormat = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 4 });
const signedNumberFormat = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 4, signDisplay: "exceptZero" });
const dateFormat = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hourCycle: "h23"
});

function node(tag, classes, content) {
  const result = document.createElement(tag);
  if (classes) result.className = classes;
  if (content !== undefined) result.textContent = content;
  return result;
}

function formatNumber(value) {
  return value == null ? "—" : numberFormat.format(value);
}

function formatDate(value) {
  const date = new Date(value);
  return value && Number.isFinite(date.getTime()) ? dateFormat.format(date) : "—";
}

function timestamp(value) {
  const stamp = node("time", "", formatDate(value));
  if (value) stamp.dateTime = value;
  return stamp;
}

function badge(value, labels, prefix = "") {
  if (!Object.hasOwn(labels, value)) return node("span", "badge", "未知");
  return node("span", `badge ${prefix}${value}`, labels[value]);
}

async function api(path, options = {}) {
  const response = await fetch(path, { cache: "no-store", ...options });
  const payload = await response.json().catch(() => null);
  if (!response.ok) {
    const error = new Error(payload?.detail || payload?.title || `请求失败（HTTP ${response.status}）`);
    error.status = response.status;
    throw error;
  }
  if (payload === null) throw new Error("服务未返回可读取的数据。");
  return payload;
}

function message(text, error = false) {
  elements.notice.hidden = !text;
  elements.notice.classList.toggle("is-error", error);
  elements.notice.textContent = text;
}

function formError(target, text) {
  target.hidden = !text;
  target.textContent = text;
}

function setView(view) {
  state.view = view;
  const showAlerts = view === "alerts";
  elements.alertsPage.hidden = !showAlerts;
  elements.importsPage.hidden = showAlerts;
  elements.title.textContent = showAlerts ? "告警工作台" : "快照导入";
  elements.description.textContent = showAlerts
    ? "查看评分、评论量与标签变动，依据前后两次快照复核。"
    : "提交 TapTap 快照，查看导入结果、迟到快照与失败原因。";
  for (const button of elements.nav) {
    if (button.dataset.view === view) button.setAttribute("aria-current", "page");
    else button.removeAttribute("aria-current");
  }
}

function renderOverview(overview) {
  const replay = overview.workspace === "REPLAY";
  document.querySelector("#workspace-label").textContent = replay
    ? "演示工作区 · 导入与回放仅在演示库内比较"
    : "真实监测工作区 · 从独立数据库读取原始快照";
  document.querySelector("#replay-section").hidden = !replay;
  const simulation = elements.importForm.querySelector('option[value="SIMULATED"]');
  simulation.disabled = !replay;
  simulation.hidden = !replay;
  for (const [suffix, key] of Object.entries({ games: "games", batches: "batches", open: "openAlerts", reviewed: "reviewedAlerts", failed: "failedJobs" })) {
    document.querySelector(`#metric-${suffix}`).textContent = formatNumber(overview[key]);
  }
}

function inProgress(job) {
  return job.status === "QUEUED" || job.status === "RUNNING";
}

function renderReplay() {
  let next = "";
  let failed = "";
  let prerequisite = state.jobs !== null;
  const waiting = state.jobs?.some(inProgress);

  for (const step of replaySteps) {
    const jobs = state.jobs?.filter(job => job.label === step.label && Date.parse(job.asOf) === Date.parse(step.asOf));
    const applied = jobs?.find(job => job.status === "APPLIED");
    const active = jobs?.find(inProgress);
    const failedJob = jobs?.find(job => job.status === "FAILED");
    const button = elements.demo.find(button => button.dataset.demo === step.step);
    const caption = button.querySelector("small");
    caption.textContent = applied ? `已导入 / ${sourceLabels[applied.sourceKind] || "快照"}`
      : active ? jobLabels[active.status] : failedJob ? "导入失败" : step.caption;
    button.classList.toggle("is-applied", Boolean(applied));
    button.disabled = !prerequisite || state.batchSubmitting || Boolean(applied || waiting || failedJob);
    if (prerequisite && !applied) {
      if (failedJob && !active) failed = step.label;
      next = step.label;
    }
    prerequisite = prerequisite && Boolean(applied);
  }

  let hint = "三步已完成。可在批次记录查看晚到快照处理结果。";
  if (state.jobs === null) hint = "等待批次记录加载后开始回放。";
  else if (waiting || state.batchSubmitting) hint = "正在处理导入任务，结果会自动更新。";
  else if (failed) hint = `「${failed}」失败，请在快照导入页查看原因并重试。`;
  else if (next) hint = `下一步导入「${next}」。`;
  elements.replayStatus.textContent = hint;
}

function alertRow(alert) {
  const button = node("button", "alert-row");
  button.type = "button";
  button.dataset.alertId = String(alert.id);
  const info = node("span", "alert-meta");
  info.append(badge(alert.rule, ruleLabels, "rule-"), badge(alert.state, stateLabels));
  if (alert.sourceKind === "SIMULATED") info.append(badge(alert.sourceKind, sourceLabels));
  info.append(timestamp(alert.asOf));
  button.append(node("span", "alert-name", alert.title || `游戏 ${alert.gameId}`), info);
  button.addEventListener("click", () => selectAlert(alert.id, true));
  return button;
}

function setCurrentRow() {
  for (const row of elements.alertList.querySelectorAll("[data-alert-id]")) {
    if (row.dataset.alertId === state.selectedId) row.setAttribute("aria-current", "true");
    else row.removeAttribute("aria-current");
  }
}

function renderAlerts() {
  const focusedId = document.activeElement?.dataset.alertId;
  const scrollTop = elements.alertList.scrollTop;
  const alerts = state.alerts || [];
  const prefix = state.alertCursor ? "已加载 " : "";
  elements.alertCount.textContent = state.alerts === null ? "—" : `${prefix}${formatNumber(alerts.length)} 条`;
  if (alerts.length) {
    const rows = document.createDocumentFragment();
    for (const alert of alerts) rows.append(alertRow(alert));
    elements.alertList.replaceChildren(rows);
    elements.alertList.scrollTop = scrollTop;
    if (focusedId) {
      const focused = [...elements.alertList.querySelectorAll("[data-alert-id]")].find(row => row.dataset.alertId === focusedId);
      focused?.focus({ preventScroll: true });
    }
  } else {
    let note = "没有告警。导入前后两次快照后查看变化。";
    if (state.alerts === null) note = state.alertError || "正在读取告警…";
    else if (state.filter === "REVIEWED") note = "暂无复核记录。";
    else if (state.filter === "OPEN") note = "暂无待复核告警。可导入快照或查看已复核记录。";
    elements.alertList.replaceChildren(node("p", "empty-note", note));
  }
  setCurrentRow();
}

function renderAlertPagination() {
  const request = state.alertRequest;
  elements.alertList.setAttribute("aria-busy", String(Boolean(request)));
  elements.loadMore.hidden = !state.alertCursor;
  elements.loadMore.textContent = request?.append ? "正在加载…" : "加载更多";
  elements.loadMore.setAttribute("aria-disabled", String(Boolean(request)));
  elements.alertStatus.textContent = state.alerts === null ? "" : state.alertError;
  elements.alertStatus.hidden = !elements.alertStatus.textContent;
}

async function loadAlerts({ append = false, reset = false, restart = false } = {}) {
  if (append && !state.alertCursor) return;
  if (state.alertRequest && !reset && !restart) return;
  state.alertRequest?.controller.abort();
  const request = { controller: new AbortController(), append };
  state.alertRequest = request;
  state.alertError = "";
  if (reset) {
    state.alerts = null;
    state.alertPages = 0;
    state.alertCursor = null;
    renderAlerts();
  }
  renderAlertPagination();

  const filter = state.filter;
  const depth = append ? 1 : Math.max(1, state.alertPages);
  let cursor = append ? state.alertCursor : null;
  let pages = append ? state.alertPages : 0;
  const alerts = append ? [...state.alerts] : [];
  const seen = new Set(alerts.map(alert => String(alert.id)));
  const firstAddedIndex = alerts.length;
  try {
    for (let index = 0; index < depth; index++) {
      const query = new URLSearchParams({ state: filter });
      if (cursor) {
        query.set("beforeAsOf", cursor.asOf);
        query.set("beforeId", cursor.id);
      }
      const page = await api(`/api/alerts?${query}`, { signal: request.controller.signal });
      if (state.alertRequest !== request) return;
      for (const alert of page) {
        const id = String(alert.id);
        if (seen.has(id)) continue;
        seen.add(id);
        alerts.push(alert);
      }
      pages++;
      const next = page.length === alertPageSize ? page.at(-1) : null;
      cursor = next && (next.id !== cursor?.id || next.asOf !== cursor?.asOf) ? next : null;
      if (!cursor) break;
    }

    const chooseFirst = state.selectedId === null || (state.alerts === null && !seen.has(state.selectedId));
    const changed = JSON.stringify(alerts) !== JSON.stringify(state.alerts) || Boolean(cursor) !== Boolean(state.alertCursor);
    state.alerts = alerts;
    state.alertPages = pages;
    state.alertCursor = cursor;
    if (changed) renderAlerts();
    if (chooseFirst) selectFirstAlert();
    if (append && !cursor && document.activeElement === elements.loadMore) {
      const rows = [...elements.alertList.querySelectorAll("[data-alert-id]")];
      (rows[firstAddedIndex] || rows.at(-1))?.focus();
    }
  } catch {
    if (state.alertRequest !== request) return;
    state.alertError = append ? "加载更多失败，请重试。" : "告警暂时无法读取，请刷新重试。";
    if (state.alerts === null) renderAlerts();
  } finally {
    if (state.alertRequest === request) {
      state.alertRequest = null;
      renderAlertPagination();
    }
  }
}

function batchRow(job) {
  const row = node("tr");
  const name = node("th", "", job.label || `批次 ${job.id}`);
  name.scope = "row";
  name.append(node("small", "", `批次 #${job.id}`));
  const date = node("td");
  date.append(timestamp(job.asOf), node("br"), badge(job.sourceKind, sourceLabels));
  const progress = node("td");
  progress.append(badge(job.status, jobLabels), node("small", "", `尝试 ${formatNumber(job.attempts)} 次`));
  const result = node("td");
  if (job.status === "APPLIED") {
    result.append(
      node("span", "", `${formatNumber(job.rows)} 行，接收 ${formatNumber(job.accepted)} 行`),
      node("small", "", `重复 ${formatNumber(job.duplicates)} / 拒绝 ${formatNumber(job.rejected)}`),
      node("small", "", `晚到游戏 ${formatNumber(job.lateGames)} / 新增告警 ${formatNumber(job.createdAlerts)}`)
    );
  } else if (job.status === "FAILED") {
    result.append(node("small", "batch-error", job.error || "批次处理失败。"));
  } else {
    result.textContent = "等待处理结果";
  }
  const actions = node("td");
  if (job.status === "FAILED") {
    const retry = node("button", "button button-subtle", "重试");
    retry.type = "button";
    retry.dataset.retryId = String(job.id);
    retry.setAttribute("aria-label", `重试 ${job.label || `批次 ${job.id}`}`);
    retry.disabled = state.batchSubmitting;
    retry.addEventListener("click", () => submitBatch(`/api/imports/${encodeURIComponent(job.id)}/retry`, null, { retry: true }));
    actions.append(retry);
  }
  row.append(name, date, progress, result, actions);
  return row;
}

function renderBatches() {
  const originalWrapper = elements.batchList.querySelector(".batch-scroll");
  const focusedId = document.activeElement?.dataset.retryId;
  const focusedWrapper = originalWrapper && document.activeElement === originalWrapper;
  const scrollLeft = originalWrapper?.scrollLeft || 0;
  elements.batchList.setAttribute("aria-busy", "false");
  elements.batchCount.textContent = state.jobs === null ? "—" : `${formatNumber(state.jobs.length)} 批`;
  if (!state.jobs?.length) {
    const note = state.jobs === null ? "批次暂时无法读取，请刷新重试。" : "暂无导入批次。点击「导入快照」，或从上方运行演示回放。";
    elements.batchList.replaceChildren(node("p", "empty-note", note));
    return;
  }
  const wrapper = node("div", "batch-scroll");
  wrapper.tabIndex = 0;
  wrapper.setAttribute("role", "region");
  wrapper.setAttribute("aria-label", "批次明细表，可横向滚动");
  const table = node("table", "batch-table");
  const head = table.createTHead().insertRow();
  for (const label of ["批次", "采样时间（本地）", "状态", "导入结果", "操作"]) {
    const cell = node("th", "", label);
    cell.scope = "col";
    head.append(cell);
  }
  const body = table.createTBody();
  for (const job of state.jobs) body.append(batchRow(job));
  wrapper.append(table);
  elements.batchList.replaceChildren(wrapper);
  wrapper.scrollLeft = scrollLeft;
  if (focusedWrapper) wrapper.focus({ preventScroll: true });
  else if (focusedId) {
    const focused = [...wrapper.querySelectorAll("[data-retry-id]")].find(button => button.dataset.retryId === focusedId);
    if (focused && !focused.disabled) focused.focus({ preventScroll: true });
    else if (!elements.importsPage.hidden) wrapper.focus({ preventScroll: true });
  }
}

function emptyEvidence(title, description, retryId = null) {
  const block = node("div", "evidence-empty");
  const mark = node("div", "compare-mark");
  mark.setAttribute("aria-hidden", "true");
  mark.append(node("span"), node("span"));
  block.append(mark, node("h2", "", title), node("p", "", description));
  if (retryId !== null) {
    const retry = node("button", "button button-subtle retry-evidence", "重新读取");
    retry.type = "button";
    retry.addEventListener("click", () => selectAlert(retryId, true));
    block.append(retry);
  }
  elements.evidence.replaceChildren(block);
}

function snapshotHead(snapshot, label) {
  const block = node("section", "snapshot");
  const meta = node("div", "snapshot-meta");
  if (snapshot) {
    meta.append(timestamp(snapshot.asOf), badge(snapshot.sourceKind, sourceLabels));
    if (snapshot.batchId != null) meta.append(node("span", "", `批次 #${snapshot.batchId}`));
  }
  block.append(node("h3", "", label), node("strong", "", snapshot?.label || "—"), meta);
  return block;
}

function comparisonTable(previous, current, rule) {
  const table = node("table", "comparison");
  table.setAttribute("aria-label", "评分与评论量变化");
  const head = table.createTHead().insertRow();
  for (const label of ["指标", "前次", "本次", "变化量"]) {
    const cell = node("th", "", label);
    cell.scope = "col";
    head.append(cell);
  }
  const body = table.createTBody();
  for (const [key, label, trigger] of [["rating", "评分", "RATING_DROP"], ["reviewCount", "评论量", "REVIEW_SURGE"]]) {
    const row = body.insertRow();
    row.classList.toggle("is-trigger", rule === trigger);
    const labelCell = node("th", "", label);
    labelCell.scope = "row";
    const before = previous?.[key];
    const after = current?.[key];
    const difference = before == null || after == null ? null : after - before;
    const delta = difference === null || key === "reviewCount" ? difference : Math.round(difference * 10000) / 10000;
    const changeClass = delta === null ? "data-missing" : delta < 0 ? "delta-down" : delta > 0 ? "delta-up" : "";
    row.append(
      labelCell,
      node("td", before == null ? "data-missing" : "", before == null ? "未记录" : formatNumber(before)),
      node("td", after == null ? "data-missing" : "", after == null ? "未记录" : formatNumber(after)),
      node("td", changeClass, delta === null ? "无法比较" : signedNumberFormat.format(delta))
    );
  }
  return table;
}

function tagGroup(label, values, style = "") {
  const group = node("div", "tag-group");
  const list = node("div", "tag-list");
  if (values === null) list.append(node("span", "muted", "未记录"));
  else if (values.size === 0) list.append(node("span", "muted", "无"));
  else for (const value of values) list.append(node("span", `tag ${style}`, value));
  group.append(node("h4", "", label), list);
  return group;
}

function knownTags(snapshot) {
  return snapshot?.tagsKnown !== false && Array.isArray(snapshot?.tags) ? new Set(snapshot.tags) : null;
}

function tagComparison(previous, current, rule) {
  const before = knownTags(previous);
  const after = knownTags(current);
  const block = node("section", "tag-evidence");
  block.classList.toggle("is-trigger", rule === "TAGS_CHANGED");
  block.append(node("h3", "", "标签变化"));
  if (before && after) {
    const added = new Set([...after].filter(tag => !before.has(tag)));
    const removed = new Set([...before].filter(tag => !after.has(tag)));
    const diff = node("div", "tag-diff");
    diff.append(tagGroup("新增", added, "tag-added"), tagGroup("移除", removed, "tag-removed"));
    block.append(diff);
  } else {
    block.append(node("p", "muted", "有快照未记录标签，无法比较。"));
  }
  const context = node("div", "tag-context");
  context.append(tagGroup("前次标签", before), tagGroup("本次标签", after));
  block.append(context);
  return block;
}

function labeledControl(labelText, control) {
  const label = node("label", "", labelText);
  label.append(control);
  return label;
}

function reviewSection(detail) {
  const section = node("section", "review-section");
  section.append(node("h3", "", "复核记录"));
  if (detail.review || detail.alert.state === "REVIEWED") {
    if (detail.review) {
      const { reviewer, note, reviewedAt } = detail.review;
      const meta = node("p", "review-details", `${reviewer} / `);
      meta.append(timestamp(reviewedAt));
      section.append(meta, node("p", "review-note", note || "未填写备注。"));
    } else {
      section.append(node("p", "review-details", "此告警已复核。"));
    }
    return section;
  }

  const form = node("form", "review-form");
  const reviewer = node("input");
  reviewer.name = "reviewer";
  reviewer.required = true;
  reviewer.maxLength = 60;
  const note = node("textarea");
  note.name = "note";
  note.maxLength = 500;
  note.rows = 2;
  note.placeholder = "记录检查结果或后续动作";
  const error = node("p", "form-error");
  error.setAttribute("role", "alert");
  error.hidden = true;
  const actions = node("div", "form-actions");
  const submit = node("button", "button button-primary", "标为已复核");
  submit.type = "submit";
  const alreadySubmitting = state.reviewRequests.has(String(detail.alert.id));
  submit.disabled = alreadySubmitting;
  if (alreadySubmitting) submit.textContent = "保存中…";
  actions.append(submit);
  form.append(labeledControl("复核人", reviewer), labeledControl("备注（选填）", note), error, actions);
  form.addEventListener("submit", event => {
    event.preventDefault();
    saveReview(detail.alert.id, reviewer.value.trim(), note.value.trim(), submit, error);
  });
  section.append(form);
  return section;
}

function renderDetail(detail) {
  const { alert, previous, current } = detail;
  const header = node("header", "evidence-heading");
  const title = node("h2", "", alert.title || `游戏 ${alert.gameId}`);
  title.tabIndex = -1;
  const badges = node("div", "badges");
  badges.append(badge(alert.rule, ruleLabels, "rule-"), badge(alert.state, stateLabels), node("span", "game-id", `游戏 #${alert.gameId}`));
  header.append(title, badges);
  const snapshots = node("div", "evidence-grid");
  snapshots.append(snapshotHead(previous, "前次快照"), snapshotHead(current, "本次快照"));
  elements.evidence.replaceChildren(header, snapshots, comparisonTable(previous, current, alert.rule), tagComparison(previous, current, alert.rule), reviewSection(detail));
  return title;
}

async function selectAlert(id, moveFocus = false) {
  const selected = String(id);
  if (selected === state.selectedId && state.detailRequest) return;
  state.detailRequest?.abort();
  const currentRequest = new AbortController();
  state.detailRequest = currentRequest;
  state.selectedId = selected;
  setCurrentRow();
  emptyEvidence("正在读取快照", "正在查找触发这条告警的两次采样。");
  elements.evidence.setAttribute("aria-busy", "true");
  try {
    const detail = await api(`/api/alerts/${encodeURIComponent(id)}`, { signal: currentRequest.signal });
    if (state.detailRequest !== currentRequest) return;
    const title = renderDetail(detail);
    if (moveFocus && state.view === "alerts" && matchMedia("(max-width: 630px)").matches) title.focus();
  } catch (error) {
    if (state.detailRequest === currentRequest) emptyEvidence("无法读取这条告警", error.message, id);
  } finally {
    if (state.detailRequest === currentRequest) {
      state.detailRequest = null;
      elements.evidence.removeAttribute("aria-busy");
    }
  }
}

function selectFirstAlert() {
  const alert = state.alerts?.[0];
  if (alert) {
    selectAlert(alert.id);
    return;
  }
  state.detailRequest?.abort();
  state.detailRequest = null;
  state.selectedId = null;
  elements.evidence.removeAttribute("aria-busy");
  emptyEvidence("快照证据", "选择一条告警，查看触发规则的两次快照。");
}

async function saveReview(id, reviewer, note, submit, errorNode) {
  const key = String(id);
  if (state.reviewRequests.has(key)) return;
  if (!reviewer) {
    formError(errorNode, "请输入复核人姓名。");
    return;
  }
  formError(errorNode, "");
  state.reviewRequests.add(key);
  submit.disabled = true;
  submit.textContent = "保存中…";
  try {
    const detail = await api(`/api/alerts/${encodeURIComponent(id)}/review`, {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ reviewer, note })
    });
    if (state.alerts !== null) {
      state.alerts = state.filter === "OPEN"
        ? state.alerts.filter(alert => String(alert.id) !== key)
        : state.alerts.map(alert => String(alert.id) === key ? detail.alert : alert);
      renderAlerts();
    }
    if (state.selectedId === key) {
      state.detailRequest?.abort();
      state.detailRequest = null;
      elements.evidence.removeAttribute("aria-busy");
      const title = renderDetail(detail);
      if (state.view === "alerts" && (document.activeElement === document.body || document.activeElement === submit)) title.focus({ preventScroll: true });
    }
    message("已保存复核记录。");
    loadAlerts({ restart: true });
    refresh();
  } catch (error) {
    const text = `无法保存复核：${error.message}`;
    if (error.status === 409) {
      message(text, true);
      if (state.selectedId === key) selectAlert(id);
      loadAlerts({ restart: true });
      refresh();
    } else if (errorNode.isConnected) formError(errorNode, text);
    else message(text, true);
  } finally {
    state.reviewRequests.delete(key);
    submit.disabled = false;
    submit.textContent = "标为已复核";
    if (state.selectedId === key && !submit.isConnected) {
      const currentSubmit = elements.evidence.querySelector(".review-form button[type=submit]");
      if (currentSubmit) {
        currentSubmit.disabled = false;
        currentSubmit.textContent = "标为已复核";
      }
    }
  }
}

async function refresh(announce = false) {
  state.refreshRequest?.abort();
  clearTimeout(state.poll);
  const request = new AbortController();
  state.refreshRequest = request;
  if (announce) elements.dataStatus.textContent = "正在刷新工作台数据…";
  const options = { signal: request.signal };
  loadAlerts();
  const [overview, batches] = await Promise.allSettled([
    api("/api/overview", options), api("/api/imports", options)
  ]);
  if (state.refreshRequest !== request) return;
  state.refreshRequest = null;

  if (overview.status === "fulfilled") renderOverview(overview.value);
  if (batches.status === "fulfilled" && JSON.stringify(batches.value) !== JSON.stringify(state.jobs)) {
    const previouslyActive = new Set((state.jobs || []).filter(inProgress).map(job => job.id));
    const completedImport = batches.value.some(job => job.status === "APPLIED" && previouslyActive.has(job.id));
    state.jobs = batches.value;
    renderBatches();
    if (completedImport) loadAlerts({ restart: true });
  } else if (state.jobs === null) renderBatches();
  const problems = [
    ["监测概况", overview], ["批次记录", batches]
  ].filter(([, result]) => result.status === "rejected").map(([label]) => label);
  const active = state.jobs?.some(inProgress);
  elements.dataStatus.classList.toggle("is-error", problems.length > 0);
  elements.dataStatus.textContent = problems.length
    ? `读取失败：${problems.join("、")}。可点击刷新重试。`
    : active ? "有批次正在处理，工作台将自动更新。" : `更新于 ${formatDate(new Date())}（本地时间）`;
  renderReplay();
  if (active) state.poll = setTimeout(refresh, 1500);
}

async function submitBatch(path, body = null, options = {}) {
  if (state.batchSubmitting) return;
  state.batchSubmitting = true;
  message("");
  renderReplay();
  for (const retry of elements.batchList.querySelectorAll("[data-retry-id]")) retry.disabled = true;
  const importButton = elements.importForm.querySelector("button[type=submit]");
  if (options.upload) {
    importButton.disabled = true;
    importButton.textContent = "提交中…";
    elements.closeImport.disabled = true;
  }
  try {
    const job = await api(path, { method: "POST", body });
    state.jobs = [job, ...(state.jobs || []).filter(existing => String(existing.id) !== String(job.id))];
    renderBatches();
    if (options.upload) {
      elements.dialog.close();
      elements.importForm.reset();
      setView("imports");
    }
    message(options.retry ? `批次 #${job.id} 已重新排队。` : `批次 #${job.id} 已提交，处理结果将自动更新。`);
  } catch (error) {
    const text = `无法提交导入：${error.message}`;
    if (options.upload) formError(elements.importError, text);
    else message(text, true);
  } finally {
    state.batchSubmitting = false;
    importButton.disabled = false;
    importButton.textContent = "提交导入";
    elements.closeImport.disabled = false;
    for (const retry of elements.batchList.querySelectorAll("[data-retry-id]")) retry.disabled = false;
    renderReplay();
    refresh();
  }
}

for (const button of elements.nav) button.addEventListener("click", () => setView(button.dataset.view));
for (const button of elements.filters) button.addEventListener("click", () => {
  if (state.filter === button.dataset.filter) return;
  state.filter = button.dataset.filter;
  for (const choice of elements.filters) choice.setAttribute("aria-pressed", String(choice === button));
  elements.alertList.scrollTop = 0;
  loadAlerts({ reset: true });
});
elements.loadMore.addEventListener("click", () => loadAlerts({ append: true }));
for (const button of elements.demo) button.addEventListener("click", () => {
  submitBatch(`/api/demo/replay?step=${encodeURIComponent(button.dataset.demo)}`);
});

elements.refreshButton.addEventListener("click", () => refresh(true));
elements.openImport.addEventListener("click", () => {
  formError(elements.importError, "");
  elements.dialog.showModal();
});
elements.closeImport.addEventListener("click", () => elements.dialog.close());
elements.dialog.addEventListener("cancel", event => {
  if (elements.closeImport.disabled) event.preventDefault();
});
elements.importForm.addEventListener("submit", event => {
  event.preventDefault();
  formError(elements.importError, "");
  if (state.batchSubmitting) {
    formError(elements.importError, "另一批次正在提交，请稍后重试。");
    return;
  }
  const body = new FormData(elements.importForm);
  const file = body.get("file");
  const label = body.get("label").trim();
  const date = new Date(body.get("asOf"));
  if (!file?.size || file.size > 250 * 1024 * 1024) {
    formError(elements.importError, "请选择内容非空且不超过 250 MiB 的快照文件。");
    return;
  }
  if (!label || !Number.isFinite(date.getTime())) {
    formError(elements.importError, "请填写批次名称和有效的采样时间。");
    return;
  }
  body.set("label", label);
  body.set("asOf", date.toISOString());
  submitBatch("/api/imports", body, { upload: true });
});

refresh();
