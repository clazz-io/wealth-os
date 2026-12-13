import assert from "node:assert/strict";
import { chromium } from "playwright-core";
import { checkFinance } from "./finance-test.mjs";
import { join } from "node:path";

const browser=await chromium.launch({executablePath:process.env.CHROME_BIN,headless:true});
try {
  const page=await browser.newPage({viewport:{width:1380,height:980},locale:"zh-CN"});
  const button=name=>page.getByRole("button",{name,exact:true});
  const text=t=>page.getByText(t,{exact:true});
  page.setDefaultTimeout(11000);
  page.on("pageerror",e=>{throw Error(e.name)});
  async function enter(key,name){
    await page.goto(process.env.URL);
    await page.locator("#token").fill(process.env[key]);
    await button("进入工作台").click();
    await button(name).click();
    await text("演示空间").waitFor();
  }
  async function capture(name) {
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    if(process.env.WEALTH_STILLS) await page.screenshot({path:join(process.env.WEALTH_STILLS,name+".png"),fullPage:true});
  }
  await enter("EXAMPLE","三市场验收");
  await text("¥17,260.00").first().waitFor();
  await capture("overview");
  await button("投资").click();
  await page.getByText(/AAPL/).first().waitFor();
  await page.getByLabel("显示",{exact:true}).selectOption("原币");
  await page.getByText(/USD 100.00/).first().waitFor();
  await capture("investment");
  await button("规划").click();
  for(const [label,value] of [["消费预算","4000"],["净值目标","30000"],["到期预留","1000"],["必要月支出","3000"],["证券市值下跌","25"]])
    await page.getByLabel(label).fill(value);
  await button("保存计划").click();
  await text("计划已保存").waitFor();
  await text("¥17,060.00").waitFor();
  await capture("plan");
  await button("AI").click();
  await button("净资产为什么变化？").click();
  await page.getByText(/汇率贡献/).waitFor();
  await capture("insights");
  await button("总览").click();
  await page.setViewportSize({width:390,height:844});
  await capture("overview-mobile");
  await button("退出工作台").click();
  await enter("EMPTY","空白验收");
  await button("财务").click();
  await checkFinance(page);
  await capture("finance");
  await button("退出工作台").click();
  await page.goto(process.env.URL+"/#display");
  await page.reload();
  await page.locator("#token").fill(process.env.PANEL);
  await button("打开只读摘要").click();
  await text("显示金额").waitFor();
  assert.ok(!(await page.locator("#ledger").innerText()).includes("17,260"));
  await capture("display");
  await button("显示金额").click();
  await text("¥17,260.00").waitFor();
  console.log("PASS Web five tabs, native amount, stored plan and stress, AI evidence, masked display and widths");
} finally { await browser.close(); }
