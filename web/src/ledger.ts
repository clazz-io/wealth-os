import { money } from "./money";
import { addStatementImport, addChannelEvidence } from "./statements";
import { entryTools, reversal } from "./finance";
import type { Client } from "openapi-fetch";
import type { components, paths } from "./api";

type Report = components["schemas"]["Report"];
type Metric = components["schemas"]["Metric"] | "account";
const labels: Record<Metric,string> = {
  net_worth:"账面净资产", liquid_assets:"生活流动资金", consumption:"期间净消费",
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
export class LedgerView {
  private sequence = 0;
  private journalSequence = 0;
  private names = new Map<string,string>();
  constructor(private readonly root: HTMLElement, private readonly client: Client<paths>,
              private readonly space: string, private readonly headers: Record<string,string>,
              private readonly expired: () => void, private readonly changed: () => void = ()=>{},
              private readonly canPost=true, private readonly headline:HTMLElement=root) {}

  refresh() {
    this.changed();
    return this.load();
  }

  private get controls() {
    return {client:this.client,space:this.space,headers:this.headers,expired:this.expired,
            refresh:()=>void this.refresh()};
  }

  private active(sequence: number) {
    return this.root.isConnected && sequence === this.sequence;
  }
  private error(status: number) {
    if (!this.root.isConnected) return;
    if (status === 401) { this.expired(); return; }
    const text = status === 409 ? "账本已更新，请重新读取总览。" :
      status === 404 ? "此空间或凭证已不可访问。" : "读取失败，请重试。";
    this.headline.replaceChildren();
    this.root.replaceChildren(node("p",text),action("重新读取总览",() => void this.load()));
  }

  async load(period?: {from:string; to:string}) {
    const seq = ++this.sequence;
    this.headline.replaceChildren();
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
    const categories=node("div"); categories.className="balances";
    const trace=node("section"); trace.className="finance-trace"; trace.setAttribute("aria-live","polite");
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
      const balance=["ASSET","LIABILITY"].includes(account.accountClass);
      const inverted=["LIABILITY","INCOME","EQUITY"].includes(account.accountClass);
      const amount=!inverted || account.signedFen===null?account.signedFen:String(-BigInt(account.signedFen));
      const button=picker(account.name,amount,"account",account.id,account.openingKnown?"":"期初余额待核对");
      const kind:Record<string,string>={ASSET:"资产",LIABILITY:"负债",EQUITY:"权益",INCOME:"收入",EXPENSE:"支出"};
      button.append(node("small",kind[account.accountClass]+(account.group==="CAPITAL"?"":" · "+account.id)));
      (balance?accounts:categories).append(button);
    }
    const tools=this.canPost?entryTools(report,this.controls,id=>void this.event(report,id,trace)):
      node("p","当前身份仅可查看，不能记账或导入。");
    if(!report.accounts.length) {
      this.root.replaceChildren();
      this.headline.replaceChildren(node("h2","建立第一份账本"),
        node("p","先添加银行、钱包或信用卡，再核对期初。添加至少一种收支类别后即可开始记账。"),tools);
      return;
    }
    const book=node("section");
    const cover=node("div"); cover.className="totals finance-cover";
    const net=totals.firstElementChild!;
    net.append(node("small","截至 "+report.to+" · 账本 v"+report.version+" · 证券按账面价值列示"));
    cover.append(net);
    const period=node("details");
    period.append(node("summary",report.from+" 至 "+report.to),form);
    this.headline.replaceChildren(cover,period,tools);
    if(this.headline!==this.root) this.root.replaceChildren();
    this.root.append(node("h2","期间收支与资金分布"),totals);
    if(accounts.childElementCount) this.root.append(node("h2","账户与负债"),
      node("p","截至 "+report.to+" · 资产与欠款按各自余额显示"),accounts);
    if(categories.childElementCount) this.root.append(node("h2","收支与权益科目"),
      node("p","截至 "+report.to+" 的累计余额。明细保留原始借贷方向。"),categories);
    this.root.append(book,trace);
    void this.journal(report,book,trace);
  }

  private async journal(report:Report,book:HTMLElement,trace:HTMLElement,offset=0,category?:string) {
    const seq=++this.journalSequence;
    try {
      const {data,response}=await this.client.GET("/api/v1/spaces/{space}/journal",{
        headers:this.headers,params:{path:{space:this.space},query:{
          from:report.from,to:report.to,version:report.version,offset,category}}
      });
      if(!book.isConnected || this.journalSequence!==seq) return;
      if(!data) { this.error(response.status); return; }
      if(offset===0) {
        book.replaceChildren(node("h2","期间消费与流水"));
        const tags=node("div"); tags.className="finance-category";
        if(category) tags.append(action("全部流水",()=>void this.journal(report,book,trace)));
        for(const row of data.categories) {
          const name=this.names.get(row.accountId)??row.accountId;
          tags.append(action(name+" "+money(row.amountFen),
            ()=>void this.journal(report,book,trace,0,row.accountId)));
        }
        book.append(tags,node("p",(category?(this.names.get(category)??category)+" · ":"")+"凭证金额按借方合计显示"));
      }
      book.querySelector(".more")?.remove();
      if(!data.items.length && offset===0) book.append(node("p","本期间暂无流水。"));
      for(const row of data.items) {
        const btn=action("",()=>void this.event(report,row.eventId,trace));
        btn.className="journal-item";
        const text=node("span",row.label);
        const suffix=row.kind==="REVERSAL"?" · 冲销":row.kind==="OPENING"?" · 期初":"";
        text.append(node("small",row.bookedOn+suffix));
        btn.append(text,node("strong",money(row.amountFen)));
        btn.setAttribute("aria-label","查看流水 "+row.bookedOn+" · "+row.label);
        btn.setAttribute("aria-description",money(row.amountFen));
        book.append(btn);
      }
      if(data.hasMore) {
        const more=action("更多流水",()=>void this.journal(report,book,trace,offset+data.items.length,category));
        more.className="more";
        book.append(more);
      }
    } catch { if(book.isConnected && this.journalSequence===seq) this.error(0); }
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
      const cls=report.accounts.find(a=>a.id===accountId)?.accountClass;
      const invert=cls && ["LIABILITY","INCOME","EQUITY"].includes(cls);
      for (const row of data.items) {
        const value=invert?String(-BigInt(row.amountFen)):row.amountFen;
        const btn=action(row.bookedOn+" · "+row.label+"  "+money(value),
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
      article.append(node("p","凭证 ID "+data.id));
      if(this.canPost && data.kind==="JOURNAL" && !data.reversedBy) reversal(article,data.id,data.bookedOn,this.controls);
      trace.append(article);
      article.scrollIntoView({block:"start"});
      const records=await this.client.GET("/api/v1/spaces/{space}/observations",{
        headers:this.headers,params:{path:{space:this.space},query:{eventId,version:report.version}}
      });
      if(!this.active(seq) || !article.isConnected) return;
      if(!records.data) { this.error(records.response.status); return; }
      for(const row of records.data) {
        article.append(node("p",row.provider+" · 账单 "+row.reference+" · "+row.externalId+" · "+
          row.label+" "+money(row.amountFen)+(row.reason?" · "+row.reason:"")));
        if(row.priorEventId) {
          const next=row.eventId===eventId?row.priorEventId:row.eventId;
          article.append(action(row.eventId===eventId?"修订前凭证":"替代凭证",()=>void this.event(report,next,trace)));
        }
      }
    } catch { if (this.active(seq)) this.error(0); }
  }
}

export async function mountFinance(root:HTMLElement,client:Client<paths>,space:string,
                                   headers:Record<string,string>,expired:()=>void,changed:()=>void=()=>{},canPost=true) {
  const ledger=node("section"),statements=node("section");
  ledger.className="finance-report";
  statements.className="finance-sources";
  const heading=node("section");
  heading.className="finance-heading";
  root.replaceChildren(heading,statements,ledger);
  const report=new LedgerView(ledger,client,space,headers,expired,changed,canPost,heading);
  if(canPost) {
    addStatementImport(statements,client,space,headers,()=>void report.refresh(),expired);
    addChannelEvidence(statements,client,space,headers,()=>void report.refresh(),expired);
  }
  await report.load();
}
