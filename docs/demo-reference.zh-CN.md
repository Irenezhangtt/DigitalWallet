# 电子钱包架构与数据流演示参考

本文配合[八分钟讲稿](demo-8min.zh-CN.md)，提供可以展示的架构、真实接口字段、测试入口和边界。JSON 中大写 ID、令牌和示例时间是说明用占位符，实际演示应替换成接口返回值；金额全部是美分。

## 系统架构

```mermaid
flowchart LR
    UI[React 浏览器] --> Edge[Nginx 统一入口]
    Edge --> Auth[auth-service]
    Edge --> Wallet[wallet-service]
    Edge --> Notify[notification-service]
    Edge -->|演示故障控制| Bank[bank-simulator]
    Auth --> AuthDB[(PostgreSQL auth)]
    Wallet --> WalletDB[(PostgreSQL wallet)]
    Notify --> NotifyDB[(PostgreSQL notification)]
    Wallet -->|REST 查询与提交| Bank
    Bank -->|HMAC 回调| Wallet
    WalletDB -->|OutboxRelay 读取| Relay[钱包后台发布器]
    Relay --> Kafka[Kafka wallet.events]
    Kafka --> Notify
```

- 四个 Java 服务加 React/Nginx 前端；Compose 另有 PostgreSQL、Kafka、Prometheus、Grafana、Jaeger，共十个容器。
- 一个 PostgreSQL 实例中分出 auth、wallet、notification 三个数据库，使用各自的数据库用户；服务不直接访问其他服务的表。
- bank-simulator 的交易保存在内存，用于模拟外部银行。
- 登录时 auth-service 返回 RS256 JWT。wallet-service 与 notification-service 使用 JWKS 公钥验证签名、有效期和签发者，不为每次业务请求都调用认证服务。
- HTTP 负责交互式 API 和银行集成；Kafka 负责业务事件到通知服务的异步传递。
- 日志、Prometheus/Grafana 指标和 Jaeger 链路用于观察系统，不参与决定客户资金结果。

## 认证和服务间凭证

| 调用方向 | 凭证 | 目的 |
| --- | --- | --- |
| 浏览器到客户 API | `Authorization: Bearer <JWT>` | 识别用户及角色；数据库查询继续校验资源归属 |
| 钱包到银行 | `X-Api-Key: <BANK_API_KEY>` | 允许钱包查询、提交银行交易 |
| 银行到钱包回调 | `X-Bank-Timestamp`、`X-Bank-Signature` | 用共享密钥验证原始正文和时间戳 |

资金 POST 还带 `Idempotency-Key`，它标识一次支付，不用于替代登录身份。回调签名为 `HMAC-SHA256(secret, timestamp + '.' + body)`；回调使用原始正文文本验签。

## Alice 向 Bob 转账

```mermaid
sequenceDiagram
    participant UI as Alice 浏览器
    participant E as Nginx
    participant W as wallet-service
    participant D as wallet 数据库
    participant K as Kafka
    participant N as notification-service
    UI->>E: GET wallets/lookup?username=Bob的用户名
    E->>W: 转发查找请求与JWT
    W-->>UI: Bob的钱包ID与展示信息
    UI->>E: POST transfers 加 JWT 和幂等键
    E->>W: 转发 JSON
    W->>D: 同一事务 幂等检查 加锁 检查额度 记账 Outbox 响应记录
    D-->>W: 提交成功
    W-->>UI: 201 COMPLETED
    W->>K: 后台发布 transfer.completed
    K->>N: 事件可重复投递
    N->>N: 事务 去重并生成双方通知
    UI->>E: GET notifications
    E->>N: 转发客户查询
    N-->>UI: Alice自己的通知
```

### 查找收款人

`GET /api/v1/wallets/lookup?username=<bob-username>`，携带 Alice JWT。钱包查询自己的账户数据，返回：

```json
{
  "walletId": "BOB_WALLET_ID",
  "username": "bob_username",
  "displayName": "Bob"
}
```

### 转账请求和响应

`POST /api/v1/transfers`，请求头带 Alice JWT 和本次支付的幂等键。前端输入 `$12.50`，发送：

```json
{
  "toWalletId": "BOB_WALLET_ID",
  "amount": 1250,
  "note": "Lunch"
}
```

付款人从 JWT 的 `sub` 取得，客户端不提交可任意指定的付款人 ID。Controller 调用 `money()`，再通过传入的函数调用 `transfer()`。一笔 wallet 数据库事务完成：

1. 取得用户、接口、幂等键对应的事务级 advisory lock，检查历史响应。
2. 按统一顺序锁账户，检查账户类型、余额及日额度。
3. 更新余额、日额度、转账记录和两条账本；Alice `-1250`，Bob `+1250`。
4. 插入 Outbox，并保存原成功响应，最后一起提交。

正常返回 `201`，`Location` 指向 `/api/v1/transfers/TRANSFER_ID`：

```json
{
  "id": "TRANSFER_ID",
  "fromWalletId": "ALICE_WALLET_ID",
  "toWalletId": "BOB_WALLET_ID",
  "amount": 1250,
  "currency": "USD",
  "note": "Lunch",
  "status": "COMPLETED",
  "createdAt": "2026-11-30T20:00:00Z"
}
```

Alice 和 Bob 由钱包服务在同一个 wallet 数据库内处理。转账流程不调用银行；通知通过 Kafka 生成。

### 转账事件

OutboxRelay 发布到 `wallet.events`。Kafka key 为 `TRANSFER_ID`，value 为完整事件信封：

```json
{
  "eventId": "TRANSFER_EVENT_ID",
  "type": "transfer.completed",
  "version": 1,
  "occurredAt": "2026-11-30T20:00:00Z",
  "aggregateId": "TRANSFER_ID",
  "payload": {
    "transferId": "TRANSFER_ID",
    "amount": 1250,
    "currency": "USD",
    "note": "Lunch",
    "from": {
      "walletId": "ALICE_WALLET_ID",
      "userId": "ALICE_USER_ID",
      "displayName": "Alice"
    },
    "to": {
      "walletId": "BOB_WALLET_ID",
      "userId": "BOB_USER_ID",
      "displayName": "Bob"
    }
  }
}
```

通知服务按 `eventId` 去重，在自己的数据库事务中生成 Alice 的转出通知、Bob 的收款通知，再确认消费进度。浏览器通过 Nginx 调用通知服务获取结果，Kafka 不直接向浏览器推送。

## Alice 充值

```mermaid
sequenceDiagram
    participant UI as Alice 浏览器
    participant W as wallet-service 经Nginx
    participant D as wallet 数据库
    participant B as bank-simulator
    participant K as Kafka与通知服务
    UI->>W: POST deposits amount 10000 加JWT与幂等键
    W->>D: 事务一 保存PENDING及幂等响应
    W-->>UI: 202 PENDING
    W->>D: 后台扫描 短事务领取任务并提交
    W->>B: GET bank transactions 使用充值ID作为reference
    B-->>W: 未创建时返回404
    W->>B: POST CHARGE reference和amount
    B-->>W: 银行交易当前状态
    B->>W: 结算后发送HMAC回调
    W->>D: 结算事务 入账 状态 账本 Outbox
    W->>K: 后台发布 deposit.succeeded
    UI->>W: GET deposits/ID 与钱包状态
    W-->>UI: SUCCEEDED 与更新后的余额
```

### 充值申请

`POST /api/v1/deposits`，请求头带 Alice JWT 和新的幂等键：

```json
{
  "amount": 10000
}
```

`money()` 调用 `createOperation(..., "DEPOSIT", 10000)`。初始事务只保存操作及幂等响应，不提前增加余额，也不产生 `deposit.requested` 事件。返回 `202`：

```json
{
  "id": "DEPOSIT_ID",
  "amount": 10000,
  "currency": "USD",
  "status": "PENDING",
  "failureReason": null,
  "createdAt": "2026-11-30T20:01:00Z",
  "completedAt": null
}
```

### 钱包调用银行

BankGateway 先用 `X-Api-Key` 调用 `GET /bank/v1/transactions/DEPOSIT_ID`。只有返回 404 才提交 `POST /bank/v1/transactions`：

```json
{
  "reference": "DEPOSIT_ID",
  "type": "CHARGE",
  "amount": 10000
}
```

银行正常响应包含：

```json
{
  "bankTransactionId": "BANK_TRANSACTION_ID",
  "reference": "DEPOSIT_ID",
  "type": "CHARGE",
  "amount": 10000,
  "status": "PENDING",
  "reason": null
}
```

这是当前状态示例；若银行结算早于 HTTP 响应，状态也可能已到终态。银行首次创建通常返回 202，重复 reference 返回原交易的当前状态。

### 银行回调和充值结算

银行向内部地址 `http://wallet-service:8080/internal/webhooks/bank` 发送 POST，携带时间戳和 HMAC 签名。成功正文为：

```json
{
  "bankTransactionId": "BANK_TRANSACTION_ID",
  "reference": "DEPOSIT_ID",
  "type": "CHARGE",
  "amount": 10000,
  "status": "SUCCEEDED",
  "reason": null
}
```

WalletController 验证签名及时间，调用 `BankGateway.apply()`，再调用 `WalletService.settle()`。后台 GET 或 POST 的银行响应也走 `apply()`，因此回调与主动查询共用结算逻辑。

结算事务核对 reference、类型、金额，锁账户及操作并重新检查 PENDING。成功时记账 `EXTERNAL_BANK -10000`、Alice `+10000`，更新 SUCCEEDED 并写 Outbox；匹配的重复结果不会再次入账。失败时不增加余额，保存失败状态和结果事件。

充值结果事件使用和转账相同的信封结构：`aggregateId=DEPOSIT_ID`，`type=deposit.succeeded` 或 `deposit.failed`，`payload` 为：

```json
{
  "depositId": "DEPOSIT_ID",
  "walletId": "ALICE_WALLET_ID",
  "userId": "ALICE_USER_ID",
  "amount": 10000,
  "currency": "USD",
  "failureReason": null
}
```

通知服务生成一条对应结果通知。浏览器轮询 `GET /api/v1/deposits/DEPOSIT_ID` 获取进度，并读取钱包和通知；成功时操作响应的 `completedAt` 不再为 null。

## Alice 提现

```mermaid
sequenceDiagram
    participant UI as Alice 浏览器
    participant W as wallet-service 经Nginx
    participant D as wallet 数据库
    participant B as bank-simulator
    participant K as Kafka与通知服务
    UI->>W: POST withdrawals amount 2000 加JWT与幂等键
    W->>D: 事务一 钱包转保留账户 保存PENDING 额度 Outbox 幂等响应
    W-->>UI: 202 PENDING
    W->>K: 后台发布 withdrawal.requested
    W->>D: 后台短事务领取任务并提交
    W->>B: 先GET reference 未创建再POST PAYOUT
    B-->>W: 当前交易状态
    B->>W: 最终结果回调 也可由主动查询取回
    alt 银行确认成功
        W->>D: 结算事务 保留账户转外部银行 标记成功 写Outbox
    else 银行确认失败
        W->>D: 结算事务 保留账户退客户 释放原日额度 写Outbox
    end
    W->>K: 后台发布提现结果事件
    UI->>W: 查询操作 钱包 与通知
```

### 提现申请

`POST /api/v1/withdrawals`，带 Alice JWT 和新的幂等键：

```json
{
  "amount": 2000
}
```

`money()` 调用 `createOperation(..., "WITHDRAWAL", 2000)`。同一事务完成：

- 检查余额及日额度，将额度使用量增加 2000。
- 记账 Alice `-2000`、`PAYOUT_HOLD +2000`。
- 插入 PENDING 操作、`withdrawal.requested` Outbox 事件和幂等响应。

返回 `202`，响应字段与充值操作相同，只是 ID 为 `WITHDRAWAL_ID`、金额为 2000。若申请前 Alice 为 87.50，申请后可用余额为 67.50，Reserved 为 20.00。

### 钱包调用银行和最终结果

先 GET `/bank/v1/transactions/WITHDRAWAL_ID`，未创建时 POST：

```json
{
  "reference": "WITHDRAWAL_ID",
  "type": "PAYOUT",
  "amount": 2000
}
```

银行回调或查询结果的 JSON 与充值银行响应结构相同，`reference` 改为 `WITHDRAWAL_ID`，`type` 改为 `PAYOUT`。拒付时：

```json
{
  "bankTransactionId": "BANK_PAYOUT_ID",
  "reference": "WITHDRAWAL_ID",
  "type": "PAYOUT",
  "amount": 2000,
  "status": "FAILED",
  "reason": "DECLINED"
}
```

| 确认结果 | 本次结算记账 | 日额度 |
| --- | --- | --- |
| SUCCEEDED | `PAYOUT_HOLD -2000`、`EXTERNAL_BANK +2000`；客户不再扣款 | 保留申请时计入的金额 |
| FAILED | `PAYOUT_HOLD -2000`、Alice `+2000`，新增 WITHDRAWAL_REVERSAL | 减少原 `limit_day` 的使用量 |
| PENDING 或调用结果未知 | 不进行最终资金结算 | 继续保留 |

提现事件的 `type` 分别为 `withdrawal.requested`、`withdrawal.succeeded`、`withdrawal.failed`；每个事件有自己的新 `eventId`，共用 `aggregateId=WITHDRAWAL_ID`。`payload` 为：

```json
{
  "withdrawalId": "WITHDRAWAL_ID",
  "walletId": "ALICE_WALLET_ID",
  "userId": "ALICE_USER_ID",
  "amount": 2000,
  "currency": "USD",
  "failureReason": null
}
```

失败事件的 `failureReason` 为银行原因，例如 `DECLINED`。银行字段 `reason` 经结算方法映射到操作和事件的 `failureReason`。正常完成的一笔提现产生申请、结果两条客户通知。

### 事务边界

1. 客户申请事务提交后，前端已经可以收到 202。
2. 扫描器用短事务更新下一次尝试时间，提交后再调用银行。
3. HTTP 查询或提交在这些数据库事务外进行；取得结果后 `settle()` 再开结算事务。
4. OutboxRelay 使用独立发布事务等待 Kafka 确认，不让客户资金事务等待 Kafka。
5. PostgreSQL 与银行、Kafka 之间没有分布式原子事务。恢复依靠持久化操作、固定 reference、最终状态检查和消费者去重。

## 接口测试从哪里打开

### 截图中的 Bruno 测试

截图是 Bruno API 客户端中的手工组织集合，不是网页自带的功能。当前 GitHub main 分支没有这套 `.bru` 请求文件或 `bruno.json`，不能把截图当作已随仓库提供的集合。

| 截图请求 | 目的 | 预期 |
| --- | --- | --- |
| Alice login | 取得 Alice JWT | 200 |
| Bob login | 取得 Bob JWT | 200 |
| Find Alice deposit | 用 Alice 身份获取她的充值列表，选一个 ID | 200 |
| Alice reads own deposit | Alice GET 同一充值详情 | 200 |
| Bob reads Alice deposit | 换成 Bob JWT，保持充值 ID 不变 | 404 |
| No token wallet | GET 钱包信息，不带 Authorization | 401 |

Bruno 客户端可以打开已有 collection 文件夹；需要对方提供集合文件。也可以新建集合，或导入本项目 OpenAPI 后自己组织上述六个请求，配置用户凭证、令牌和充值 ID。

- 页面入口：`http://localhost:8080/`。
- 认证文档：`http://localhost:8080/docs/auth/index.html`。
- 钱包文档：`http://localhost:8080/docs/wallet/index.html`。
- Bruno 可导入的 OpenAPI：`http://localhost:8080/docs/auth/openapi` 和 `http://localhost:8080/docs/wallet/openapi`。
- 当前生成的 OpenAPI 没有声明 `securitySchemes`；不要以 Swagger 必然有 Authorize 按钮为演示前提。实际鉴权请求在 Bruno 的 Auth 中配置 Bearer Token，或直接带 Authorization 请求头。
- 导入 OpenAPI 会得到接口定义，不会自动生成截图中的用户名变量、令牌提取脚本和六步断言。

不安装客户端也能在终端准备这三条请求。先在本地设置 `BASE`、`ALICE_TOKEN`、`BOB_TOKEN`、`ALICE_DEPOSIT_ID`，不要把实际令牌提交到仓库：

```sh
BASE=http://localhost:8080
curl -i -H "Authorization: Bearer $ALICE_TOKEN" "$BASE/api/v1/deposits/$ALICE_DEPOSIT_ID"
curl -i -H "Authorization: Bearer $BOB_TOKEN" "$BASE/api/v1/deposits/$ALICE_DEPOSIT_ID"
curl -i "$BASE/api/v1/wallets/me"
```

### 截图中的 FullAcceptanceTest

当前 GitHub main 分支没有截图中的 `acceptance-tests` 模块或 `FullAcceptanceTest.java`。本项目将验证分为以下入口：

| 入口 | 作用 | 打开位置 |
| --- | --- | --- |
| Full HTTP 验收 | 基础流程、Full 17 项、额外钱包进程恢复 | [scripts/acceptance.py](../scripts/acceptance.py) |
| 12 项钱包 JUnit 集成测试 | 并发、幂等、账本、真实 PostgreSQL/Kafka | [WalletIntegrationTest.java](../wallet-service/src/test/java/dev/wallet/core/WalletIntegrationTest.java) |
| HMAC 单元测试 | 正文、时间戳、密钥变化 | [SignaturesTest.java](../common/src/test/java/dev/wallet/common/SignaturesTest.java) |
| 工作容量恢复测试 | 数据库领取失败后不耗尽许可，使用模拟依赖 | [BankGatewayRecoveryTest.java](../wallet-service/src/test/java/dev/wallet/core/BankGatewayRecoveryTest.java) |
| 安全契约检查 | JWT、角色、输入、限流等 | [scripts/security_smoke.py](../scripts/security_smoke.py) |

从仓库根目录运行：

```sh
python3 scripts/acceptance.py --full
mvn -Dapi.version=1.44 test
python3 scripts/security_smoke.py
```

HTTP 验收需要运行中的 Compose 系统和 `.env`。Full 模式会停止/启动 Kafka、杀死/重启钱包服务；使用本地演示环境。JUnit 需要 Java 21、Maven、Docker；Docker API 参数是现有 Testcontainers 与 Docker Engine 29 的兼容设置。IntelliJ 中导入根 `pom.xml` 后，可以直接打开上述 Java 类，使用类或测试方法旁的运行按钮。

截图中显示的 19 项属于截图里的测试组织。本项目保存的 JUnit 结果为 12 项钱包集成测试加 2 项单元或回归测试，共 14 项，不能将两个数量混用。

保存的证据：[完整 HTTP 输出](test-results/http-full.txt)、[验证报告](verification.md)、[JUnit 钱包结果](test-results/junit-wallet.txt)。报告记录的是 2026-11-29 的验证，现场展示时说明其日期。

## 项目规格验收映射

编号对应用户提供的项目规格第 11 节。B2–B6 的正式基础验收通过前端操作；HTTP 检查不能代替这些前端操作。八分钟流程展示其中的代表性步骤，完整映射见[需求实现对照](requirements.md)。

| 基础场景 | 展示或证据 |
| --- | --- |
| B1 启动全部容器健康 | 预演执行 Compose，展示 `docker compose ps` |
| B2 注册登录及一人一钱包 | 演示前通过前端完成，现场展示零余额起点；重复开户返回原钱包 |
| B3 充值 100 美元 | 现场 |
| B4 转账 12.50 美元及双方账单 | 现场 |
| B5 提现 20 美元 | 现场 |
| B6 余额不足、自转账、未知用户名 | 已有验收；可替换一个现场故障段展示，错误后余额不变 |
| B7 未登录及其他用户资源 | 三个 API 请求现场展示 |

| Full 场景 | 验证内容 | 八分钟中的位置 |
| --- | --- | --- |
| F1 | 10 钱包、32 线程、2000 次转账，六项不变量 | 保存输出与 JUnit |
| F2 | 100 美元下 20 个并发 10 美元支出，恰好 10 笔成功 | 保存输出与 JUnit |
| F3 | 同键首次并发创建只产生一笔转账 | 保存输出与 JUnit；Admin 按钮是已完成请求的并发重放 |
| F4 | 同键不同金额返回 422 | 保存输出与 JUnit |
| F5 | 原成功响应重放，不再扣款 | 现场并发重放机制与保存输出；自动用例忽略首次响应，未精确注入 TCP 断连 |
| F6 | 顺序及并发支出不能突破 UTC 日额度 | 保存输出与 JUnit |
| F7 | 越权读转账、充值、提现、通知均为 404 | 现场充值代表场景，其他类型看保存输出 |
| F8 | 新流水写入期间游标翻页 | 保存输出与 JUnit |
| F9 | 三次成功充值回调只入账一次 | 保存输出；可选 Duplicate webhooks 加 1 美元充值现场替换 |
| F10 | 错签名和十分钟前时间戳返回 401 | 保存输出；回调为内部接口，验收通过容器内请求验证 |
| F11 | 银行挂起响应且无回调，查询恢复付款结果 | 现场 Hang |
| F12 | 回调与对账竞态，结算一次 | 保存输出及 JUnit 直接并发结算；HTTP 触发不等于精确控制网络同时到达 |
| F13 | 银行宕机时三笔提现仍返回 202，恢复后完成 | 保存输出；可作为专项故障演示 |
| F14 | 拒付恢复余额、保留资金、账本和额度 | 现场 Decline；跨 UTC 午夜另有 JUnit |
| F15 | Kafka 停机时转账成功，恢复后补发事件 | 保存输出；Full 脚本实际停止再启动 Kafka |
| F16 | 同一事件重复投递，每个收件人一条通知 | 保存输出 |
| F17 | 坏消息转死信，后续有效事件继续处理 | 保存输出 |

额外 RES-8：Full 脚本会 SIGKILL 并重启钱包服务，验证持久化待处理操作恢复。它证明钱包进程故障恢复，不代表内存银行重启后仍保留交易，也不是生产高可用测试。

## 业务和实现边界

| 边界 | 当前设置或行为 |
| --- | --- |
| 货币与精度 | 只支持 USD；API、事件和数据库使用整数美分 |
| 单笔金额 | 默认 1–200000 美分，含端点；可配置 |
| 日额度 | 默认 500000 美分；转出与申请提现共享，按 UTC 日期；失败提现释放原日期额度 |
| 余额 | 客户钱包和 PAYOUT_HOLD 不得为负；EXTERNAL_BANK 可为负，是本地对手记账账户 |
| 操作终态 | 转账 COMPLETED；充值提现 PENDING 到 SUCCEEDED/FAILED；终态不可改变，没有取消接口 |
| 请求幂等 | 用户、接口、键三元组；键长 1–64；同键改内容 422，并发处理中 409；记录当前无限期保留 |
| JWT | 有效期 30 分钟；认证服务启动生成密钥，认证重启后旧令牌需要重新登录 |
| 登录限流 | 默认按用户名 60 秒最多 5 次方法内尝试，成功和失败都计数；计数在当前进程内存 |
| 资源隔离 | 非本用户资源返回 404；钱包和通知管理员接口要求 ADMIN |
| 分页 | 默认 20，每页 1–100；使用游标读取更旧记录 |
| 银行超时 | 默认连接与读取超时配置为 3 秒；超时代表未知，不直接失败或退款 |
| 扫描与重试 | 默认扫描间隔 1 秒；领取将下一尝试时间推迟 5 秒；一轮银行处理最多 3 次尝试，含首次 |
| 并发限制 | 银行工作许可为每个 BankGateway 实例 64 个，不是全系统吞吐指标 |
| 熔断 | 失败比例触发暂停调用，等待后有限探测；影响银行处理，不改变已保存的资金结果 |
| 回调 | HMAC-SHA256；最多过去 300 秒、未来 30 秒；时间窗口内的重复仍由结算状态去重 |
| Kafka 与 Outbox | 至少一次传递思路，可能重复发布；通知按 eventId 去重，坏消息转 DLT |
| 银行内存状态 | 按规格使用内存；银行进程重启会丢失它自己的交易记录 |
| UI 重试键 | 活动弹窗内复用，页面重载不恢复未完成表单及其键 |
| 性能取舍 | 系统账户锁和单批发布锁简化一致性；正确性验收不是生产吞吐 SLA |
| 部署范围 | 本地 loopback 入口；模拟银行故障控制接口为演示契约，不能描述成生产银行权限模型 |

## 源码定位

- [WalletController](../wallet-service/src/main/java/dev/wallet/core/WalletController.java)：客户接口与银行回调入口。
- [WalletService](../wallet-service/src/main/java/dev/wallet/core/WalletService.java)：幂等、转账、申请、记账、结算和事件封装。
- [BankGateway](../wallet-service/src/main/java/dev/wallet/core/BankGateway.java)：扫描、领取、银行查询/提交、重试和熔断。
- [BankController](../bank-simulator/src/main/java/dev/wallet/bank/BankController.java)：reference 去重、模拟结算及故障、回调发送。
- [OutboxRelay](../wallet-service/src/main/java/dev/wallet/core/OutboxRelay.java)：Kafka 发布与发送标记。
- [EventConsumer](../notification-service/src/main/java/dev/wallet/notification/EventConsumer.java)：消费、事件去重、通知事务、死信处理。
- [Nginx 路由](../infra/nginx/default.conf)：浏览器请求统一从 edge 进入；银行回调走内部网络地址。
