# TASK-11/12/13 实现与验证记录

本轮在 Windows 工作区完成通知、票据预警与统计后端，并将固定业务、组织管理、安全资料接入桌面。保留学生共用流程执行和自定义配置/录入组件，仅在通知事务及控制器读取处接入扩展。验证日期为 2026-12-01。工作区原有未提交修改未重置，也没有创建代替学生实现的新流程引擎。

## 后端构建

环境为 Java 17.0.17+10、Maven 3.9.11、Spring Boot 3.5.7。仓库根目录执行：

```powershell
. ./scripts/use-java.ps1
./backend/mvnw.cmd -f backend/pom.xml -B -ntp spotless:apply verify
```

最终回显为 `Tests run: 248, Failures: 0, Errors: 0, Skipped: 0`、`0 Checkstyle violations`、`BUILD SUCCESS`。在最初 241 项测试之后补了新入口真实安全过滤链与流程详情测试：Bearer 身份、匿名 401、待确认/停用及强制改密 403、Web 写入 Origin 与会话绑定 CSRF 均覆盖。集成测试发现新通知/统计路由遗漏认证白名单，已同时修复过滤器与 SecurityFilterChain，而不是将端点改成匿名可用。

生成运行包 SHA-256 为 `1258dd4b314fc09e01e837ed2ba8a5815df75ab6b13758bbb45dc36a04b4f1f0`。新增 V8 只增加邮件领取令牌及索引，不改写 V1—V7 已有迁移。

## 真实 MySQL 与 HTTP

执行：

```powershell
python scripts/verify_task111213_mysql.py
```

脚本复用已有 TASK-09/10 黑盒回归，先跑 17 组流程与自定义模板检查，再跑 6 组新增检查。每轮创建独立 MySQL 8.4.7 容器和临时私有附件目录，以独立迁移账号初始化；运行账号为无 DDL 权限的 `approval_app`。运行包先复制冻结，不边构建边验证。

[机器证据](<../../backend/evidence/task111213-mysql.json>)记录最终 23 PASS、0 FAIL、229 次 HTTP 请求及 187 个成功信封检查，并保存运行包和八份迁移的 SHA-256。JVM 使用 Asia/Shanghai，数据库业务时间为 UTC。

新增检查实际验证了：

- 个人数量及三列通过金额与隔离库 SQL 一致；北京日期端点转 UTC，提交空区间不改变当前草稿/待办；管理员没有隐式企业统计权；显式 STATISTICS 授权不产生正文或流程详情权。
- 同字节报销票据在其他草稿中不提示，其他单进入审批后匿名提示，不阻断提交；财务有正文权才给原单链接；驳回源单后排除；管理员无正文权仍为 404。
- 列表旧签名 B 不吞掉后来到达的通知；跨用户或篡改边界 409；并发标记同条已读只推进一次 revision；待办数量相同时申请版本改变仍改变 taskDigest。
- 注入通知写入故障后，申请版本、正式行、流程实例和收件箱推进全部回滚，随后正常重试成功。
- 用隔离截止时间夹具及 200ms 测试扫描间隔触发催办，同一分配只生成一条、不改变申请版本；无 SMTP 配置产生持久待重试任务，不影响业务与站内。生产默认扫描仍为每分钟。

调试中的第二次失败来自测试将中文 JSON 的 Unicode 转义数字误认为用户 ID。已改为严格检查允许字段集合、空匿名链接及禁止元数据字段，未放宽生产预警权限。

## 桌面实现

共同导航保留学生自定义表单入口，新增固定申请、待办/已办、授权列表、冻结流程详情、组织管理、安全资料、通知与统计。固定业务写入用同单串行队列，成功才推进版本；上传可并行，实际绑定再次检查行存在、当前申请 ID 与队列身份。网络结果不明保留原幂等键；409 保留本机输入和意见，不自动重放，合并按稳定 clientKey 逐项处理。删除有绑定行须先明确解绑，不直接丢弃服务端行键。

源码交叉检查修正了审批 URL 错用申请 ID、重复基础详情缺失流程动作、授权撤销错取 userId、部门选择缺失 departmentId，以及上传中创建新申请导致迟到附件错绑的问题。流程详情新增 HTTP 映射，内部复用学生现有 `WorkflowService.detail`。

### 桌面最终门禁

在 `web` 下执行 `npm run check`，Prettier、ESLint、vue-tsc、44/44 Vitest 及 Vite 生产构建均通过。产物 JS 为 170.22 kB（gzip 62.08 kB），CSS 为 29.79 kB。`npm audit --omit=dev` 为 0 漏洞；完整开发依赖仍有 9 项 moderate（minimatch 链），不将运行依赖审计写成全依赖零问题。原有开发链 cross-spawn critical 已用允许范围内的 7.1.2 补丁解决。

### 真实 Edge 桌面冒烟

执行 `python scripts/verify_task13_browser.py`。脚本使用独立 MySQL、冻结后端 jar、冻结 Web dist 临时快照与同源代理，再用 Node 24 内置 WebSocket 驱动本机 Edge CDP，无额外 Playwright 依赖。

[浏览器机器证据](<../../backend/evidence/task13-browser.json>)为 PASS：Edge 158.0.4370.45、1440×1100、7/7 检查、0 运行时异常，退出码 0。检查实际完成了 Cookie/CSRF 登录、我的申请、TRAVEL 草稿创建保存、通知签名边界全部已读、统计 SVG 与金额分列、安全资料保存、退出清理本机草稿后切负责人读取冻结流程、切管理员选择目标 ID 和版本。

SQL 回查确认 `TRAVEL:DRAFT:Browser smoke travel:2`、目的地 `Shanghai`，通知已读已持久化。浏览器准备阶段另有 11/11 真实 MySQL 工作流夹具检查通过，117 次 HTTP、102 次成功信封；这些是独立夹具检查，不加进上述 23 项回归的计数。首轮冒烟曾把 v-show 保留组件误断言为每次切页必须发 GET，改为显式刷新后重新独立运行，未为此放宽生产行为。

截图与 JSON 同批保存，包括[草稿保存](<../../backend/evidence/task13-browser/02-travel-draft.png>)、[通知已读](<../../backend/evidence/task13-browser/03-notifications-read.png>)、[统计](<../../backend/evidence/task13-browser/04-statistics.png>)、[安全资料](<../../backend/evidence/task13-browser/05-safe-profile.png>)、[冻结待办](<../../backend/evidence/task13-browser/06-assigned-workflow.png>)和[管理对象](<../../backend/evidence/task13-browser/07-admin-id-selection.png>)。已核看截图；独立浏览器、代理、后端和容器均在 finally 清理。

### 规格与部署静态回归

`python scripts/verify_specs.py` 通过设计指纹、12 个需求、16 个任务、22 个验收定义以及链接/证据一致性。`python -m unittest discover -s tests -p 'test_*.py' -v` 共 71 项，65 通过、6 项因未设置 DEPLOY_JAVA_HOME 跳过。规格检查和静态检查都不当作整组业务或 Docker 部署验收。

上述构建、浏览器冒烟和全套验收分别记录，不合并计算。

## 运行与交付边界

新接口字段、签名边界、邮件配置和备份暂停方法见[接口与维护约定](<task111213-api.md>)。Compose 增加稳定签名密钥及 SMTP 环境映射。生产必须设置不少于 32 字节的独立 `APP_NOTIFICATION_SIGNING_KEY`，不得提交真实 SMTP 密码。

TASK-11/12 的实现和局部验证完成。外部邮箱送达、邮件时间录像、完整备份协调及恢复仍属于未完成的外部环境/整组部署验收，不将失败重试测试写成真实邮件送达。TASK-13 已有代码集成；TASK-10 的两端交互依赖、桌面完整业务与附件并发/弱网交互验收仍需按既定用例逐项完成。规格检查器明确拒绝 `TASK-13: unfinished dependency TASK-10`，因此按原有规则保留 `planned` 门禁状态并附实现证据，不把 TASK-10 虚改为 done。T01—T22 保持 `NOT_RUN`，本记录不是整组验收报告。

新增直接运行依赖为 `spring-boot-starter-mail 3.5.7`（Apache-2.0）；邮件栈 Angus Mail 2.0.5 使用 `EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0`，不能把整个邮件栈标为 Apache-2.0。桌面依赖以其锁文件及客户端说明为准。
