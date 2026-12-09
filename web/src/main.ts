import { addStatementImport } from "./statements";
import { LedgerView } from "./ledger";
import createClient from "openapi-fetch";
import type { paths } from "./api";

const client = createClient<paths>({baseUrl: window.location.origin, cache: "no-store"});
const byId = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
const login = byId<HTMLFormElement>("login");
const field = byId<HTMLInputElement>("token");
const workspace = byId("workspace");
const spaces = byId("spaces");
const detail = byId("detail");
const ledger = byId("ledger");
const message = byId("message");
let session = "";
let generation = 0;

function signOut() {
  generation++;
  session = "";
  field.value = "";
  workspace.hidden = true;
  login.hidden = false;
  spaces.replaceChildren();
  detail.textContent = "";
  ledger.replaceChildren();
  message.textContent = "";
}

login.addEventListener("submit", async event => {
  event.preventDefault();
  const current = ++generation;
  const value = field.value.trim();
  field.value = "";
  const headers = {Authorization: "Bearer " + value};
  try {
    const { data, response } = await client.GET("/api/v1/spaces", {headers});
    if (generation !== current) return;
    if (!data) {
      message.textContent = response.status === 401 ? "令牌无效或已过期。" : "暂时无法读取空间。";
      return;
    }
    session = value;
    spaces.replaceChildren();
    for (const space of data) {
      const button = document.createElement("button");
      button.textContent = space.name;
      button.addEventListener("click", () => void openSpace(space.id));
      spaces.append(button);
    }
    message.textContent = data.length ? "" : "此身份暂无可访问的空间。";
    login.hidden = true;
    workspace.hidden = false;
  } catch {
    if (generation === current) message.textContent = "连接失败，请检查服务。";
  }
});

async function openSpace(id: string) {
  ledger.replaceChildren();
  detail.textContent = "";
  const current = ++generation;
  try {
    const { data, response } = await client.GET("/api/v1/spaces/{id}", {
      params: {path: {id}}, headers: {Authorization: "Bearer " + session}
    });
    if (current !== generation) return;
    if (response.status === 401) { signOut(); message.textContent = "请重新输入令牌。"; return; }
    detail.textContent = data ? data.name + " · " + (data.kind === "FAMILY" ? "家庭空间" : "个人空间") : "该空间暂不可访问。";
    if (data) {
      const panel = document.createElement("section");
      const headers = {Authorization: "Bearer " + session};
      const expired = () => { signOut(); message.textContent = "请重新输入令牌。"; };
      const report = new LedgerView(panel, client, id, headers, expired);
      const statements = document.createElement("section");
      ledger.append(statements, panel);
      addStatementImport(statements, client, id, headers, () => void report.load(), expired);
      await report.load();
    }
  } catch {
    if (current === generation) detail.textContent = "读取失败，请重试。";
  }
}
byId("logout").addEventListener("click", signOut);
window.addEventListener("pagehide", signOut);
client.GET("/health/ready").then(({data}) => {
  byId("health").textContent = data?.status === "UP" ? "服务就绪" : "服务未就绪";
}).catch(() => { byId("health").textContent = "服务未连接"; });
