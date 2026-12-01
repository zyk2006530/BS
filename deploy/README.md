# 本机开发部署与 TASK15 验证

## 2026-12-01 当前验证结论（先读）

本页后半部的 TASK-01/02/03 骨架说明保留为历史配置依据；其中“审批 API 尚未实现”等叙述不是当前代码结论。现在 `db` profile 已加载身份、业务、流程、附件、通知和统计，不存在另一个需要打开的业务 profile。健康控制器仍返回 `UP/SKELETON/businessReady=false`，探针与真实实现一致，不能把健康检查当作业务就绪证明。

- Docker Engine **29.9.3**、Compose **v5.7.0** 可用。使用随机 `approval-task15-<10位随机十六进制>` 项目、临时随机凭据、独立卷、随机回环 Web 端口执行了 `config --quiet`。
- 完整 `build` 已实际尝试，但固定 Temurin 镜像的 Docker Hub OAuth 请求超时：`failed to fetch oauth token: Post "https://auth.docker.io/token": dial tcp 199.59.148.246:443: connectex: A connection attempt failed`。未替换未审查镜像/摘要、未改 Docker/用户网络配置。**完整 Compose 启动、迁移门禁、Nginx 后业务 HTTP、恢复后鉴权附件下载尚未通过**，原始状态见[完整栈尝试](<../backend/evidence/task15-compose.json>)。不能用以下冷备测试将 T15 升为 PASS。
- 固定 MySQL/Nginx 镜像本地已有，因此另做了真实 Docker **下层冷备恢复验证**：独立 MySQL 写入测试 SQL 行，私有卷写入32字节测试文件；停止该项目 MySQL 后同批归档两个卷；恢复到第二随机项目的空卷，重新启动 MySQL，SQL 行及文件逐字节一致。文件 SHA-256 为 `c73d7e5bb0b79dc84a965a4d4c356fd1b850b435a86af16887cf9d5031adb904`。这是卷内读取，**不是业务附件 HTTP 下载**。批次/摘要/清理结果见[冷备实测](<../backend/evidence/task15-cold-volumes.json>)。
- 现有 `NotificationMaintenance.setPaused`、`FileMaintenance.setPaused` 只有 Java 内部入口；没有外部协调器阻断所有写入/上传及等待所有实例在途操作。因此这里只提供**全停应用和 MySQL后的离线冷备**；在线维护备份仍未完成，不以租约过期替代结束证明。完整栈脚本还要求停应用后数据库 `mail_delivery` 的 `PROCESSING` 为零，不满足即中止。
- 生产 HTTPS、合法域名、SMTP 外部送达、真机、10000单/20VU性能均为 `NOT_RUN`，没有伪造完成结论。

### 可重复运行的隔离验证

已有 jar/dist 后运行，不调用 Maven，不读取 `deploy/.env` 或用户凭据：

```powershell
python scripts/verify_task15_compose.py
# 镜像可用后才有机会执行完整栈业务、重启、离线成组恢复及鉴权下载；当前网络阻断。
python scripts/verify_task15_cold_volumes.py
# 仅 MySQL SQL 行与私有卷字节的真实冷备回环，不是完整业务验收。
python -m unittest discover -s tests -p test_task15_backup.py -v
```

脚本会删除**自己创建**的随机项目容器、网络、卷及临时目录；不删除用户或生产数据。隔离测试的归档也随临时目录清理，只保留不含凭据的 JSON 证据。生产绝不能照抄测试脚本的 `down --volumes`。

### 离线批次工具的安全约束

[离线工具](<../scripts/task15_offline_backup.py>) 是隔离实验用的 fail-closed 基础设施，尚不是任意生产项目备份命令。仅允许上述随机项目名：

1. 全部 Compose 容器必须 `exited/created`，两个卷的 Compose 项目标签匹配；任何运行容器（包括不属于项目的容器）挂载任一卷时拒绝。冷备要求 MySQL 也停止。必须先在受控窗口撤入口、等待应用结束、停止所有应用实例，不能有外部写卷者；检查无法消除有管理权人员同时启动容器的竞争，操作期间必须独占该隔离项目。
2. 使用固定 Nginx 的 `tar` 工具，无网络、源卷只读；不在宿主机解压归档。数据库与附件各一份 tar，同批记录长度、SHA-256、迁移版本及精确 MySQL 镜像；最后写 `COMPLETE`，不完整批次不可用。真实冷备下层测试无 Flyway，所以证据明确标注“不主张迁移验证”。
3. 恢复先核对整批标记、格式、精确 MySQL 镜像、每个归档长度/摘要，再验证**两个目标卷都为空**，之后才写卷。不自动覆盖、清空或删除目标；恢复失败或成功都不自动启动应用。
4. `COMPLETE` 与摘要只检查完整性，不是签名或来源认证。只恢复可信、受限存储的批次，归档含数据库/私有文件，须外部加密和权限保护且绝不入 Git；不接受攻击者可写入的归档。冷物理备份仅允许这里锁定的 MySQL 版本，不作跨版本迁移。
5. [12项安全单测](<../tests/test_task15_backup.py>) 覆盖缺完成标记、坏摘要、错镜像、缺归档、不安全项目名、项目运行/外部运行挂载、非空目标、整批先验及不自动启动。模拟 Docker 的单测不是容器实测；真实冷备结果单列。

工具提供 `validate <batch-dir>`、`restore <batch-dir> --project <isolated-project>`；备份由验证脚本调用 `backup(project, folder, migrations)`，因为迁移元数据应在停数据库之前由受控协调器采集，不能凭空填写生产版本。完整栈验证脚本在网络恢复前整体业务分支尚未执行，不能把代码存在写作功能已验收。

---

# TASK-01/02/03 开发部署配置（历史说明）

这是三常驻服务加一次性迁移作业的开发配置，不是完成的审批产品。TASK-03 已提供身份/资料 API，调用和凭据协议见[后端说明](<../backend/README.md>)。健康接口仍为 `GET /api/v1/health`，预期为 `{"status":"UP","stage":"SKELETON","businessReady":false}`；`status=UP` 只说明进程及骨架接口能回应，`businessReady=false` 明确完整审批 API 尚未就绪。MySQL ping 也只检查进程，不证明迁移、权限或业务数据正确。

**仅绑定 `127.0.0.1:8088` 的开发 HTTP，不是生产 HTTPS。** 不可直接改成公网监听当作生产交付，不能用于小程序合法 HTTPS 域名验收。TASK-02 已加入 18 张基础表、幂等迁移、三部门五角色、独立业务/迁移账号和可选演示数据；采购/差旅/报销固定校验及私有文件 API 已实现，见[附件契约](<../specs/001-enterprise-approval/private-files-api.md>)；提交审批流程、两端业务 UI 和 T15 整体部署验收仍未完成，不能借数据库容器启动宣称 T15/T21/T22 已通过。

## 文件与版本

- [开发 Compose](<compose.yaml>) 使用 JSON（YAML 的子集），便于标准库静态测试可靠读取；用 Compose 的 `-f` 显式指定。
- [后端 Dockerfile](<backend.Dockerfile>)、[前端 Dockerfile](<frontend.Dockerfile>) 均为 **artifact-first**，Docker 内不临时下载 Maven/npm 依赖，也不以未锁定构建工具重新编译。构建上下文用各自同名 `.dockerignore` 白名单排除环境文件与其他材料。
- [Nginx 配置](<nginx.conf>) 只公开静态 `dist` 和同源 `/api/` 代理，保留 API 完整路径；覆盖而非追加客户端来源头；没有附件卷或静态附件 alias。
- [Java 健康探针](<HealthProbe.java>) 直接使用 JDK 17 自带 HTTP API，检查 HTTP 200 及完整的三字段骨架响应，不依赖镜像是否带 curl/wget。故镜像刻意选择 **JDK，不是 JRE**。该探针将来启用业务时必须随健康契约显式修改，不把 `businessReady=true` 错当成本阶段响应。

| 项目 | 精确版本/镜像 | 用途与许可 |
| --- | --- | --- |
| 主机 Java | 17.0.17+10；本机编译验证可使用 Zulu 17.62.17 | 后端编译；OpenJDK GPL-2.0 with Classpath Exception |
| Maven | 3.9.11 | 主机编译；Apache-2.0 |
| Spring Boot parent | 3.5.7 | 后端依赖基线；Apache-2.0 |
| Node.js / npm | 24.17.0 / 11.13.0 | 主机前端构建；Node MIT，npm Artistic-2.0，依赖各依其许可 |
| 后端基础镜像 | `eclipse-temurin:17.0.17_10-jdk-jammy` | OpenJDK；镜像脚本及 Ubuntu 基础包另有各自许可 |
| 前端基础镜像 | `nginx:1.28.0-alpine3.21` | Nginx BSD-2-Clause；Alpine 各组件依其许可 |
| 数据库镜像 | `mysql:8.4.7` | MySQL 8.4 LTS，GPL-2.0，依赖包另有各自许可 |
| 本地构建镜像 | `approval-backend:0.1.0-skeleton` / `approval-frontend:0.1.0-skeleton` | 本项目构建产物；不表示已发布到 registry |

现在同时锁定**完整版本标签与多架构 OCI index digest**。2026-11-10 最初网络请求出现 `WinError 10060` / Docker Hub `fetch failed`；用户确认网络恢复后，于北京时间 11:02—11:05 重新请求官方 `registry-1.docker.io`，三个标签均返回 HTTP 200。对响应原始字节计算的 SHA-256 与 `Docker-Content-Digest` 响应头逐项相同，且每个 index 均包含 Linux amd64 / arm64。以下摘要已写入 `FROM` 和 Compose 的 `tag@sha256:...`：

| 镜像 | 已核对的多架构 index digest |
| --- | --- |
| Temurin 17.0.17_10-jdk-jammy | `sha256:73c73439d25b953b34e0065172ad8ce01bea5bc8fc25158f0eeecb4c06d14fed` |
| Nginx 1.28.0-alpine3.21 | `sha256:30f1c0d78e0ad60901648be663a710bdadf19e4c10ac6782c235200619158284` |
| MySQL 8.4.7 | `sha256:0426ec38c7a10aa45ba383887df7878f74ee70e2fd589c7b69207f3577901903` |

[镜像锁定记录](<image-lock.json>) 保留时间、官方 URL、响应头摘要、长度、平台；[原始 index 响应](<registry/>) 保留未经重序列化的响应字节，静态测试离线重新哈希并拒绝证据或 digest 被篡改。这里核实的是 registry 元数据；**锁定核验本身没有拉取镜像层、构建镜像或运行容器**，不证明运行兼容性、安全扫描或供应链签名验证。可手动只读复核网络上的标签是否仍对应已锁定摘要：

```powershell
python deploy/verify_image_lock.py
```

[核验脚本](<verify_image_lock.py>) 只依赖标准库，默认不改文件、不打印临时 registry bearer token；标签漂移、非 index 或摘要不一致会失败。`--capture` 是显式更新同一锁定摘要的原始证据，不会自动接受漂移的新摘要。官方镜像信息：

- [Temurin 官方镜像](<https://hub.docker.com/_/eclipse-temurin>)
- [Nginx 官方镜像](<https://hub.docker.com/_/nginx>)
- [MySQL 官方镜像](<https://hub.docker.com/_/mysql>)

镜像许可表不是完整 SBOM 或法律结论；发布前保留镜像、依赖和基础系统许可通知，并进行漏洞扫描。精确版本保证本阶段可追踪，不代表永久安全或允许跳过补丁评估。

## 开发启动（迁移已验证，整体 Compose 尚未启动）

前提：已安装并运行支持 Linux 容器的 Docker Engine / Docker Desktop，且 Docker Compose v2 支持 `service_healthy` 和 `service_completed_successfully`；能访问上述 registry；磁盘有卷空间。TASK-02 用一次性 MySQL 容器完成了迁移、权限和演示数据的直接验证，但尚未执行本文件的 `docker compose up` 整体启动；不要把直接容器测试当作 T15 通过。仓库根目录执行：

```powershell
. ./scripts/use-java.ps1
.\backend\mvnw.cmd -f backend/pom.xml -version
node --version
npm --version
# 分别核对 Java17.0.17+10、Maven3.9.11、Node24.17.0、npm11.13.0。
.\backend\mvnw.cmd -f backend/pom.xml clean verify
npm --prefix web ci
npm --prefix web run check
npm --prefix web run build
```

构建成功后应存在 [后端 jar](<../backend/target/approval-backend-0.1.0-SNAPSHOT.jar>) 和 [前端构建目录](<../web/dist/>)。缺少任一产物时 Docker `COPY` 必须失败，不使用空页面或假 jar 兜底。后端产物由 Spring Boot Maven 打包生成。

```powershell
Copy-Item deploy/.env.example deploy/.env
# 使用本地编辑器填写 deploy/.env：三个独立强随机密码及至少32字节随机APP_CSRF_SECRET；账号名固定为 approval_app / approval_migrator，不在此处改。
# 不在命令行输入密码，不提交该文件；本地文件权限也应限制。
docker compose --env-file deploy/.env -f deploy/compose.yaml config --quiet
docker compose --env-file deploy/.env -f deploy/compose.yaml build
docker compose --env-file deploy/.env -f deploy/compose.yaml up -d
docker compose --env-file deploy/.env -f deploy/compose.yaml ps
Invoke-RestMethod http://127.0.0.1:8088/api/v1/health
```

[环境示例](<.env.example>) 的密码和CSRF密钥为空，Compose 通过 `${VAR:?message}` 在缺失或空值时拒绝配置。密钥不足32字节时后端拒绝启动。仅本机HTTP示例使用 `APP_COOKIE_SECURE=false` 与精确 `APP_WEB_ORIGIN=http://127.0.0.1:8088`；生产必须改为真实HTTPS源并设 `APP_COOKIE_SECURE=true`，不能复用此HTTP例外。当前身份服务只采用直连 `remoteAddr`，不信任客户端的 `X-Forwarded-For`/`X-Real-IP`：经Nginx访问的用户共享代理IP限流桶，限制偏保守，不得声称已完成生产逐用户IP代理识别。部署生产可信代理前需单独做可信地址配置与伪造头反例。不要运行或粘贴会打印解析后环境的 `docker compose config`（不带 `--quiet`）/ `docker inspect`，也不要把 `.env` 或数据库凭据附进日志。环境变量仍可被有 Docker 管理权限的本机操作者查看，因此本配置不能替代生产 secrets 管理。

在浏览器打开 `http://127.0.0.1:8088`，确认页面显示骨架/业务不可用，健康 JSON 保持上述三字段。前端依赖后端骨架健康，后端依赖 MySQL 进程健康，并等待一次性 `migrate` 服务成功；迁移失败时 `migrate` 非零退出，后端不会启动。**`businessReady=false` 仍表示审批 API 未实现**，迁移成功只说明基础表和种子就绪。

数据库仅加入 `internal: true` 的 `data` 网络，无任何宿主机 `ports`。前端只在 `app` 网络，不能直接访问数据库；后端桥接二者。数据库字节持久到私有 `mysql-data` 命名卷，附件到仅后端挂载的 `uploads` 命名卷，Nginx 不共享该卷。MySQL 首次启动执行 [账号初始化脚本](<mysql/init/01-accounts.sh>)，创建固定业务账号 `approval_app` 和迁移账号 `approval_migrator`；初始时业务账号只有 `USAGE`，随后由 `migrate` 服务执行 Flyway V1/V2/V3，V3 才逐表授予业务账号最小权限。审计表只授予 `SELECT, INSERT`；`approval_record` 属于 TASK-09，尚未创建，届时必须追加同样的只读/追加授权。长运行后端不持有迁移账号，且 `SPRING_FLYWAY_ENABLED=false`。Compose 默认不启用 `demo` profile；生产迁移只创建三部门、五角色和配置，不创建演示用户。

需要演示数据时，必须使用独立数据库/卷，不能把演示账号写进生产库。可在一次性容器中显式激活 `db,demo` profile（密码只从环境读取）：

```powershell
docker compose --env-file deploy/.env -f deploy/compose.yaml run --rm -e APP_DEMO_PASSWORD="$env:APP_DEMO_PASSWORD" migrate --spring.profiles.active=db,demo,migrate --spring.main.web-application-type=none
```

该命令只是演示环境示例；若 Compose 项目未配置 `APP_DEMO_PASSWORD`，`DemoDataInitializer` 会拒绝空密码。演示库应与生产使用不同 Compose 项目名/卷，并单独清理。

已有数据库卷再次启动不会按新 `.env` 修改旧密码。要轮换凭据应使用受控数据库操作并同步配置；不要误删卷修复。停止开发栈保留数据：

```powershell
docker compose --env-file deploy/.env -f deploy/compose.yaml down
```

**不要带 `-v`**，它会删除数据库和附件卷。当前没有备份/恢复交付，不能把命名卷存在或容器重启替代成组恢复与真实附件下载验证。

## 本阶段验证与缺口

静态测试：

```powershell
python -m unittest discover -s tests -p test_deploy_skeleton.py -v
```

[部署测试](<../tests/test_deploy_skeleton.py>) 全部使用 Python 标准库。静态正例及反例防止数据库/后端裸露、HTTP 公网绑定、数据库外网、默认/空密码开关、root 业务账号、可变镜像标签、公共附件卷/alias、未审查的 SQL 初始化挂载、错误健康命令和不可信反代地址链；不会假装启动 Docker。账号脚本和 V3 授权的固定内容另有静态断言。需要真正验证 Java 探针时设置本机 JDK 路径：

```powershell
$env:DEPLOY_JAVA_HOME = '你的JDK17目录'
python -m unittest discover -s tests -p test_deploy_skeleton.py -v
Remove-Item Env:DEPLOY_JAVA_HOME
```

这组附加测试真实调用 `javac --release 17`、`java` 和一次 source-file mode，对短暂的本机 `127.0.0.1:8080` HTTP 测试夹具验证成功、重排空白、错误状态、错误阶段、业务已就绪、畸形/重复字段和超大响应；结束关闭 HTTP 测试夹具，编译文件仅放临时 `.local` 并清理。端口占用会真实失败，不抢占、不伪造通过。这是探针单元测试，不是实际 Spring Boot/Docker/MySQL 集成证明。未设置 JDK 环境变量时附加测试明确 SKIP，而不是记 PASS。

| 检查 | 真实状态与边界 |
| --- | --- |
| 配置静态正反例 | PASS：2026-11-10 实际执行 37 项，其中 6 项 Java 探针因未设置 `DEPLOY_JAVA_HOME` 明确 SKIP；含原始 index 哈希与 digest 锁定；见[验证记录](<validation.md>) |
| Java 探针编译及 HTTP 单测 | PASS（条件性）：Zulu17.0.17+10 下 6 项实际执行通过；本次默认运行因未设变量跳过，不代表 Temurin Linux 镜像实测 |
| registry manifest / digest | PASS：三个官方多架构 index HTTP 200，响应字节 SHA-256 与响应头相等，已锁定 tag@digest |
| 镜像拉取 / MySQL 容器运行 | PARTIAL：MySQL 8.4.7 已拉取并用于迁移、账号权限、演示数据和重启测试；Temurin/Nginx 镜像构建与完整 Compose 未运行 |
| Compose config | PASS：2026-11-10 用临时环境变量执行 `config --quiet`；build、Nginx `-t`、空环境 up 未运行，`migrate` 服务门禁只有静态测试 |
| Compose build / 整体启动 | NOT_RUN；本次尝试构建后端镜像时 Docker Hub 元数据请求超时，未构建镜像，也未启动整体栈 |
| MySQL 初始化/迁移、最小权限、重启持久 | PASS（TASK-02 范围）：11 项真实 MySQL 检查通过，证据见 [TASK-02 记录](../specs/001-enterprise-approval/task-02-validation.md)；附件持久/下载不在本次范围 |
| 生产 HTTPS / 可信反代 / Secure Cookie | NOT_RUN；本配置不是生产 HTTPS，需单独生产配置和证书 |
| AppID/主体/合法域名/体验成员、安卓/iOS真机、SMTP收信 | NOT_RUN；须用户提供平台/域名/证书/设备/SMTP条件 |
| 采购、流程、自定义、T15/T21/T22业务验收 | NOT_RUN；健康/配置/数据库测试不证明业务已交付 |

生产部署还必须有受控迁移门禁、独立迁移账号/最小权限、证书与 HTTPS、可信来源清单、私有文件鉴权、持久任务、脱敏日志、成组备份恢复和真实业务回归；不要把本文件中的开发便利当作这些完成条件。
