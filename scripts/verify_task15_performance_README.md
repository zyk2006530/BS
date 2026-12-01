# TASK-15 本机性能复测入口

本目录的验证程序不运行 Maven，不修改业务实现，不给业务数据库账号追加权限。它们复制当前成品 JAR 到临时目录，记录 SHA-256，使用随机名独立 MySQL 8.4.7 容器、运行账号 `approval_app` 和临时私有附件目录；退出后终止 Java、删除容器和临时目录。禁止把程序指向生产数据库。

## 工具与命令

主测试使用 Grafana 官方 k6 v2.4.0 可移植 Windows 版本，不全局安装、不修改 PATH。

- 官方发布页：<https://github.com/grafana/k6/releases/tag/v2.4.0>
- Windows ZIP：<https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-windows-amd64.zip>
- 官方校验表：<https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-checksums.txt>
- ZIP SHA-256：`aaa90b3afc336faf90172c7addf45c4f41305f6f188e3d564f79466e80ac68e3`

下载后先核对校验表和 ZIP 摘要，再解压到 `.local/k6-task15/`。默认工具位置是 `.local/k6-task15/k6-v2.4.0-windows-amd64/k6.exe`，也可用 `--k6` 显式指定。Java 17 通过 `JAVA_HOME` 或工程已有 `.local` JDK 查找；Docker daemon 必须可用。

```powershell
# 只检查测试程序能否运行，绝不能用它代替完整窗口
python scripts/verify_task15_performance.py --warmup 2 --duration 3 --vus 2 --json-out backend/evidence/task15-performance-k6-smoke.json

# 正式本机窗口：读、提交、审批分别 20VU，预热120秒后测量300秒
python scripts/verify_task15_performance.py --json-out backend/evidence/task15-performance.json

# 主测试结束后运行；不得与主测试并行制造额外主机扰动
python scripts/verify_task15_performance_supplemental.py --attachment-warmup 120 --attachment-duration 300

# 下载结束后再顺序运行上传/绑定，避免并行干扰
python scripts/verify_task15_performance_upload_bind.py
```

## 数据与负载解释

1. 先通过现有真实 HTTP harness 建立身份、策略、模板和四类型业务样本，要求 17 组原回归全部通过。这里的 SQL 身份初始化是隔离 fixture，不当作管理页面验收。
2. 以 HTTP 样本克隆历史申请至总数 **10,000**，复制相应正式正文、报价/费用、流程、节点、审批记录及文件绑定，涵盖三部门、四类型和多种状态。克隆由 SQL 准备，**不计作 10,000 次成功提交**。历史 JSON 快照保留源身份/引用，不是完整生产数据生成器；三部门历史分布不等于三个部门所有当前身份均完成闭环。
3. 读场景轮换本人列表、授权列表、详情、流程历史、待办、已办、通知、通知摘要、个人统计。20VU 是同时运行该混合读取场景，不是每个端点各 20VU。分页只测首页20条，不能证明所有筛选、深分页或企业统计均达标。
4. 提交与审批分测。每个 VU 通过 HTTP 新建并保存自己的差旅草稿，然后提交；审批场景再依次执行实际部门/财务两级批准。`setup.create/save/submit` 分列统计，不混充被测动作。20VU 指完整办理迭代，并非绕过真实前置环节、始终有20个同时在途提交或批准请求。该写压测仅覆盖 TRAVEL，不证明采购/报销/自定义提交性能。
5. 每个 HTTP 响应均记录类别、状态、请求追踪号、请求键、耗时和错误码。证据不含密码、令牌、Cookie、CSRF、完整请求/响应正文。P50/P95 采用最近秩法，**包括失败样本**；409/503、网络失败不删除。预热与测量按请求开始时间分组，跨边界完成的请求仍归其开始组，末尾允许40秒完成在途请求，不在完成时擅自缩短延迟。
6. 主程序的 `threshold_results` 仅是指定端点/场景的本机局部门槛，读取 P95≤1000ms、提交/批准 P95≤2000ms，并另列零错误检查。总 verdict 始终保留局部验收语义，不能据此将 TASK-15 或 T01—T22 标记全部完成。

## 补充场景

- 22 个独立客户端在同一屏障释放：20 张独立申请真实提交，以及管理员配置发布和节点交接。两个管理请求故意读取相同全局配置版本，因此合法409必须单列，不能等同于提交成功或服务错误；不自动重试409。503只在服务标记可重试、存在幂等键时原键重试。数据库核对每张申请恰有一个正式实例与一次提交历史。
- 生成有效1024×1024随机RGB PNG（约3MiB），真实上传、绑定、提交后，另以20个Python闭环线程测下载。预热/测量分开，每次完整读取并校验SHA-256。附件引擎和网络/摘要开销明确不同于主测试的k6，不把它混入列表P95。

- 独立上传/绑定使用官方k6：20VU、预热120秒、测量300秒，每VU持有独立新草稿并串行上传、绑定约3MiB PNG。每VU迭代间隔65秒，在不修改30次/账号/分钟安全限制下，总上传约20次/账号/分钟；该结果不是无限吞吐。最多140文件、440,688,500字节，硬上限512MiB，临时盘不足2GiB则拒绝启动。每次上传校验服务返回SHA-256，错误同样保留。
- 原主测的MySQL `SHOW GLOBAL STATUS`没有返回`Innodb_deadlocks`，因此不能解释为死锁为0；独立上传场景改读`information_schema.INNODB_METRICS`的`lock_deadlocks`与`lock_timeouts`，只能用于该次独立run，不能追补已清理主库的历史。

## 证据与边界

主 JSON 附环境、迁移摘要、JAR摘要、数据库参数、MySQL锁等待/死锁计数、JVM/MySQL资源采样、分类统计、门槛判断和清理结果。相邻 `-requests.jsonl` 保留脱敏逐响应记录。补充JSON另存竞争时序、重试及数据库对账、逐次附件摘要核对。

本机使用原生Java HTTP和Docker映射MySQL端口，没有HTTPS、Nginx与三常驻服务整体部署路径。主机可能与其他验证、构建或容器共享，采样不是独占硬件基准。只展示一个代表性SQL计划，不声称已捕获全部MyBatis查询的最终计划。需要正式交付时，仍须在目标部署、目标硬件上补齐四类型写负载、全部关键查询/筛选和生产级历史分布。不能通过降低阈值、取消授权、忽略错误或使用SQL代替被测成功动作获得“通过”。
