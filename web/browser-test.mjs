import assert from "node:assert/strict";
import { chromium } from "playwright-core";

const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
try {
  const page = await browser.newPage({viewport: {width: 390, height: 844}, isMobile: true, baseURL: process.env.WEALTH_TEST_URL});
  await page.goto(process.env.WEALTH_TEST_URL);
  await page.getByText("服务就绪").waitFor();
  await page.getByLabel("开发访问令牌").fill(process.env.WEALTH_TEST_BEARER);
  await page.getByRole("button", {name: "进入工作台"}).click();
  await page.getByRole("button", {name: "我的合成空间"}).click();
  await page.getByText("我的合成空间 · 个人空间").waitFor();
  assert.equal(await page.getByText("另一个合成家庭").count(), 0);
  await page.getByRole("button",{name:"财务",exact:true}).click();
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
  await page.getByText("导入账单与对账", {exact:true}).click();
  await page.getByLabel("选择账单 CSV").setInputFiles("public/synthetic-statement.csv");
  await page.getByRole("button", {name:"预览账单"}).click();
  await page.getByRole("combobox", {name:/sale-002/}).selectOption("dining");
  await page.getByRole("button", {name:"确认入账"}).click();
  await page.getByText("对账一致",{exact:true}).waitFor();
  await page.getByText("账本期末 ¥14,620.00 · 差额 ¥0.00").waitFor();
  await page.getByRole("button", {name:"预览账单"}).click();
  await page.getByText("对账一致",{exact:true}).waitFor();
  assert.equal(await page.getByRole("button",{name:"确认入账"}).count(),0);
  const headers = {Authorization: "Bearer " + process.env.WEALTH_TEST_BEARER};
  const added = await page.request.post("/api/v1/spaces/" + process.env.WEALTH_TEST_SPACE + "/events", {headers, data:{
    sourceRef:"browser/bank-fee",bookedOn:"2026-02-11",label:"浏览器验收手续费",kind:"JOURNAL",
    postings:[{accountId:"bank",amountFen:"-300"},{accountId:"interest",amountFen:"300"}]
  }});
  assert.equal(added.status(),201);
  await page.getByRole("button",{name:"重新核对账单"}).click();
  await page.getByText("账本期末 ¥14,617.00 · 差额 −¥3.00").waitFor();
  await page.getByRole("button",{name:/浏览器验收手续费/}).click();
  await page.getByText("来源 browser/bank-fee",{exact:true}).waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.getByRole("button", {name: "退出工作台"}).click();
  await page.getByLabel("开发访问令牌").waitFor();
  assert.equal(await page.getByRole("button", {name: "我的合成空间"}).count(), 0);
  console.log("PASS mobile login, scoped totals, credit refund and bank repayment drill-downs, file import, manual review, reconciliation, layout and logout");
} finally {
  await browser.close();
}
