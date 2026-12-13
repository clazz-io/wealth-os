import type { Client } from "openapi-fetch";
import type { components, paths } from "./api";
import { money } from "./money";
import "./finance.css";

type Report = components["schemas"]["Report"];
type Balance = Report["accounts"][number];
type Ui = {
  client: Client<paths>; space: string; headers: Record<string,string>;
  refresh: () => void; expired: () => void;
};
type Option = [string,string];
const groups = {
  LIQUID:"银行或钱包", CREDIT_CARD:"信用卡", DEBT:"其他借款", INVESTMENT:"证券资金",
  OTHER_ASSET:"其他资产", REVENUE:"收入类别", CONSUMPTION:"支出类别", FINANCE_FEE:"财务费用"
};
const localDay = () => new Intl.DateTimeFormat("sv-SE",{timeZone:"Asia/Shanghai"}).format(new Date());

function el<K extends keyof HTMLElementTagNameMap>(tag:K, text="") {
  const element=document.createElement(tag);
  element.textContent=text;
  return element;
}

function field(form:HTMLElement,title:string,value="",type="text") {
  const label=el("label",title);
  const input=el("input");
  input.type=type;
  input.value=value;
  input.required=true;
  input.autocomplete="off";
  label.append(input);
  form.append(label);
  return input;
}

function yuan(form:HTMLElement,title:string,signed=false) {
  const input=field(form,title);
  input.inputMode="decimal";
  input.pattern=(signed?"-?":"")+"[0-9]{1,17}([.][0-9]{1,2})?";
  input.title="请填写人民币元，最多两位小数";
  return input;
}

function fen(text:string) {
  const [whole,fraction=""]=text.replace(/^-/,"").split(".");
  return BigInt(whole+fraction.padEnd(2,"0"))*(text.startsWith("-")?-1n:1n);
}

function options(select:HTMLSelectElement,choices:Option[]) {
  select.replaceChildren();
  const prompt=el("option",choices.length?"请选择":"请先建立相应账户或类别");
  prompt.value="";
  select.append(prompt);
  for(const [value,text] of choices) {
    const opt=el("option",text);
    opt.value=value;
    select.append(opt);
  }
}

function choice(form:HTMLElement,title:string,choices:Option[]) {
  const label=el("label",title),select=el("select");
  select.required=true;
  select.setAttribute("aria-label",title);
  options(select,choices);
  label.append(select);
  form.append(label);
  return select;
}

function section(parent:HTMLElement,title:string,open=false) {
  const details=el("details");
  details.className="finance-action";
  details.open=open;
  details.append(el("summary",title));
  parent.append(details);
  return details;
}

const message:Record<number,string>={
  403:"当前成员只可查看，请联系空间管理员。",
  404:"没有访问权限，或所选资料已不可用。",
  409:"账本版本或来源有冲突。请刷新后核对原记录。",
  422:"请核对日期、金额与账户。期初不能晚于首笔日常流水。"
};

function submit(form:HTMLFormElement,ui:Ui,title:string,send:()=>Promise<Response>) {
  const button=el("button",title);
  const result=el("small");
  result.setAttribute("role","status");
  form.append(button,result);
  form.addEventListener("submit",async event=>{
    event.preventDefault();
    if(button.disabled || !form.isConnected) return;
    button.disabled=true;
    result.textContent="正在提交…";
    try {
      const response=await send();
      if(!form.isConnected) return;
      if(response.status===401) { ui.expired(); return; }
      if(response.ok) { ui.refresh(); return; }
      result.textContent=message[response.status] ?? "请检查输入并重试。";
    } catch {
      result.textContent="操作未确认，请核对流水后再试。";
    } finally {button.disabled=false;}
  });
}

export function entryTools(report:Report,ui:Ui,inspect:(id:string)=>void) {
  const area=el("section");
  area.className="finance-tools";
  const {client,space,headers}=ui;
  const params={path:{space}};
  const create=section(area,"新建账户或分类",report.accounts.length===0);
  const register=el("form");
  const group=choice(register,"用途",Object.entries(groups));
  const label=field(register,"名称");
  label.maxLength=100;
  const id=field(register,"唯一编号");
  id.pattern="[A-Za-z0-9_\\-]{1,64}";
  id.placeholder="英文、数字、下划线或短横线";
  register.append(el("small","建立账户后请确认期初余额。未确认时，依赖该余额的指标会标记缺口。"));
  create.append(register);
  submit(register,ui,"创建",async()=> (await client.POST("/api/v1/spaces/{space}/accounts",{
    headers,params,body:{id:id.value,label:label.value.trim(),group:group.value as keyof typeof groups}
  })).response);

  const balances=report.accounts.filter(a=>["ASSET","LIABILITY"].includes(a.accountClass));
  const option=(a:Balance):Option=>[a.id,a.name+" · "+a.id];
  if(!balances.length) return area;
  const openingPanel=section(area,"确认或修订期初",balances.some(a=>!a.openingKnown));
  const declaration=el("form");
  const account=choice(declaration,"期初账户",balances.map(option));
  const day=field(declaration,"期初日",report.from,"date");
  const amount=yuan(declaration,"期初金额（元）",true);
  const reason=field(declaration,"核对依据");
  reason.maxLength=160;
  const history=el("section");
  openingPanel.append(el("p","资产余额与所欠金额均填正数，余额为零请填 0。更正会追加调整记录。"),declaration,history);
  let seq=0;
  async function loadHistory() {
    const request=++seq;
    history.replaceChildren();
    if(!account.value) return;
    try {
      const {data,response}=await client.GET("/api/v1/spaces/{space}/openings",{
        headers,params:{path:{space},query:{accountId:account.value}}
      });
      if(!history.isConnected || request!==seq) return;
      if(response.status===401) { ui.expired(); return; }
      if(!data) { history.append(el("p","期初修订记录暂不可用。")); return; }
      const liability=balances.find(a=>a.id===account.value)?.accountClass==="LIABILITY";
      const display=(raw:string)=>money((BigInt(raw)*(liability?-1n:1n)).toString());
      for(const item of data) {
        const before=item.previousFen===null?"待确认":item.previousOn+" "+display(item.previousFen);
        history.append(el("p",before+" → "+item.openingOn+" "+display(item.openingFen)+" · "+item.reason));
        for(const event of item.eventIds) {
          const show=el("button","查看调整凭证");
          show.addEventListener("click",()=>inspect(event));
          history.append(show);
        }
      }
    } catch { if(request===seq) history.append(el("p","期初修订记录读取失败。")); }
  }
  account.addEventListener("change",()=>void loadHistory());
  account.value=balances.find(a=>!a.openingKnown)?.id??"";
  if(account.value) void loadHistory();
  const commandId=crypto.randomUUID();
  submit(declaration,ui,"确认期初",async()=>{
    const liability=balances.find(a=>a.id===account.value)?.accountClass==="LIABILITY";
    return (await client.POST("/api/v1/spaces/{space}/openings",{headers,params,body:{
      commandId,accountId:account.value,openingOn:day.value,reason:reason.value.trim(),version:report.version,
      openingFen:(fen(amount.value)*(liability?-1n:1n)).toString()
    }})).response;
  });

  const add=section(area,"记一笔");
  area.prepend(add);
  const form=el("form");
  add.append(form);
  const type=choice(form,"业务类型",[["spend","支出"],["refund","退款"],["income","收入"],["transfer","转账、还款或证券划拨"]]);
  const booked=field(form,"发生日期",localDay(),"date");
  const origin=choice(form,"资金账户",balances.map(option));
  const other=choice(form,"类别或转入账户",[]);
  const targetOptions=()=>{
    const choices=type.value==="transfer"?balances.filter(a=>a.id!==origin.value):
        report.accounts.filter(a=>a.accountClass===(type.value==="income"?"INCOME":"EXPENSE"));
    options(other,choices.map(option));
  };
  origin.addEventListener("change",targetOptions);
  type.addEventListener("change",targetOptions);
  const amountField=yuan(form,"金额（元）");
  const summary=field(form,"用途说明");
  summary.maxLength=120;
  const ref="manual/"+crypto.randomUUID();
  submit(form,ui,"确认记账",async()=>{
    const movement=fen(amountField.value)*(["income","refund"].includes(type.value)?1n:-1n);
    return (await client.POST("/api/v1/spaces/{space}/events",{headers,params,body:{
      sourceRef:ref,kind:"JOURNAL",bookedOn:booked.value,label:summary.value.trim(),
      postings:[{accountId:origin.value,amountFen:String(movement)},{accountId:other.value,amountFen:String(-movement)}]
    }})).response;
  });
  return area;
}

export function reversal(parent:HTMLElement,id:string,bookedOn:string,ui:Ui) {
  const details=section(parent,"发起冲销");
  details.append(el("p","原凭证将保留，确认后追加等额反向分录。"));
  const form=el("form");
  const date=field(form,"冲销日期",bookedOn,"date");
  date.min=bookedOn;
  const reason=field(form,"冲销原因");
  reason.maxLength=120;
  details.append(form);
  const sourceRef="undo/"+crypto.randomUUID();
  submit(form,ui,"确认冲销",async()=> (await ui.client.POST("/api/v1/spaces/{space}/reversals",{
    headers:ui.headers,params:{path:{space:ui.space}},
    body:{originalId:id,bookedOn:date.value,label:reason.value.trim(),sourceRef}
  })).response);
}
