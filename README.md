# WealthOS

面向中国大陆个人及家庭的财务工作台。M0 提供 Java 单体、同源移动 Web、PostgreSQL 账本迁移及一套可重复执行的合成验收。打开工作台后，可用临时开发身份查看自己的空间。账单导入和财务报表属于后续里程碑。

本次可用的设计输入是启动消息中的产品决策和账务示例。仓库中的 SQL、OpenAPI 和黄金夹具均由本次独立编写。M0 公开接口和数据格式如下。

## 本地启动

使用 JDK 21、Maven 3.9、Node 24（含 npm）、Python 3.9+、Make 和 PostgreSQL 16.x 原生工具。运行验收另需 Chrome 或 Chromium。执行命令的用户应为普通用户。安装 PostgreSQL 只需其工具和服务器二进制，开发脚本会自己初始化专用实例。

```sh
# 在仓库根目录执行。如果 pg_ctl 已在 PATH，可省略 PG_BIN。
export PG_BIN=/path/to/postgresql-16/bin
make dev
```

打开终端显示的回环地址。启动器为“我的合成空间”签发 8 小时有效的开发令牌，令牌保存在终端提示的本机私有临时文件中。在工作台输入令牌后即可打开空间。退出工作台清除页面内存中的令牌。Ctrl-C 停止前后端和本次临时数据库，下一次启动得到新的开发身份。

```sh
make verify                     # 清洁构建、黄金账本、数据库约束、HTTP、移动浏览器
python3 scripts/check_golden_ledger.py    # 单独执行纯计算断言
python3 scripts/dev.py --port 8080        # 已构建后直接启动
```

可通过 `CHROME_BIN` 指定兼容的浏览器可执行文件。上面的入口使用本地浏览器回环访问。手机真机安装、离线财务数据访问和外网部署尚待后续验收。

## 工程入口

| 目录或文件 | 内容 |
| --- | --- |
| `backend/` | Spring Boot 4.2.0、Java 21、JDBC 和 Flyway，单个可执行 JAR。身份、空间和健康探针按 Java 包组织。 |
| `backend/src/main/resources/db/migration/` | 版本化 SQL，维护主体、成员关系、空间、账户、经济事件和复式分录。 |
| `web/` | TypeScript、Vite、移动布局和应用清单。用契约生成的类型约束客户端和响应，静态资源随 JAR 打包。 |
| `contracts/m0.yaml` | OpenAPI 3.1。含 live、ready、当前身份空间列表和空间详情四个 GET 操作。 |
| `fixtures/m0-cny.json` | 人工设定的合成分录、逐事件消费与流动资金变化、期末余额和指标预期。 |
| `scripts/` | 专用数据库、角色、迁移、开发服务和端到端验收。 |
| `.github/workflows/m0.yml` | 在 Ubuntu 上从干净检出执行同一个 `make verify`，通过后保存 JAR 和 SHA-256 校验文件 14 天。 |
| [VALIDATION.md](VALIDATION.md) | 验收口径、实测结果及 M1 的入口。 |

## 身份与数据边界

服务端以开发令牌的 SHA-256 摘要查找有效主体，签发和撤销通过可信数据库维护通道执行。Web 把令牌暂存在内存。空间接口在事务内绑定摘要，PostgreSQL 行级安全策略再次验证有效凭据并解析主体，未授权和不存在的空间均返回 404。公开就绪探针会读取预期数据库版本。数据库断开后，就绪探针和进程存活探针可独立观察。

迁移命令为 `java -jar backend/target/wealth-os-0.1.0.jar migrate`，通过环境传入 `WEALTH_DB_URL` 和 `WEALTH_OWNER_PASSWORD`。应用启动时只需 `WEALTH_DB_URL` 和 `WEALTH_APP_PASSWORD`。开发脚本创建的 `wealth_owner` 拥有专用数据库，`wealth_app` 是非表所有者、无 BYPASSRLS 的只读角色。生产身份提供方、设备授权及外部 TLS 终端留到开放内测前定型。

M0 按人民币分存储，借方为正、贷方为负。每个事件有空间内唯一的来源引用，提交时至少两条分录且合计为零。更正已提交的经济事实应追加反向事件。生活流动资金包含银行和钱包；证券入金只改变生活流动资金和证券资产的分布。融资利息单列财务费用。详见合成夹具中的逐笔预期。

投资驾驶舱保持独立，后续按只读快照契约对接。M0 的运行与验收只使用本仓库的合成数据。
