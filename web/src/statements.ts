import { money } from "./money";
import type { Client } from "openapi-fetch";
import type { components, paths } from "./api";

type Batch = components["schemas"]["StatementBatch"];
type Result = components["schemas"]["Reconciliation"];
const base = "/api/v1/spaces/{space}/statements";
const batchPath = "/api/v1/spaces/{space}/statements/{id}";

function element<K extends keyof HTMLElementTagNameMap>(tag: K, text = "") {
  const item = document.createElement(tag);
  item.textContent = text;
  return item;
}

export function addStatementImport(root: HTMLElement, client: Client<paths>, space: string,
                                   auth: Record<string, string>, refreshReport: () => void,
                                   expired: () => void) {
  const panel = element("details");
  const summary = element("summary", "导入账单与对账");
  const instructions = element("p");
  const sample = element("a", "下载合成账单模板");
  sample.href = "/synthetic-statement.csv";
  sample.download = "synthetic-statement.csv";
  instructions.append(sample);
  const picker = element("input");
  picker.type = "file";
  picker.accept = ".csv,text/csv";
  picker.setAttribute("aria-label", "选择账单 CSV");
  const stage = element("button", "预览账单");
  const status = element("p");
  status.setAttribute("role", "status");
  const content = element("section");
  panel.append(summary, instructions, picker, stage, status, content);
  root.append(panel);

  function showError(code: number, detail?: string) {
    if (code === 401 && root.isConnected) { expired(); return; }
    status.textContent = detail || ({
      403: "当前成员没有记账权限。", 404: "空间或账单已不可访问。",
      409: "来源重复但内容有差异，或数据已更新。请核对来源并重试。",
      422: "请检查账单内容、账户及对方科目。"
    } as Record<number, string>)[code] || "操作失败，请重试。";
  }

  stage.addEventListener("click", async () => {
    const file = picker.files?.[0];
    if (!file) { status.textContent = "请先选择 UTF-8 CSV 账单。"; return; }
    if (file.size > 512 * 1024) { status.textContent = "文件超过 512 KiB。"; return; }
    stage.disabled = true;
    content.replaceChildren();
    status.textContent = "正在解析账单…";
    try {
      const body = new TextDecoder("utf-8", {fatal: true}).decode(await file.arrayBuffer());
      const {data, error, response} = await client.POST(base, {
        headers: {...auth, "Content-Type": "text/plain; charset=utf-8"}, params: {path: {space}},
        body, bodySerializer: value => value
      });
      if (!root.isConnected) return;
      if (!data) { showError(response.status, error && "detail" in error ? error.detail : undefined); return; }
      status.textContent = "";
      await renderBatch(data);
    } catch { if (root.isConnected) status.textContent = "无法读取账单，请检查 UTF-8 编码和服务连接。"; }
    finally { stage.disabled = false; }
  });

  async function renderBatch(batch: Batch) {
    content.replaceChildren(element("h3", "账单 " + batch.reference),
      element("p", batch.accountId + " · " + batch.from + " 至 " + batch.to + " · " + batch.rows.length + " 笔"));
    if (batch.receipts) {
      const created = batch.receipts.filter(row => row.created).length;
      content.append(element("p", "本批入账 " + created + " 笔，复用 " + (batch.receipts.length - created) + " 笔"));
      await reconcile(batch);
      return;
    }
    const {data: accounts, response} = await client.GET("/api/v1/spaces/{space}/accounts", {
      headers: auth, params: {path: {space}}
    });
    if (!root.isConnected) return;
    if (!accounts) { showError(response.status); return; }
    const form = element("form");
    const mapping = new Map<string, HTMLSelectElement>();
    for (const row of batch.rows) {
      const display = row.bookedOn + " · " + row.label + " · " + money(row.amountFen) + " · " + row.externalId;
      const label = element("label", (row.counterAccountId ? "对方科目 " : "补选科目 ") + display);
      const select = element("select");
      select.required = true;
      const placeholder = element("option", "请选择对方科目");
      placeholder.value = "";
      select.append(placeholder);
      for (const account of accounts.filter(a => a.id !== batch.accountId)) {
        const option = element("option", account.label);
        option.value = account.id;
        select.append(option);
      }
      select.value = row.counterAccountId ?? "";
      if (select.selectedIndex === -1) select.selectedIndex = 0;
      label.append(select);
      form.append(label);
      mapping.set(row.externalId, select);
    }
    const confirm = element("button", "确认入账");
    form.append(confirm);
    form.addEventListener("submit", async ev => {
      ev.preventDefault();
      confirm.disabled = stage.disabled = true;
      try {
        const {data, response} = await client.POST("/api/v1/spaces/{space}/statements/{id}/confirm", {
          headers: auth, params: {path: {space, id: batch.id}},
          body: {accounts: Object.fromEntries([...mapping].map(([key, input]) => [key, input.value]))}
        });
        if (!root.isConnected) return;
        if (!data) { showError(response.status); return; }
        status.textContent = "";
        refreshReport();
        await renderBatch(data);
      } catch { if (root.isConnected) showError(0); }
      finally { confirm.disabled = stage.disabled = false; }
    });
    content.append(form);
  }

  async function reconcile(batch: Batch) {
    const {data, response} = await client.GET("/api/v1/spaces/{space}/statements/{id}/reconciliation", {
      headers: auth, params: {path: {space, id: batch.id}}
    });
    if (!root.isConnected) return;
    if (!data) { showError(response.status); return; }
    renderResult(data, batch);
  }

  function renderResult(result: Result, batch: Batch) {
    content.querySelector(".statement-result")?.remove();
    const output = element("section");
    output.className = "statement-result";
    const titles = {MATCHED: "对账一致", DIFFERENCE: "发现对账差异", OPENING_UNKNOWN: "账本期初待核对"};
    const refresh = element("button", "重新核对账单");
    output.append(element("h4", titles[result.status]), element("p", "账单期末 " + money(result.statementClosingFen)));
    if (result.ledgerClosingFen !== null && result.differenceFen !== null) {
      output.append(element("p", "账本期末 " + money(result.ledgerClosingFen) + " · 差额 " + money(result.differenceFen)));
    }
    if (result.openingDifferenceFen && result.openingDifferenceFen !== "0")
      output.append(element("p", "期初差额 " + money(result.openingDifferenceFen)));
    if (result.statementArithmeticDifferenceFen !== "0")
      output.append(element("p", "账单期初加流水与账单期末差额 " + money(result.statementArithmeticDifferenceFen)));
    if (result.otherCount)
      output.append(element("p", "账单未包含的账本流水 " + result.otherCount + " 笔"
        + (result.otherCount > result.otherEvents.length ? "（显示前 100 笔）" : "")));
    const detail = element("div");
    for (const item of result.otherEvents) {
      const button = element("button", item.bookedOn + " · " + item.label + " · " + money(item.amountFen));
      button.className = "contribution";
      button.addEventListener("click", async () => {
        try {
          const {data, response} = await client.GET("/api/v1/spaces/{space}/events", {
            headers: auth, params: {path: {space}, query: {eventId: item.eventId, version: result.version}}
          });
          if (!detail.isConnected) return;
          if (!data) { showError(response.status); return; }
          detail.replaceChildren(element("p", "来源 " + data.sourceRef),
            ...data.postings.map(line => element("p", line.accountId + " · " + money(line.amountFen))));
        } catch { if (detail.isConnected) showError(0); }
      });
      output.append(button);
    }
    refresh.addEventListener("click", async () => {
      refresh.disabled = stage.disabled = true;
      try { await reconcile(batch); }
      catch { if (output.isConnected) showError(0); }
      finally { refresh.disabled = stage.disabled = false; }
    });
    output.append(detail, refresh);
    content.append(output);
  }
}
