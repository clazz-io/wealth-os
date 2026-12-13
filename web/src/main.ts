import createClient from "openapi-fetch";
import type { paths, components } from "./api";
import { mountFinance } from "./ledger";
import { el, action, pair, amount, overview, investments, planning, insights, devices, type Context } from "./workbench";

const client=createClient<paths>({baseUrl:location.origin,cache:"no-store",redirect:"error"});
const byId=<T extends HTMLElement>(id:string)=>document.getElementById(id) as T;
const login=byId<HTMLFormElement>("login"), field=byId<HTMLInputElement>("token");
const workspace=byId("workspace"), spaces=byId("spaces"), detail=byId("detail"), content=byId("ledger");
const message=byId("message"), state=byId("state"), nav=byId("navigation");
const panel=location.pathname==="/display" || location.hash==="#display";
let epoch=0, stop=new AbortController();
function reset() {
  stop.abort(); stop=new AbortController();
  epoch++;
  content.replaceChildren(); detail.replaceChildren(); nav.replaceChildren();
  state.textContent=""; message.textContent="";
  document.body.classList.remove("inside");
}
function signOut() {
  reset(); spaces.replaceChildren(); field.value="";
  workspace.hidden=true; login.hidden=false;
}
function timeout() { signOut(); message.textContent="授权已失效，请重新连接。"; }
byId("logout").onclick=signOut;
window.addEventListener("pagehide",signOut);
client.GET("/health/ready").then(({data})=>{
  byId("health").textContent=data?.status==="UP"?"服务就绪":"服务未就绪";
}).catch(()=>{byId("health").textContent="服务未连接";});

if(panel) {
  byId("heading").textContent="家庭中控";
  byId("tokenLabel").textContent="中控设备令牌";
  byId("enter").textContent="打开只读摘要";
}
login.onsubmit=async e=>{
  e.preventDefault(); reset();
  const id=epoch, headers={Authorization:"Bearer "+field.value.trim()};
  field.value="";
  if (panel) { void showPanel(id,headers); return; }
  try {
    const {data,response}=await client.GET("/api/v1/spaces",{headers});
    if (id!==epoch) return;
    if (!data) { message.textContent=response.status===401?"令牌无效或已过期。":"读取失败。"; return; }
    login.hidden=true; workspace.hidden=false;
    spaces.replaceChildren(...data.map(s=>action(s.name,()=>open(s,headers))));
    message.textContent=data.length?"请选择空间":"此身份还未加入空间。";
  } catch { if (id===epoch) message.textContent="连接失败，请检查服务。"; }
};

async function showPanel(id:number,headers:Record<string,string>) {
  let hidden=true;
  const signal=stop.signal;
  while(id===epoch) {
    try {
      const {data}=await client.GET("/api/v1/display",{headers,signal});
      if(id!==epoch)return;
      if(!data) {timeout();return;}
      login.hidden=true; workspace.hidden=false; document.body.classList.add("inside");
      const paint=()=>{
        const show=(n:string|null)=>hidden?"••••":amount(n);
        const card=el("div","","hero panel");
        card.append(el("span",data.demo?"演示空间 · 只读中控":"只读中控"),el("h2","家庭净资产"),
          el("strong",show(data.netFen)),pair("可用现金",show(data.availableFen)),pair("家庭结余",show(data.surplusFen)),
          el("small",data.period+" · v"+data.version+(data.incomplete?" · 资料待补全":"")),
          action(hidden?"显示金额":"隐藏金额",()=>{hidden=!hidden;paint();}));
        content.replaceChildren(card);
      };
      paint();
      await new Promise(resolve=>setTimeout(resolve,15000));
    } catch { if(id===epoch){signOut();message.textContent="中控连接已中断。";} return; }
  }
}

type Space=components["schemas"]["LedgerSnapshot"]["space"];
const tabs=["总览","财务","投资","规划","AI"];
async function open(space:Space,headers:Record<string,string>) {
  reset(); document.body.classList.add("inside");
  const id=epoch, signal=stop.signal, path={space:space.id};
  let tab=0, view:components["schemas"]["Wealth"]|undefined, backoff=1;
  let area=el("div");
  for(const b of spaces.querySelectorAll("button")) b.classList.toggle("picked",b.textContent===space.name);
  const expired=()=>{if(id===epoch) timeout();};
  const read=async(after?:string,wait=0)=>{
    const {data,response}=await client.GET("/api/v1/spaces/{space}/wealth-sync",{
      signal,headers,params:{path,query:{after,waitSeconds:wait}}});
    if(id!==epoch) return;
    if([401,403,404].includes(response.status)){expired();return;}
    if(response.status===204) return;
    if(!data) throw new Error(response.status===409?"版本回退，已停止同步":response.status===413?"快照超出容量":"暂时离线，正在重试");
    if(data.contract!=="wealthos.wealth.v1" || data.ledger.space.id!==space.id) throw new Error("空间或协议不符");
    if(view && BigInt(view.version)>=BigInt(data.version))return;
    view=data;
    detail.replaceChildren(el("span",space.name+" · "+(space.kind==="PERSONAL"?"个人空间":"家庭空间")),
      el("span",view.demo?"演示空间":"正式空间","badge"));
    if(view.manifest.canPost==="true") detail.append(action("设备",()=>go(5),"text"));
    if(tab===0||tab===2||tab===4)go(tab);
  };
  const refresh=async()=>{try {await read(view?.version);} catch { if(id===epoch)state.textContent="请稍后刷新"; }};
  function go(i:number) {
    if(id!==epoch||!view)return;
    tab=i;
    Array.from(nav.children).forEach((b,n)=>b.setAttribute("aria-current",String(n===i)));
    area=el("div","","surface"); content.replaceChildren(area);
    const ctx:Context={v:view,root:area,go,refresh,signal,headers,path,client,expired};
    if(i===0)overview(ctx);
    if(i===1)void mountFinance(area,client,space.id,headers,expired,()=>void refresh(),view.manifest.canPost==="true");
    if(i===2)investments(ctx);
    if(i===3)planning(ctx);
    if(i===4)insights(ctx);
    if(i===5)void devices(ctx);
    window.scrollTo(0,0);
  }
  const marks=[
    "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z",
    "M4 6h15a2 2 0 012 2v11a2 2 0 01-2 2H5a2 2 0 01-2-2V6a2 2 0 012-2l12-2v4M21 11h-6v5h6",
    "M3 20v-4m5 4v-7m5 7v-5m5 5V9M3 12l6-6 4 3 8-7",
    "M12 2l8 3v7q0 6-8 10-8-4-8-10V5ZM9 12l2 2 4-5",
    "M11 3q1 8 9 9-8 1-9 10-1-9-9-10 8-1 9-9ZM19 1v6m-3-3h6"];
  nav.replaceChildren(...tabs.map((name,i)=>{
    const b=action(name,()=>go(i));
    const icon=document.createElementNS("http://www.w3.org/2000/svg","svg");
    const p=document.createElementNS(icon.namespaceURI,"path");p.setAttribute("d",marks[i]);icon.append(p);
    icon.setAttribute("viewBox","0 0 24 24");b.prepend(icon);return b;
  }));
  state.textContent="读取中…";
  while(id===epoch) {
    try {
      await read(view?.version,15);
      if(id!==epoch)return;
      state.textContent="同步中  ·  v"+view?.version;
      backoff=1;
    } catch(e) {
      if(id!==epoch)return;
      state.textContent=e instanceof Error && !(e instanceof TypeError)?e.message:"连接中断，正在重试";
      if(/回退|容量|不符/.test(state.textContent)) return;
      await new Promise(resolve=>setTimeout(resolve,backoff*1000+Math.random()*450));
      backoff=Math.min(30,backoff*2);
    }
  }
}
