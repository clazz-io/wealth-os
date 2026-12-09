import assert from "node:assert/strict";
import { chromium } from "playwright-core";

const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
try {
  const page = await browser.newPage({viewport: {width: 390, height: 844}, isMobile: true});
  await page.goto(process.env.WEALTH_TEST_URL);
  await page.getByText("服务就绪").waitFor();
  await page.getByLabel("开发访问令牌").fill(process.env.WEALTH_TEST_BEARER);
  await page.getByRole("button", {name: "进入工作台"}).click();
  await page.getByRole("button", {name: "我的合成空间"}).click();
  await page.getByText("我的合成空间 · 个人空间").waitFor();
  assert.equal(await page.getByText("另一个合成家庭").count(), 0);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.getByRole("button", {name: "退出工作台"}).click();
  await page.getByLabel("开发访问令牌").waitFor();
  assert.equal(await page.getByRole("button", {name: "我的合成空间"}).count(), 0);
  console.log("PASS mobile browser login, scoped space detail, layout and logout");
} finally {
  await browser.close();
}
