// Runs against an isolated synthetic journey only. No login fields or secrets in stills.
import { chromium } from "playwright-core";
import assert from "node:assert/strict";
import {join} from "node:path";

const browser=await chromium.launch({executablePath:process.env.CHROME_BIN});
try {
  const page=await browser.newPage({viewport:{width:1360,height:1024},locale:"zh-CN"});
  page.setDefaultTimeout(8000);
  await page.goto(process.env.URL);
  await page.locator("#token").fill(process.env.EXAMPLE);
  await page.locator("#enter").click();
  await page.locator("#spaces button").first().click();
  await page.getByText("演示空间",{exact:true}).waitFor();
  await page.locator(".ring svg").waitFor();
  assert.equal(await page.locator(".ring circle").count(),5);
  assert.equal(await page.locator(".attribution button").count(),5);
  const before=await page.locator(".trend strong").innerText();
  assert.ok(before.startsWith("¥"));
  await page.getByLabel("隐藏金额").click();
  assert.ok(!(await page.locator("#ledger").innerText()).includes(before));
  assert.equal(await page.locator(".trend svg").count(),0);
  await page.getByLabel("显示金额").click();
  const capture=async name=>{
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    if(process.env.WEALTH_STILLS)await page.screenshot({path:join(process.env.WEALTH_STILLS,name+".png"),fullPage:true});
  };
  await capture("journey");
  await page.setViewportSize({width:414,height:896});
  await page.waitForFunction(()=>innerWidth===414 && getComputedStyle(document.getElementById("navigation")).position==="fixed");
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  if(process.env.WEALTH_STILLS) await page.screenshot({path:join(process.env.WEALTH_STILLS,"journey-mobile.png")});
  await page.locator(".trend").click();
  await page.getByRole("dialog").getByText("家庭账面净资产").waitFor();
  await page.keyboard.press("Escape");
  await page.locator(".legend-item").nth(1).click();
  await page.getByRole("dialog").getByText(/HKEX:00700/).waitFor();
  await page.keyboard.press("Escape");
  await page.locator(".attribution button").nth(2).click();
  const dialog=page.getByRole("dialog");
  await dialog.locator("summary").first().click();
  await dialog.getByText("外部净流入").first().waitFor();
  if(process.env.WEALTH_STILLS)await page.screenshot({path:join(process.env.WEALTH_STILLS,"changes.png")});
  await dialog.getByText("关闭").click();
  for(const width of [320,375,414]) {
    await page.setViewportSize({width,height:844});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  }
  await page.locator(".attribution").scrollIntoViewIfNeeded();
  if(process.env.WEALTH_STILLS)await page.screenshot({path:join(process.env.WEALTH_STILLS,"journey-split.png")});
  await page.getByRole("button",{name:"投资",exact:true}).click();
  await page.getByText(/BRK\.B/).first().waitFor();
  await page.getByText(/00700/).first().waitFor();
  await page.setViewportSize({width:1300,height:900});
  await capture("three-markets");
  console.log("PASS household dashboard, real series, attribution, privacy and coverage");
} finally {await browser.close()}
