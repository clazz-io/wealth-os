import type {Client} from "openapi-fetch";
import type {components,paths} from "./api";
import {money} from "./money";

type S=components["schemas"];
export type Context={root:HTMLElement;v:S["Wealth"];client:Client<paths>;signal:AbortSignal;path:{space:string};
 headers:Record<string,string>;go:(i:number)=>void;refresh:()=>Promise<void>;expired:()=>void};
export function el<K extends keyof HTMLElementTagNameMap>(tag:K,text="",css=""){
  const e=document.createElement(tag);
  e.textContent=text; e.className=css; return e;
}
export function action(label:string,click:()=>void,css=""){
  const b=el("button",label,css); b.type="button"; b.onclick=click; return b;
}
export function pair(label:string,value:string){
  const row=el("div","","pair");row.append(el("span",label),el("b",value));return row;
}
function block(label:string,...children:HTMLElement[]){
  const section=el("section","","block");section.append(el("h2",label),...children);return section;
}
function fold(label:string,...children:HTMLElement[]){
  const panel=el("details");panel.append(el("summary",label),...children);return panel;
}
function grid(...items:HTMLElement[]){const row=el("div","","grid");row.append(...items);return row;}
function note(text:string){return el("p",text,"muted");}
function input(root:HTMLElement,label:string,value="",type="text"){
  const box=el("label",label),field=el("input");
  field.setAttribute("aria-label",label);field.type=type;field.value=value;field.required=true;
  box.append(field);root.append(box);return field;
}
function select(root:HTMLElement,label:string,items:string[],initial=""){
  const box=el("label",label),field=el("select");
  field.setAttribute("aria-label",label);
  for(const item of new Set(items)) field.add(new Option(item,item));
  if(initial)field.value=initial;
  box.append(field);root.append(box);return field;
}
export function amount(value?:string|null){return value==null?"待补全":money(value);}
function original(value:string|null|undefined,ccy:string){return value==null?"待补全":money(value).replace("¥",ccy+" ");}
function metric(v:S["Wealth"],key:string) {return v.ledger.report.metrics.find(m=>m.metric===key)?.amountFen;}
function check(ctx:Context,response:Response) {
  if(response.status===401||response.status===404) ctx.expired();
  if(!response.ok) throw Error(({403:"需使用可写身份",409:"版本已变化或来源冲突",413:"快照超过容量",422:"请核对签名、账户范围和金额",429:"请求较多，请稍后再试"} as Record<number,string>)[response.status]||"请检查输入后重试");
}
function run(label:string,msg:HTMLElement,fn:()=>Promise<void>){
  const b=action(label,async()=>{
    b.disabled=true;msg.textContent="处理中…";
    try{await fn();}
    catch(e){msg.textContent=e instanceof TypeError?"连接失败，请重试":String(e).replace(/^Error: /,"");}
    finally{b.disabled=false;}
  });return b;
}
const svgNS="http://www.w3.org/2000/svg";
function vector(tag:string,attrs:Record<string,string>){
  const node=document.createElementNS(svgNS,tag);
  for(const [k,v] of Object.entries(attrs))node.setAttribute(k,v);
  return node;
}
function plot(points:S["Point"][]){
  const rows=points.slice(-32);
  if(rows.length<2||rows.some(p=>p.netFen==null))return note("等待连续可比的估值记录");
  const series=rows.map(p=>BigInt(p.netFen!)),lo=series.reduce((a,b)=>a<b?a:b),hi=series.reduce((a,b)=>a>b?a:b);
  const svg=vector("svg",{viewBox:"0 0 500 124",preserveAspectRatio:"none","aria-label":"按财富版本排列的净值趋势"});
  const path=series.map((n,i)=>(i?"L":"M")+(i*500/(series.length-1))+" "+(hi===lo?62:110-Number((n-lo)*100n/(hi-lo)))).join(" ");
  svg.append(vector("path",{d:path+" L500 124 H0Z",fill:"#91d8bd","fill-opacity":"0.10"}),
    vector("path",{d:path,fill:"none",stroke:"#99d9c4","stroke-width":"3","stroke-linejoin":"round","vector-effect":"non-scaling-stroke"}));
  return svg;
}
function compact(n?:string|null,sign=false) {
  if(n==null)return "待核对";
  const v=BigInt(n),abs=v<0n?-v:v;
  const prefix=v<0n?"−":sign&&v>0n?"+":"";
  if(abs<1000000n)return prefix+money(String(abs)).slice(1);
  const x=(abs+5000n)/10000n;
  return prefix+String(x/100n)+"."+String(x%100n).padStart(2,"0")+" 万";
}
function signed(n?:string|null) {
  if(n==null)return "待核对";
  return (BigInt(n)>0n?"+":"")+amount(n).replace("¥","").replace(/\.00$/,"");
}
export function overview(ctx:Context) {
  const {v,root,go}=ctx,r=v.ledger.report,a=v.attribution;
  const heading=el("div","","overview-title"),left=el("div");
  const brand=el("span","WEALTH OS");
  if(v.demo)brand.dataset.demo="";
  left.append(brand,el("h1","财富总览"));
  let hidden=sessionStorage.getItem("conceal")==="1";
  const eye=action("",()=>{hidden=!hidden;sessionStorage.setItem("conceal",hidden?"1":"0");paint();},"eye");
  function paint(){
    const show=(s:string)=>hidden?"••••":s;
    eye.setAttribute("aria-label",hidden?"显示金额":"隐藏金额");
    const icon=vector("svg",{viewBox:"0 0 24 24",fill:"none",stroke:"currentColor","stroke-width":"1.8"});
    icon.append(vector("path",{d:"M2 12Q12 -3 22 12Q12 27 2 12Z"}),vector("circle",{cx:"12",cy:"12",r:"3.2"}));
    if(hidden)icon.append(vector("path",{d:"M2 2L22 22"}));
    eye.replaceChildren(icon);heading.replaceChildren(left,eye);
    function explain(title:string,rows:HTMLElement[]) {
      if(hidden)return;
      const panel=el("dialog","","sources");
      panel.setAttribute("aria-label",title);
      const close=action("关闭",()=>panel.close(),"text");
      panel.append(close,el("h2",title),note(a.month+" · 财富 v"+v.version+" · CNY"),...rows);
      panel.addEventListener("close",()=>panel.remove());
      root.append(panel);panel.showModal();
    }
    const values=()=>[
      pair("总资产",amount(v.assetsFen)),pair("总负债",amount(v.debtFen)),
      pair("家庭账面净资产",amount(metric(v,"net_worth"))),
      pair("扣除已覆盖账面净额",amount(v.bookCoveredFen)),
      ...v.coverage.map(c=>pair(c.asset+(c.debt?" / "+c.debt:""),c.id+(c.transit?" · 在途":""))),
      ...(v.investment?.accounts||[]).map(ac=>pair("券商净值 · "+ac.name,amount(ac.netFen))),
      pair("综合净资产",amount(v.netFen)),...v.gaps.map(note),
      action("查家庭凭证",()=>go(1),"text"),action("查估值与汇率",()=>go(2),"text")];
    function changesFor(title:string) {
      const rows:HTMLElement[]=[pair("本月净资产变化",amount(a.changeFen)),pair("家庭收入结余",amount(a.surplusFen)),
        pair("扣除净入金与汇率后的损益",amount(a.profitFen)),pair("汇率变化",amount(a.fxFen))];
      if(title==="港股投资损益"||title==="美股投资损益"||title==="A 股投资损益"){
        const value=title==="港股投资损益"?a.hkFen:title==="美股投资损益"?a.usFen:a.cnFen;
        rows.unshift(pair("本月"+title,amount(value)));
      }
      if(a.otherFen!=="0")rows.push(pair("待核实差额",amount(a.otherFen)));
      if(a.profitFen==null)rows.push(note("需要上月末估值、连续快照、外部资金流和汇率依据。"));
      if(v.investment)rows.push(note(v.investment.producer+" · "+v.investment.snapshotId+" · "+v.investment.evidence));
      const date=new Intl.DateTimeFormat("sv-SE",{timeZone:"Asia/Shanghai"});
      for(const point of [...v.history].reverse()) {
        if(!point.investment || !date.format(new Date(point.asOf)).startsWith(a.month))continue;
        rows.push(fold("投资 v"+point.investment+" · "+point.asOf,
          pair("券商净值",amount(point.investmentFen)),pair("外部净流入",amount(point.flowFen)),
          pair("A 股投资损益",amount(point.cnFen)),pair("港股投资损益",amount(point.hkFen)),
          pair("美股投资损益",amount(point.usFen)),pair("汇率变化",amount(point.fxEffectFen))));
      }
      rows.push(action("查家庭凭证",()=>go(1),"text"),action("查持仓与汇率",()=>go(2),"text"));
      explain(title,rows);
    }
    const main=el("div","","wealth-top"),hero=action("",()=>explain("净资产计算依据",values()),"hero trend");
    hero.append(el("span",v.investment?"综合净资产 · CNY":"账面净资产 · CNY"),el("strong",show(amount(v.netFen))),
      el("span","本月净资产变化  "+show(a.changeFen==null?"待核对":signed(a.changeFen).replace(/^([+−]?)/,"$1¥")),"delta"));
    if(!hidden)hero.append(plot(v.history));
    const bridge=fold("查看金额来源与历史版本",...values(),
      ...v.history.slice(-32).map(p=>pair("v"+p.version+" · "+p.asOf,amount(p.netFen))));
    const kpis=el("div","","kpis");
    for(const [name,n,i] of [["总资产",v.assetsFen,1],["总负债",v.debtFen,1],["本月家庭结余",a.surplusFen,1],["本月投资损益",a.profitFen,2]] as const){
      const button=action("",()=>{
        if(hidden)return;
        if(i===2)changesFor(name);
        else if(name.includes("结余"))go(1);
        else explain(name+"与估值来源",values());
      },"kpi");
      button.append(el("span",name),el("b",show(compact(n,i===2||name.includes("结余")))));
      if(!hidden)button.title=amount(n);
      kpis.append(button);
    }
    main.append(hero,kpis);
    const region=el("div","","breakdown"),allocation=el("section"),chart=el("div","","donut");
    allocation.append(el("h2","全球资产分布"),chart);
    const ring=vector("svg",{viewBox:"0 0 124 124",role:"img","aria-label":"三市场资产占比"});
    const legend=el("div","","legend"),center=el("div","","center"),wrapper=el("div","","ring");
    const total=v.assetsFen==null?0n:BigInt(v.assetsFen);
    let cursor=0;
    const valid=total>0n && Object.values(v.allocation).every(n=>n!==null);
    ring.append(vector("circle",{cx:"62",cy:"62",r:"51",stroke:"#303735","stroke-width":"21",fill:"none"}));
    for(const [key,title,color] of [["cn","A 股","#45837e"],["hk","港股","#859fbe"],["us","美股","#c9aa74"],["other","其他现金及资产","#b3b9bd"]] as const) {
      const n=v.allocation[key];
      const pct=!valid||n==null?0:Number((BigInt(n)*10000n+total/2n)/total)/100;
      const row=action("",()=>{
        if(hidden)return;
        const rows:HTMLElement[]=[pair(title,amount(n)),pair("总资产",amount(v.assetsFen))];
        if(key==="other") {
          rows.push(note("总资产扣除三市场持仓市值，包含券商现金、家庭流动资产和其他账面资产。"),
            ...["cn","hk","us"].map((m,i)=>pair("扣除"+[" A 股","港股","美股"][i],
              amount(v.allocation[m as keyof S["Allocation"]]))),action("查家庭账户",()=>go(1),"text"));
        } else {
          for(const ac of v.investment?.accounts??[])for(const p of ac.positions) {
            const market=["SSE","SZSE","BSE"].includes(p.exchange)?"cn":p.exchange==="HKEX"?"hk":"us";
            if(key===market)rows.push(pair(ac.name+" · "+p.securityId,amount(p.marketFen)));
          }
        }
        rows.push(action("查券商与原币",()=>go(2),"text"));
        explain(title+"占比依据",rows);
      },"legend-item");
      const bullet=el("i","","slice-"+key);
      row.append(bullet,el("span",title),el("b",show(valid?pct.toFixed(1).replace(/\.0$/,"")+"%":"—")));
      if(!hidden)row.title=amount(n);
      legend.append(row);
      if(!hidden&&pct>0)ring.append(vector("circle",{cx:"62",cy:"62",r:"51",fill:"none",stroke:color,
        "stroke-width":"21",pathLength:"100","stroke-dasharray":pct+" "+(100-pct),"stroke-dashoffset":String(-cursor),transform:"rotate(-108 62 62)"}));
      cursor+=pct;
    }
    center.append(el("small","总资产"),el("b",show(compact(v.assetsFen))));
    wrapper.append(ring,center);chart.append(wrapper,legend);
    const changes=el("section","","attribution");
    changes.append(el("h2","本月净资产变化归因"));
    for(const [title,n] of [["家庭收入结余",a.surplusFen],["A 股投资损益",a.cnFen],["港股投资损益",a.hkFen],["美股投资损益",a.usFen],["汇率变化",a.fxFen],["待核实差额",a.otherFen]] as const){
      if(title==="待核实差额"&&(!n||n==="0"))continue;
      const row=action("",()=>{if(!hidden)title.startsWith("家庭")?go(1):changesFor(title);},"pair");
      row.append(el("span",title),el("b",show(signed(n)),hidden||!n?"":BigInt(n)>0n?"positive":BigInt(n)<0n?"negative":""));
      changes.append(row);
    }
    region.append(allocation,changes);
    root.replaceChildren(heading,main,region);
    if(!hidden) {
      const date=v.investment?new Date(v.investment.asOf).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false})+" · 北京时间":r.to;
      const tasks=block("待核对",...v.gaps.map(note));
      if(a.changeFen==null)tasks.append(note("缺上月末可比净值，月度变化待核对。"));
      if(a.profitFen==null)tasks.append(note("需相邻快照、外部资金流与汇率归因。"));
      if(!v.plan)tasks.append(action("设置本月预算  →",()=>go(3),"text"));
      else tasks.append(pair(v.plan.due+" 到期预留",amount(v.plan.reservedFen)));
      const summary=block("本期收支",pair("可用现金",amount(metric(v,"liquid_assets"))),
        pair("生活消费",amount(metric(v,"consumption"))),pair("生活现金变动",amount(metric(v,"liquid_change_excluding_opening"))),
        action("查看现金流与凭证  →",()=>go(1),"text"));
      root.append(note("估值 "+date+"　·　账本 v"+r.version+"　·　投资 v"+(v.manifest.investment||"—")+"　·　FX v"+(v.manifest.fx||"—")),bridge,grid(summary,tasks));
    }
  }
  paint();
}
export function investments(ctx:Context) {
  const {v,root,go}=ctx,inv=v.investment;
  const controls=el("div","","filters"),list=el("div"),msg=el("p","","muted");
  if(inv) {
    const accounts=inv.accounts,items=accounts.flatMap(a=>a.positions.map(p=>({a,p})));
    const account=select(controls,"券商账户",["全部",...accounts.map(a=>a.id)]);
    const venue=select(controls,"交易所",["全部",...items.map(x=>x.p.exchange)]);
    const currency=select(controls,"报价币种",["全部",...items.map(x=>x.p.currency)]);
    const unit=select(controls,"显示",["人民币","原币"]);
    const paint=()=>{
      const included=accounts.filter(a=>account.value==="全部"||account.value===a.id);
      const rows=items.filter(({a,p})=>included.includes(a)&&(venue.value==="全部"||venue.value===p.exchange)
        &&(currency.value==="全部"||currency.value===p.currency));
      const fx=unit.value==="人民币";
      list.replaceChildren();
      const selected=rows.filter(x=>x.p.marketFen!=null);
      const subtotal=selected.reduce((n,x)=>n+BigInt(x.p.marketFen!),0n);
      if(rows.length)list.append(pair("筛选持仓小计 · 已覆盖 "+selected.length+"/"+rows.length,selected.length?amount(String(subtotal)):"待补全"));
      const positions=block("持仓与研究");
      for(const {a,p} of rows) {
        const title=p.symbol+" · "+(p.name||p.exchange)+"　"+(fx?amount(p.marketFen):original(p.marketMinor,p.currency));
        const panel=fold(title,note(a.name+" · "+p.exchange+" · "+p.shareClass+" · "+p.securityId),
          pair("数量 × 原币价格",p.quantity+" × "+(p.price??"待补全")+" "+p.currency),
          pair("原币成本",original(p.costMinor,p.currency)),pair("估值时刻",p.valuedAt??"未知"),
          pair("公司 / 研究标识",p.researchCompanyId||p.issuerId||"待关联"),note(p.evidence||"缺持仓证据"),
          ...((p.judgments||[]).map(j=>note(j.status+" · "+j.headline+" · "+j.source+" v"+j.version))),
          pair("估值",p.valuation||"缺估值依据"),pair("判断与复核",p.review||"待关联研究"));
        if(p.shareClass==="ADR")panel.append(note("ADR 比例 "+(p.adrRatio??"待确认，仅保留独立市值")));
        if(p.researchSecurityId)panel.append(note("投资工作台复核编号 "+p.researchSecurityId+" · 按编号打开正式复核"));
        if(v.manifest.canPost==="true"){
          const text=input(panel,"复核草稿",p.review||"核对估值和判断依据");
          const status=note("");
          panel.append(run("加入候审",status,async()=>{
            const {response}=await ctx.client.POST("/api/v1/spaces/{space}/review-drafts",{headers:ctx.headers,signal:ctx.signal,
              params:{path:ctx.path},body:{version:v.version,securityId:p.securityId,note:text.value}});
            check(ctx,response);status.textContent="已保存待复核建议";await ctx.refresh();
          }),status);
        }
        positions.append(panel);
      }
      if(!rows.length) positions.append(note("当前范围没有持仓。"));
      list.append(positions);
      for(const a of included) {
        const card=block(a.name+" · "+a.id,pair("账户净值",amount(a.netFen)),pair("融资负债",amount(a.debtFen)));
        for(const c of a.cash) if(currency.value==="全部"||currency.value===c.currency) {
          card.append(pair(c.currency+" 现金",fx?amount(c.cashFen):original(c.cashMinor,c.currency)),
                      pair(c.currency+" 融资",fx?amount(c.debtFen):original(c.debtMinor,c.currency)));
        }
        card.append(...a.gaps.map(note)); list.append(card);
      }
    };
    controls.onchange=paint;
    root.append(block("投资组合",note(inv.asOf+" · "+inv.status+" · 快照 "+inv.snapshotId+" r"+inv.revision),
      ...v.gaps.map(note),controls),list,
      fold("汇率与来源 · "+inv.fxVersion,...inv.fx.map(f=>pair(f.from+" → "+f.to+" · "+f.rate,f.at+" · "+f.source)),
        note(inv.evidence+" · 可知于 "+inv.knownAt)));
    paint();
    const drafts=block("候审清单");
    root.append(drafts);
    void ctx.client.GET("/api/v1/spaces/{space}/review-drafts",{params:{path:ctx.path},headers:ctx.headers,signal:ctx.signal})
      .then(({data})=>{drafts.append(...(data?.length?data.map(d=>pair(d.securityId+" v"+d.version,d.note)):[note("没有待复核建议。")]));})
      .catch(()=>{drafts.append(note("候审清单暂不可用"));});
  } else root.append(block("投资账户",note("未接入券商估值。请核对经济账户与家庭账面范围。"),action("建立证券资金账户",()=>go(1),"text")));
  if(v.manifest.canPost!=="true")return;
  const setup=fold("接入投资快照",note("先核对独立获取的 Ed25519 公钥。账户映射每行填写 经济账户,资产科目,可选负债科目,在途标记。例 broker,brokerage,,否。"));
  const producer=input(setup,"生产者",inv?.producer),scope=input(setup,"来源范围",inv?.scope),key=input(setup,"公钥（Base64）");
  const lines=el("textarea");lines.setAttribute("aria-label","账户映射");
  lines.value=v.coverage.map(m=>[m.id,m.asset,m.debt||"",m.transit?"是":"否"].join(",")).join("\n");
  setup.append(lines,run("确认抵销范围",msg,async()=>{
    const accounts=lines.value.trim().split("\n").map(line=>{
      const cols=line.split(",").map(s=>s.trim());
      if(cols.length!==4||!["是","否"].includes(cols[3]))throw Error("请核对映射四列与在途标记");
      return {id:cols[0],asset:cols[1],debt:cols[2]||null,transit:cols[3]==="是"};
    });
    const {response}=await ctx.client.POST("/api/v1/spaces/{space}/coverage",{headers:ctx.headers,signal:ctx.signal,
      params:{path:ctx.path},body:{producer:producer.value,scope:scope.value,publicKey:key.value.trim(),accounts}});
    check(ctx,response);msg.textContent="已保存绑定";await ctx.refresh();
  }));
  const file=input(setup,"已签名投资包","","file");
  setup.append(run("核验并接入",msg,async()=>{
    const blob=file.files?.[0];if(!blob||blob.size>6000000)throw Error("请选择有效签名包");
    const {payload,signature}=JSON.parse(await blob.text());
    const {response}=await ctx.client.POST("/api/v1/spaces/{space}/investments",{headers:ctx.headers,signal:ctx.signal,
      params:{path:ctx.path},body:{payload,signature}});
    check(ctx,response);msg.textContent="已提交";await ctx.refresh();
  }),msg);root.append(setup);
}

export function planning(ctx:Context){
  const {root,v,client,signal,headers,path}=ctx, plan=v.plan;
  const form=el("form","","filters"),results=el("div"),msg=note("");
  const month=input(form,"预算月份",plan?.month||v.ledger.report.from.slice(0,7),"month");
  function field(label:string,n?:string) {
    const text=n?String(BigInt(n)/100n)+"."+String(BigInt(n)%100n).padStart(2,"0"):"";
    const f=input(form,label+"（元）",text);f.inputMode="decimal";f.pattern="[0-9]{1,24}([.][0-9]{1,2})?";return f;
  }
  const budget=field("消费预算",plan?.budgetFen),goal=field("净值目标",plan?.goalFen);
  const due=input(form,"付款到期日",plan?.due||v.ledger.report.to,"date");
  const reserved=field("到期预留",plan?.reservedFen),essential=field("必要月支出",plan?.essentialFen);
  const shock=input(form,"证券市值下跌假设（%）",plan?.shockPct);shock.pattern="100|[1-9]?[0-9]";
  function units(f:HTMLInputElement){
    if(!f.validity.valid)return null;
    const [n,dec=""]=f.value.split(".");return BigInt(n+dec.padEnd(2,"0"));
  }
  function compute(){
    const c=metric(v,"liquid_assets"),expense=metric(v,"consumption"),r=units(reserved),e=units(essential),b=units(budget),g=units(goal);
    const avail=c!=null&&r!=null?BigInt(c)-r:null;
    const pos=v.investment?.accounts.flatMap(a=>a.positions);
    const risk=pos && pos.every(p=>p.marketFen!=null) && v.netFen!=null && shock.validity.valid
      ?pos.reduce((n,p)=>n+BigInt(p.marketFen!),0n)*BigInt(shock.value):null;
    const drop=risk===null?null:(risk+50n)/100n;
    const target=g!=null&&v.netFen!=null?g-BigInt(v.netFen):null;
    results.replaceChildren(grid(block("预算与现金",
      pair("预算余量",b!=null&&expense!=null&&month.value===v.ledger.report.from.slice(0,7)?amount(String(b-BigInt(expense))):"待补预算或同期账单"),
      pair("扣预留后可用",avail==null?"缺现金或预留":amount(String(avail))),
      pair("无新增收入时可覆盖",avail!=null&&e?"约 "+String((avail>0n?avail:0n)/e)+" 个整月":"缺现金或必要支出")),
      block("目标与压力测试",pair("距目标",target==null?"待补全":target<=0n?"已达标":amount(String(target))),
      pair("冲击后净值",drop==null?"缺已核验持仓或假设":amount(String(BigInt(v.netFen!)-drop))),
      note("仅假设证券市值同步下跌，汇率、现金和负债不变。试算不代表预测。"))));
  }
  form.oninput=compute;form.onsubmit=e=>e.preventDefault();compute();
  const card=block("家庭计划",note("留空表示待补，确认无需预留时填写 0。"),form);
  if(v.manifest.canPost==="true")card.append(run("保存计划",msg,async()=>{
    if(!form.reportValidity())throw Error("请核对输入");
    const body={month:month.value,budgetFen:String(units(budget)),goalFen:String(units(goal)),due:due.value,
      reservedFen:String(units(reserved)),essentialFen:String(units(essential)),shockPct:shock.value};
    const {response}=await client.POST("/api/v1/spaces/{space}/plan",{headers,signal,params:{path},body});
    check(ctx,response);msg.textContent="计划已保存";await ctx.refresh();
  }));
  else card.append(note("当前设备仅可本地试算。"));
  root.append(card,msg,results);
}

export function insights(ctx:Context) {
  const {v,root,path,headers,client,signal}=ctx, topics={spending:"本月主要花在哪里？",cash:"为什么现金变化和消费不同？",change:"净资产为什么变化？",review:"哪些判断或估值待复核？"};
  const list=block("AI 财务分析",note("只读工具 · 财富 v"+v.version)),answer=block("分析依据");
  let seq=0;
  async function ask(topic:keyof typeof topics,useModel=false){
    const id=++seq;
    answer.replaceChildren(note("核对证据中…"));
    try{
      const options={params:{path,query:{topic}},headers,signal};
      const {data,response}=useModel?await client.POST("/api/v1/spaces/{space}/insights",options):
        await client.GET("/api/v1/spaces/{space}/insights",options);
      if(id!==seq||!answer.isConnected)return;
      check(ctx,response);
      if(!data||data.version!==v.version){await ctx.refresh();return;}
      answer.replaceChildren(el("h2",topics[topic]),el("span",data.configured?"模型 "+data.model+" · "+data.state:"模型未配置 · 业务工具结果","badge"),
        ...data.answer.split("\n").map(s=>el("p",s)),...data.gaps.map(note),
        fold("证据与范围 · "+data.asOf,...data.evidence.map(note)));
      if(data.configured)answer.append(action("让模型从上述结果选择复核重点",()=>void ask(topic,true)));
      if(topic==="review")answer.append(action("去投资页创建候审建议",()=>ctx.go(2),"text"));
    }catch(e){if(id===seq)answer.replaceChildren(note(String(e)));}
  }
  for(const key of Object.keys(topics) as (keyof typeof topics)[])list.append(action(topics[key],()=>void ask(key),"question"));
  root.append(grid(list,answer));void ask("spending");
}

export async function devices(ctx:Context){
  const {root,client,path,headers,signal}=ctx;
  const card=block("设备授权",note("只读手机可以查账本。家庭中控只能访问遮罩摘要。令牌仅签发时显示一次。"));
  const label=input(card,"设备名称"),kind=select(card,"权限",["家庭中控","只读手机"]);
  const hours=input(card,"有效小时（1 至 720）","24","number"),msg=note(""),list=block("已有设备");
  const link=el("a","打开中控");link.href="/#display";link.target="_blank";link.rel="noopener";
  card.append(run("签发设备令牌",msg,async()=>{
    const {response,data}=await client.POST("/api/v1/spaces/{space}/devices",{params:{path},headers,signal,
      body:{label:label.value,kind:kind.value==="家庭中控"?"DISPLAY":"READER",hours:Number(hours.value)}});
    check(ctx,response);if(!data)return;
    msg.replaceChildren(note("请存入受信设备。关闭此页后不可再查看。"));
    const field=input(msg,"一次性令牌",data.token,"password");field.readOnly=true;
    msg.append(action("显示或隐藏",()=>{field.type=field.type==="text"?"password":"text";},"text"));
    await load();
  }),msg,link);root.append(card,list);
  async function load(){
    const {response,data}=await client.GET("/api/v1/spaces/{space}/devices",{params:{path},headers,signal});
    check(ctx,response);list.replaceChildren(el("h2","已有设备"));
    for(const d of data||[]){
      const row=pair(d.label+" · "+d.kind,d.revoked?"已撤销":new Date(d.expiresAt).toLocaleString("zh-CN")+" 到期");
      if(!d.revoked)row.append(run("撤销",msg,async()=>{
        const result=await client.POST("/api/v1/spaces/{space}/devices/{id}/revoke",{params:{path:{...path,id:d.id}},headers,signal});
        check(ctx,result.response);msg.textContent="授权已撤销";await load();
      }));
      list.append(row);
    }
  }
  try{await load();}catch{msg.textContent="无法读取设备"; }
}
