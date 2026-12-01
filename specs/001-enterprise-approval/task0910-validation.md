# TASK-09/10 实现复核与修复验证

记录日期：2026-12-01。对象为用户推送的 `task10` 分支，基线提交 `cb38b8a687e77b0abeafe60b842dbbf68361afbb`，以及该提交上的本地未提交修复。本记录不代表新的提交或发布标签。原有报告、PDF 和源稿改动保持不动。

## 实现来源与状态口径

TASK-09/10 的流程、模板和动态表单实现来自学生提交。本轮在用户明确授权后修复已实现业务中的四项缺陷，并补回归测试；没有重写独立模块，也不取消[工程约束](<../../.specify/memory/constitution.md>)的后续独立编码边界。

TASK-09 的共用流程、固定表单正式映射、只读预览、冻结实例、逐节点审批、撤回及显式交接已落地并通过下述后端和隔离 MySQL/HTTP 检查，任务状态记为 `done`。TASK-10 已有后端模板解释器和两端动态界面，记为 `in_progress`：尚未用真实页面执行“通过管理页配置六字段设备借用并完成两端办理”的任务完成条件。HTTP 配置成功与前端构建成功不能替代此项。TASK-11—TASK-15 不因局部集成变为完成；T01—T22 的整组验收仍为 `NOT_RUN`。

## 修复与回归范围

| 问题 | 修复后的约束 | 证据 |
| --- | --- | --- |
| 部门主备都要求主管角色，与组织负责人唯一关系冲突 | 主选仍须有效部门负责人；部门备选及部门节点交接接收人须本部门 ACTIVE、无需强制改密，且不得自审。备选不要求主管角色；财务/企业及指定用户的角色要求不变 | [路线回归](<../../backend/src/test/java/cn/edu/approval/workflow/WorkflowRoutesTest.java>)、[模板人员回归](<../../backend/src/test/java/cn/edu/approval/custom/TemplatePeopleTest.java>)、[责任保护回归](<../../backend/src/test/java/cn/edu/approval/workflow/WorkflowResponsibilityGuardTest.java>)；真实 HTTP 中主管自申由普通员工备选审批，再经财务完成；申请人直接审批返回403 |
| Web 切换账号后残留表单和管理状态 | 登录成功、退出成功或收到401时清除账号相关数据、编辑器、冲突快照及未决写入；退出网络失败不假报退出成功，保留输入 | [页面状态回归](<../../web/tests/session-state.test.ts>)，8项测试 |
| 合法字段名读到 JavaScript 继承属性，校验抛异常 | Web/小程序只读取自身字段，用无原型字典保存输入；`constructor`、`toString`、`hasOwnProperty` 仍为合法字段，不把继承函数当输入或条件值 | [Web 字段测试](<../../web/tests/templates.test.ts>)、[小程序字段测试](<../../mobile/tests/templates.test.ts>)，各新增5项；修复前Web三例能复现 `TypeError: v is not iterable` |
| Web 切换模板沿用旧409冲突 | 先取得目标定义再切换，成功时清除旧冲突及服务端副本；加载失败保留旧输入，未决写入仍阻止切换 | [页面状态回归](<../../web/tests/session-state.test.ts>) |

## 本轮实际执行

环境：Windows PowerShell，Zulu OpenJDK `17.0.17+10`、Maven `3.9.11`、Node `24.17.0`、npm `11.13.0`、Docker Engine `29.9.3`。MySQL 镜像、JAR 摘要及各迁移摘要见[原始结果](<../../backend/evidence/task0910-review-fixes-mysql.json>)。修复测试运行在本地未提交工作树，不能只检出上述提交便期待得到相同JAR摘要。

| 检查 | 结果 |
| --- | --- |
| 后端 `spotless:apply verify` | PASS：214项测试，0失败/错误/跳过；格式、Checkstyle、编译和打包通过 |
| Web `npm run check` | PASS：格式、ESLint、类型检查、34项测试及生产构建 |
| 小程序 `npm run check` | PASS：格式、ESLint、类型检查、27项测试及 mp-weixin 构建 |
| 隔离 MySQL + 冻结 JAR + 真实 HTTP | PASS：17/17组检查；应用运行账号无DDL权限，验证后关闭应用并清理测试容器 |

构建前对两端执行了 Prettier 格式化。小程序构建提示当前构建未配置 AppID，uni 统计不可用；本轮没有验证微信开发者工具、合法域名、HTTPS 或真机。历史模拟器证据不能替代当前版本运行结果。

MySQL 验证覆盖：空库全迁移和最小权限；策略发布及配置版冲突；普通部门备选闭环；采购/报销5000.00与5000.01、差旅20000.00与20000.01边界；并发同键提交与旧版拒绝；正式映射/附件映射故障回滚及原键恢复；WAITING阅读、顺序处理和终态权限；驳回/撤回与重放；审批乐观并发；WAITING/PENDING显式交接及旧人拒绝；六字段模板发布和不可变版本；非法条件定义；动态字段、精度、日期、单选及附件校验；旧版提交/停用边界；终态原单同版与确认跨版复制及源单不变。

复现（仓库根目录；Docker daemon可用且其CLI在PATH）：

```powershell
. ./scripts/use-java.ps1
./backend/mvnw.cmd -f backend/pom.xml -B -ntp verify
npm --prefix web run check
npm --prefix mobile run check
python scripts/verify_task0910_mysql.py --json-out backend/evidence/task0910-review-fixes-mysql.json
python scripts/verify_specs.py
python -m unittest discover -s tests -p "test_verify_specs.py" -v
git diff --check
```

[集成脚本](<../../scripts/verify_task0910_mysql.py>)使用一次冻结的私有 JAR 副本，不在运行期间调用 Maven。用户身份由隔离 SQL 夹具准备；部门备选仅赋员工角色，不能靠直接写入第二个主管角色掩盖组织约束。策略、模板和业务动作通过真实 HTTP 验证。证据不保存密码、会话或CSRF。

## 文档同步检查

本轮同步需求、技术计划、验收反例、任务状态、机器证据索引及入口/差距说明。`python scripts/verify_specs.py` 已通过，覆盖设计PDF指纹、12组需求、16任务、22验收定义、依赖、状态、证据及链接；检查器26项单元测试通过，`git diff --check` 无空白错误。新增记录通过TASK-09/10的evidence索引挂接，不改固定的基线文档集合，也未放宽检查器规则。

## 未完成的整体验收

- TASK-10 的真实管理页面配置和两端完整业务交互；小程序真机、五档宽度/130%字体、相机/文件拒绝、弱网及账号切换交互。
- TASK-11/12 的完整通知、SMTP收件、催办、统计及跨单预警验证。
- 生产 HTTPS/反代、完整 Compose 启动、同批数据库及附件备份恢复，以及10000单/20 VU性能和完整配置发布竞争验收。
- T01—T22 的逐例证据收集与最终判定。上述17组检查和局部单测不自动把整组T编号置为PASS。
