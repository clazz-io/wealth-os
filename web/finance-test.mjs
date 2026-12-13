import assert from "node:assert/strict";

// Called only in a fresh authenticated synthetic space by the browser acceptance harness.
export async function checkFinance(page) {
  const section=async title=>{
    const panel=page.locator("summary").filter({hasText:title}).first();
    await panel.waitFor();
    if(!await panel.evaluate(el=>el.parentElement.open)) await panel.click();
    return panel.locator("..");
  };
  async function register(id,name,group) {
    const form=await section("新建账户或分类");
    await form.getByRole("combobox",{name:/用途/}).selectOption(group);
    await form.getByLabel("名称",{exact:true}).fill(name);
    await form.getByLabel("唯一编号").fill(id);
    await form.getByRole("button",{name:"创建",exact:true}).click();
    await page.getByRole("button",{name:new RegExp("^"+name)}).waitFor();
  }
  await register("cash","测试钱包","LIQUID");
  await register("lunch","测试餐饮","CONSUMPTION");
  async function opening(amount,reason) {
    const form=await section("确认或修订期初");
    await form.getByLabel("期初账户").selectOption("cash");
    await form.getByLabel("期初日").fill("2026-01-01");
    await form.getByLabel("期初金额").fill(amount);
    await form.getByLabel("核对依据").fill(reason);
    await form.getByRole("button",{name:"确认期初"}).click();
  }
  await opening("101.00","合成期初");
  await page.getByRole("button",{name:/测试钱包.*101\.00/}).waitFor();
  await opening("100.00","合成核对");
  await page.getByRole("button",{name:/测试钱包.*100\.00/}).waitFor();
  const entry=await section("记一笔");
  await entry.getByLabel("业务类型").selectOption("spend");
  await entry.getByLabel("发生日期").fill("2026-01-03");
  await entry.getByLabel("资金账户").selectOption("cash");
  await entry.getByLabel("类别或转入账户").selectOption("lunch");
  await entry.getByLabel("金额（元）",{exact:true}).fill("8.25");
  await entry.getByLabel("用途说明").fill("合成早餐");
  await entry.getByRole("button",{name:"确认记账"}).click();
  await page.getByRole("button",{name:/测试钱包.*91\.75/}).waitFor();
  await page.getByRole("button",{name:/查看流水.*合成早餐/}).click();
  const id=(await page.getByText(/^凭证 ID /).innerText()).slice("凭证 ID ".length);
  const evidence=await section("关联微信与支付宝绑卡回单");
  await evidence.getByLabel("选择绑卡回单 JSON").setInputFiles({
    name:"channel.json",mimeType:"application/json",buffer:Buffer.from(JSON.stringify({
      contract:"wealthos.channel.v1",provider:"wechat",rows:[{accountId:"cash",externalId:"web-receipt",
        bookedOn:"2026-01-03",label:"合成早餐回单",amountFen:"-825"}]
    }))
  });
  await evidence.getByPlaceholder("已入账凭证 ID").fill(id);
  await evidence.getByLabel("回单关联依据").fill("合成回单核对");
  await evidence.getByRole("button",{name:"确认关联回单"}).click();
  await evidence.getByText("新增 1 条回单，流水金额未改变。").waitFor();
  await evidence.locator("summary").click();
  await page.getByRole("button",{name:/查看流水.*合成早餐/}).click();
  await page.getByText(/wechat.*web-receipt/).waitFor();
  const undo=await section("发起冲销");
  await undo.getByLabel("冲销原因").fill("合成更正");
  await undo.getByRole("button",{name:"确认冲销"}).click();
  await page.getByRole("button",{name:/测试钱包.*100\.00/}).waitFor();
  await page.getByRole("button",{name:/查看流水.*合成更正/}).click();
  await page.getByRole("button",{name:"查看原凭证"}).waitFor();
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  console.log("PASS empty space account setup, opening correction, journal, reversal and source drill-down");
}
