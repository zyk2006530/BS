# 微信小程序：TASK-14 公共业务集成

本目录使用 uni-app Vue 3 + TypeScript，实际编译目标是 **mp-weixin**，不是 H5。首页保留学生独立实现的动态表单，通过“业务 / 待办 / 通知 / 资料”和“自定义申请”切换；公共工作台放在独立组件，不代写后端 workflow/custom 模块。

## 已接入的本机代码

- 原生 Bearer 登录；随后读取 `/profile` 确定用户身份及待确认/强制改密限制。凭据仅存内存；退出、401、改密清理本机输入、附件选择、队列、意见及同步；重新登录同一账号可以显式恢复未提交的固定业务输入，不自动覆盖服务器。
- 采购、差旅、报销字段及多行明细；枚举用原生 picker，行键稳定、金额/ID/版本保留字符串。支持草稿保存、删除、路线预览、提交；最终校验、金额计算与授权由服务端执行，草稿不强制完整必填。
- 同单保存/绑定/解绑/删稿/提交串行，执行时取最新版本；先持久化不可变 UUID 请求及正文，网络/503 不确定结果须显式原键重试，409 停写保留输入/意见。恢复后按稳定行键与字段明确合并，不整数组覆盖服务器新增行或丢弃服务器附件。
- 原生文件/照片选择、并发上传与串行绑定；已选文件逐个显示状态，可恢复上传/未决绑定、解绑和私有预览。采购报价使用 `QUOTE_EVIDENCE`，报销使用 `EXPENSE_RECEIPT` 并逐附件填写票号；删行后迟到上传不再绑定，文件或请求未决时阻止提交。无票/有票互斥等完整规则仍以服务端校验为准。
- 我的/可读申请、分页筛选、待办、服务端按申请去重的已办、当前节点办理、意见/驳回理由、撤回及历史快照。通知跳转重新鉴权、签名边界全部已读、摘要变化刷新；前台 10 秒轮询、失败退避最多 60 秒，切换自定义页/后台/退出停止定时器。
- 个人/部门/企业授权统计查询（服务端独立权限，失败清除旧结果）、三类已通过金额分列而自定义仅计数量；姓名邮箱、改密撤销会话、驳回后重新申请确认。资料保存使用 `/profile` 的原生兼容 `PUT` 别名，不向微信不支持的 `PATCH` 方法强转类型。

这是本机实现和门禁范围，不代表业务端到端或真机验收。当前没有可用 HTTPS 域名，真实小程序无法进行 API 联调；未把 localhost/IP 作为默认接口，也没有关闭合法域名校验。待实际 HTTPS 接入后逐项验收：各类完整提交流程、多用户审批并发/409恢复、上传与私有预览、通知/授权统计、Android/iOS 真机、五档宽度和 130% 字体、体验版/平台权限。详情/统计先以可读 JSON 展示，关联原单和部门仍需输入已授权 ID；不是完成度已签字的最终交互设计。

## 安装与根 CI

固定 **Node 24.17.0 / npm 11.13.0**。所有直接依赖精确版本，传递依赖由 [package-lock.json](./package-lock.json) 锁定；`.npmrc` 启用 `engine-strict` 和精确保存，使用官方 registry。无需 AppID/域名也能进行编译与无网络单元测试，但不能据此声称微信工具/真机通过。

```sh
npm ci
npm run check
# 仅构建微信小程序：
npm run build:mp-weixin
```

根 CI：`npm --prefix mobile ci`、`npm --prefix mobile run check`。独立脚本：`format:check`、`lint`、`typecheck`、`test`、`build`（与 `build:mp-weixin` 同目标）。没有 H5 构建脚本，没有常驻服务。

## 微信外部接入：必须由用户补充

1. 将 [.env.example](./.env.example) 复制为本地 `.env.local`，填写 `VITE_API_BASE_URL`，格式为纯 `https://你的真实域名`，不含路径、端口、查询、账号。环境变量缺省时，界面明确显示“尚未配置”，且不发送网络请求；不默认 localhost/IP 或虚构域名。Vite 环境变量是公开编译配置，不能放密钥。
2. [manifest.json](./src/manifest.json) 的 `mp-weixin.appid` 已填入用户提供的 `wxb911cea6b9583890`；已登录开发者工具并完成本项目模拟器检查，主体/备案和正式平台权限仍未验证。外层 `appid` 是独立 DCloud 标识，仍留空，不填微信 AppID。
3. 在微信公众平台核实主体/备案认证、HTTPS 证书链以及 `request`、`uploadFile`、`downloadFile` 对应合法域名，并加入平台白名单。
4. 执行构建后，将 `dist/build/mp-weixin/` 导入微信开发者工具。`setting.urlCheck` 固定为 **true**，不可勾选“不校验合法域名、web-view、TLS及HTTPS证书”来冒充通过。不要将本机私有配置文件提交。
5. 添加体验成员，分别记录开发者工具及安卓/iOS 真机实际结果、网络/配置失败反馈；本轮 **NOT_RUN**。后续业务/宽度/130%字体/权限验收不是本壳测试能够替代的。

未填写配置会得到可操作提示，不影响 CI 编译；填写配置后必须重新构建，不能运行时替换域名。

## 开发者工具本机自动化

2026-11-10 已用真实 AppID 完成缺 API 配置页面与重试按钮的模拟器检查；截图和边界见 [VALIDATION.md](./VALIDATION.md)。工具登录与本次项目模拟器可用，不代表主体/备案、HTTPS 接口、体验版或真机验收。

从仓库根目录执行（IDE 安装路径和服务端口按实际调整）：

```powershell
# 先由用户在 IDE 设置中开启服务端口；不关闭合法域名校验。
npm install --prefix .local/wechat-automation --ignore-scripts --no-audit --no-fund --save-exact miniprogram-automator@0.13.0
& 'D:\微信web开发者工具\cli.bat' auto --project "$PWD/mobile/dist/build/mp-weixin" --port 54205 --auto-port 9420
node scripts/smoke_wechat.cjs
```

旧健康壳脚本只验证旧首页；TASK-14 首页已变为登录/工作台，不能用旧脚本结果代表本次集成。集成模拟器应检查登录 UI、原生组件及缺 HTTPS 配置时的明确错误，再以真实合法 HTTPS 分别验证业务链路。所有模拟器记录均不替代真机。输出默认保存在忽略的 `.local/wechat-automation/results`，正式记录另存至 evidence。检查完成后可在 IDE 设置中关闭服务端口；不需要对局域网或公网开放任何端口。

## 兼容组与许可证

registry 元数据实查后选择稳定构建 **3.0.0-5030420261029002**。`@dcloudio/uni-app`、`uni-components`、`uni-mp-weixin`、`vite-plugin-uni` 同版本，其内部 uni 依赖也由锁文件固定；不使用误指向旧版 alpha 的 `latest` 标签。编译插件 peer 指定 **Vite 5.2.8**，内部 Vue 编译器 **3.4.21**，故 Vue 与 `@vue/compiler-sfc` 同为 **3.4.21**。`@dcloudio/types` 是独立版本线，遵守 uni-app peer 固定 **3.4.31**，并非错误地强行与 uni 包同版本。

| 直接依赖                                                                    | 用途                                  | 上游许可证 |
| --------------------------------------------------------------------------- | ------------------------------------- | ---------- |
| @dcloudio/uni-app、uni-components、uni-mp-weixin                            | 原生微信小程序运行/组件/平台          | Apache-2.0 |
| @dcloudio/vite-plugin-uni、@dcloudio/types                                  | 编译及平台 API 类型                   | Apache-2.0 |
| vue、@vue/compiler-sfc                                                      | 与 uni 编译器一致的 Vue 运行时/编译器 | MIT        |
| vite                                                                        | uni peer 固定的构建器                 | MIT        |
| typescript                                                                  | 类型检查                              | Apache-2.0 |
| vue-tsc、@types/node                                                        | SFC/构建单测类型                      | MIT        |
| eslint、@eslint/js、eslint-plugin-vue、vue-eslint-parser、typescript-eslint | 静态检查                              | MIT        |
| prettier                                                                    | 格式检查                              | MIT        |

单元测试使用 Node 24 内置 `node:test`、断言和 TypeScript 去类型执行，不额外安装 Vitest；这样不必让测试器跟随 uni 的旧 Vite peer，亦避免引入旧 Vitest/tinypool 的 critical 告警。

**安全状态：仅开发骨架，不可直接部署生产。** 当前锁定 uni 兼容组仍存在 npm audit 安全告警，`npm audit` 非零；不得把构建通过当作安全通过。主要涉及旧 Vite 开发服务、uni 传递依赖的 SSR/i18n/CLI/网络库，不能笼统声称“全为 dev-only”。不对外开放开发服务器，不导入不可信编译输入，不关闭微信域名校验；生产前需验证上游兼容升级并重新审计。

本轮已将 ESLint 链的 `cross-spawn` 从 7.0.6 同范围升级到 7.1.2，修复 Windows 批处理命令注入 GHSA-ghv9-86vm-4v8m，仅改锁文件一个包、未使用 force；完整 check 再次通过（33 测试及 mp-weixin 构建）。复审 `npm audit` 仍退出 1：53 项（10 low、20 moderate、23 high、0 critical），不是安全验收通过。

残余示例包括框架精确锁定的 `ws` 8.18.0、`adm-zip` 0.5.16、`jimp` 0.10.3 → `jpeg-js` 0.3.7，以及 Vite 5.2.8、Vue/server-renderer 3.4.21、nvue-styler 的 PostCSS 8.5.6。工具插件链与 `dependencies` 中的 uni/SSR/Node 工具链混在同一锁文件，不能全称 dev-only，也不能仅凭 npm 分类断言全部进入微信运行包。npm 建议的部分 uni 修复是重大版本/旧系列替换，不直接采用；需要保持 uni/Vue/Vite 兼容组的上游升级、独立风险复核和回归。构建环境不能接收不可信 ZIP/图片/源码，不开放 Vite 开发服务。

本项目源码尚未获得开源授权（`UNLICENSED`）；第三方许可独立有效。需复核传递依赖许可和安全公告，不能用不兼容升级隐藏构建工具风险。实际测试、告警和外部阻断见 [VALIDATION.md](./VALIDATION.md)。
