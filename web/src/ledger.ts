import type { Client } from "openapi-fetch";
import type { components, paths } from "./api";

type Report = components["schemas"]["Report"];
type Metric = components["schemas"]["Metric"] | "account";
const labels: Record<Metric,string> = {
  net_worth:"净资产", liquid_assets:"生活流动资金", consumption:"期间净消费",
  credit_consumption:"信用卡净消费", income:"收入", financial_fees:"财务费用",
  liquid_change_excluding_opening:"流动资金变化（剔除期初）", investment_assets:"投资资产",
  liabilities:"负债", surplus:"期间结余", account:"账户余额"
};
function node<K extends keyof HTMLElementTagNameMap>(tag: K, text = "") {
  const element = document.createElement(tag);
  element.textContent = text;
  return element;
}
function action(label: string, click: () => void) {
  const btn = node("button", label);
  btn.type = "button";
  btn.addEventListener("click", click);
  return btn;
}
function money(value: string) {
  const signed = BigInt(value);
  const magnitude = signed < 0n ? -signed : signed;
  return (signed < 0n ? "−¥" : "¥") + (magnitude / 100n).toLocaleString("zh-CN") +
    "." + String(magnitude % 100n).padStart(2,"0");
}

export class LedgerView {
  private sequence = 0;
  private names = new Map<string,string>();
  constructor(private readonly root: HTMLElement, private readonly client: Client<paths>,
              private readonly space: string, private readonly headers: Record<string,string>,
              private readonly expired: () => void) {}

  private active(sequence: number) {
    return this.root.isConnected && sequence === this.sequence;
  }
  private error(status: number) {
    if (!this.root.isConnected) return;
    if (status === 401) { this.expired(); return; }
    const text = status === 409 ? "账本已更新，请重新读取总览。" :
      status === 404 ? "此空间或凭证已不可访问。" : "读取失败，请重试。";
    this.root.replaceChildren(node("p",text),action("重新读取总览",() => void this.load()));
  }

  async load(period?: {from:string; to:string}) {
    const seq = ++this.sequence;
    this.root.replaceChildren(node("p","正在读取账本…"));
    try {
      const {data,response} = await this.client.GET("/api/v1/spaces/{space}/report", {
        headers:this.headers, params:{path:{space:this.space},query:period}
      });
      if (!this.active(seq)) return;
      if (!data) { this.error(response.status); return; }
      this.render(data);
    } catch { if (this.active(seq)) this.error(0); }
  }

  private render(report: Report) {
    const form=node("form"); form.className="dates";
    const dates=[["起始日",report.from],["结束日",report.to]].map(([name,value]) => {
      const label=node("label",name), input=node("input");
      input.type="date"; input.value=value; input.required=true; label.append(input); form.append(label);
      return input;
    });
    const submit=node("button","查看"); form.append(submit);
    form.addEventListener("submit", e => {
      e.preventDefault();
      dates[1].setCustomValidity(dates[1].value < dates[0].value ? "结束日应大于或等于起始日" : "");
      if (form.reportValidity()) void this.load({from:dates[0].value,to:dates[1].value});
    });
    dates.forEach(input => input.addEventListener("input",() => dates[1].setCustomValidity("")));
    const totals=node("div"); totals.className="totals";
    const accounts=node("div"); accounts.className="balances";
    const trace=node("section"); trace.setAttribute("aria-live","polite");
    const picker=(title:string, value:string|null, metric:Metric, account?:string, gap="") => {
      const button=action("",() => void this.evidence(report,metric,trace,title,account));
      button.className="ledger-item";
      button.append(node("span",title),node("strong",value === null ? "资料待补全" : money(value)));
      if (gap) button.append(node("small",gap));
      return button;
    };
    for (const total of report.metrics) {
      totals.append(picker(labels[total.metric],total.amountFen,total.metric,undefined,
        total.gaps.length ? "待核对：" + total.gaps.join("、") : ""));
    }
    this.names=new Map(report.accounts.map(a=>[a.id,a.name]));
    for (const account of report.accounts) {
      accounts.append(picker(account.name,account.signedFen,"account",account.id,
        account.openingKnown ? "" : "期初余额待核对"));
    }
    this.root.replaceChildren(node("h2","财务总览"),form,totals,node("h2","账户余额"),
      node("p","截至 "+report.to+" · 借方为正，贷方为负"),accounts,trace);
  }

  private async evidence(report:Report,metric:Metric,trace:HTMLElement,title:string,accountId?:string,offset=0) {
    const seq=++this.sequence;
    if (offset===0) trace.replaceChildren(node("h2",title+" · 贡献明细"));
    try {
      const {data,response}=await this.client.GET("/api/v1/spaces/{space}/evidence",{
        headers:this.headers,params:{path:{space:this.space},query:{
          metric,accountId,from:report.from,to:report.to,version:report.version,offset}}
      });
      if (!this.active(seq)) return;
      if (!data) { this.error(response.status); return; }
      trace.querySelector(".more")?.remove();
      if (!data.items.length && !offset) trace.append(node("p","账本中暂无贡献明细。"));
      for (const row of data.items) {
        const btn=action(row.bookedOn+" · "+row.label+"  "+money(row.amountFen),
          () => void this.event(report,row.eventId,trace));
        btn.className="contribution"; trace.append(btn);
      }
      if (data.hasMore) {
        const more=action("加载更多",()=>void this.evidence(report,metric,trace,title,accountId,offset+data.items.length));
        more.className="more"; trace.append(more);
      }
      if (!offset) trace.scrollIntoView({block:"start"});
    } catch { if (this.active(seq)) this.error(0); }
  }

  private async event(report:Report,eventId:string,trace:HTMLElement) {
    const seq=++this.sequence;
    try {
      const {data,response}=await this.client.GET("/api/v1/spaces/{space}/events",{
        headers:this.headers,params:{path:{space:this.space},query:{eventId,version:report.version}}
      });
      if (!this.active(seq)) return;
      if (!data) { this.error(response.status); return; }
      trace.querySelector("article")?.remove();
      const article=node("article"); article.append(node("h3",data.label),
        node("p",data.bookedOn+" · 来源 "+data.sourceRef));
      const list=node("ul");
      for (const line of data.postings) {
        const amount=BigInt(line.amountFen);
        list.append(node("li",(this.names.get(line.accountId) ?? line.accountId)+" · "+
          (amount<0n ? "贷方 " : "借方 ")+money((amount<0n ? -amount : amount).toString())));
      }
      article.append(list);
      for (const [id,label] of [[data.reversesId,"查看原凭证"],[data.reversedBy,"查看冲销凭证"]]) {
        if (id && label) article.append(action(label,()=>void this.event(report,id,trace)));
      }
      trace.append(article); article.scrollIntoView({block:"start"});
    } catch { if (this.active(seq)) this.error(0); }
  }
}
