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
  await page.getByRole("button",{name:/净资产.*16,860.00/}).waitFor();
  await page.getByRole("button",{name:/信用卡净消费.*800.00/}).click();
  await page.getByRole("button",{name:/信用卡退款.*200.00/}).click();
  await page.getByText("2026-01-04 · 来源 synthetic/card-refund").waitFor();
  await page.getByText("信用卡 · 借方 ¥200.00").waitFor();
  assert.equal(await page.locator(".contribution").count(),2);
  await page.getByRole("button",{name:/银行存款.*13,640.00/}).click();
  await page.getByRole("button",{name:/信用卡还款.*800.00/}).click();
  await page.getByText("2026-01-05 · 来源 synthetic/card-repayment").waitFor();
  await page.getByText("银行存款 · 贷方 ¥800.00").waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.getByRole("button", {name: "退出工作台"}).click();
  await page.getByLabel("开发访问令牌").waitFor();
  assert.equal(await page.getByRole("button", {name: "我的合成空间"}).count(), 0);
  console.log("PASS mobile login, scoped totals, credit refund and bank repayment drill-downs, layout and logout");
} finally {
  await browser.close();
}
