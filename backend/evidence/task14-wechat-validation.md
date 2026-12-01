# TASK-14 微信开发者工具有限验证

验证时间：2026-12-01，范围为当前工作树的真实微信开发者工具模拟器，不是 Android/iOS 真机验收。构建摘要、系统原始返回值、实际页面文本和限定结论均保存于同前缀 JSON。

## 已核实的接入条件

- 用户开启的服务端口为 `127.0.0.1:54205`。对应进程为 `D:\微信web开发者工具\微信开发者工具.exe`，官方 CLI `islogin --port 54205` 返回 `{"login":true}`。
- 官方 CLI `auto --project <仓库>/mobile/dist/build/mp-weixin --port 54205 --auto-port 9420` 返回自动化端口 9420，并确认使用真实 AppID `wxb911cea6b9583890`。
- 实际构建配置为 `compileType=miniprogram`，项目配置和本机私有项目配置的 `setting.urlCheck` 均为 `true`。验证脚本只读检查这些值，不写配置，不关闭合法域名、TLS 或证书校验。
- 使用已隔离安装的官方 `miniprogram-automator` 连接回环地址，不创建假接口、不 mock `wx.request`、不注入假登录状态或假业务数据。

## 基线实际交互

`task14-wechat-baseline.json` 与 `task14-wechat-baseline-initial.png`、`task14-wechat-baseline-missing-https.png` 对应 14:43 的现有学生动态表单页：

1. 重新进入真实 `pages/index/index`，显示“自定义申请”“模板驱动录入 · 顺序审批”“账户登录”。
2. 输入非真实账号占位值并实际点击“登录”。页面显示：“尚未配置 VITE_API_BASE_URL。请配置已备案且加入微信 request 合法域名的 HTTPS 域名后重新构建。”没有把登录或任何业务动作记为成功。
3. 本次有界导航/输入/点击期间捕获的异常和 error 级 console 为空。
4. 工具返回 `platform=devtools`、模拟型号 `iPhone 12/13 (Pro)`、逻辑窗口 `390×753`、基础库 `3.17.6`。其中 `system=iOS 10.0.1` 是模拟器返回值，不构成 iOS 真机证据。截图像素尺寸与逻辑窗口不同，不能据截图文件像素宣称完成宽度适配。
5. 14:45 补采官方 Element 的 size/offset/style：登录按钮 `324×44`，两个输入框各 `324×48`，正文/输入/按钮计算字号 `16px`，页面标题/说明左边距 `16`。这只说明当前 390 宽入口控件的采样值，不代替其他宽度、130% 字体或键盘安全区验收。

用户已确认暂时没有 HTTPS 域名，当前仅推进本机有限验证；未再探测外部域名、未建立公网隧道。

## 冻结集成构建复验（15:04）

mobile 集成完成最终检查并冻结 `dist/build/mp-weixin` 后，使用同一官方连接重新加载和交互，另存 `task14-wechat-integrated.json`、`task14-wechat-integrated-initial.png`、`task14-wechat-integrated-missing-https.png`，执行退出码 0，结论为 `PASS_LIMITED_SIMULATOR_ONLY`。

- 首页真实显示“企业审批”“采购 · 差旅 · 报销 · 自定义申请”“账户登录”。产物 `pages/index/index.js` SHA-256 为 `b8c1f6b37241b5fda1aced0cbe1c59c7ffc283c1fcff5be508c9e31e121b956f`，与集成人冻结时提供的摘要相同。
- 实际输入并点击登录后，仍明确显示缺少 `VITE_API_BASE_URL` 的可操作提示；没有构造登录成功状态，没有尝试 localhost 或公网隧道。
- 项目及私有配置 `urlCheck:true`，运行期间捕获异常和 error 级 console 均为空。
- 当前 390×753 模拟窗口中，登录按钮 324×44、输入框各324×48、正文/控件16px、页说明左边距16；屏幕可见内容没有明显横向溢出。仅覆盖未登录入口，不覆盖登录后业务布局、权限提示或相机权限交互。
- 15:06 冻结构建修复了顶部原生导航标题；15:07 重新通过官方 CLI auto 加载后，最终截图已确认导航栏与正文均为“企业审批”。页面配置 `pages/index/index.json` SHA-256 为 `40a16a2f8c99bfaa3301cdcedad661116057c56e2ae768034857d77c6d17a483`。最终 JSON 与两张 PNG 已替换为15:07重验结果。
- 工具重载后的第一次立即连接曾返回 `Cannot destructure property 'rawPath' of 't.getPageMetaByWebviewId(...)' as it is null.`，发生于页面元数据未就绪阶段；重连后同一冻结产物完整通过，未靠改业务源码或mock消除错误。

## 复现

在仓库根目录执行：

```powershell
& 'D:\微信web开发者工具\cli.bat' islogin --port 54205
& 'D:\微信web开发者工具\cli.bat' auto --project "$PWD/mobile/dist/build/mp-weixin" --port 54205 --auto-port 9420
node scripts/verify_task14_wechat.cjs
```

默认前缀是 `task14-wechat-baseline`，可通过 `WECHAT_EVIDENCE_PREFIX=task14-wechat-integrated` 为冻结的新构建另存证据。脚本记录四个产物 SHA-256，90 秒截止，结束时断开自己的自动化客户端，不关闭用户 IDE。脚本的登录失败预期仅适用于缺少真实 HTTPS 配置的构建；配置真实域名后不能把这一用例误称为网络或业务验收。

## 未完成项与具体外部条件

- 未提供可用于该 AppID 的真实 HTTPS 后端域名、完整证书链及微信公众平台 request/upload/download 合法域名配置；当前构建也没有 `VITE_API_BASE_URL`。因此不能执行真实注册登录、四类申请及桌面配置六字段后的原生小程序业务闭环。仅有本机 HTTP 后端或桌面浏览器证据不能消除该阻断。
- 主体/备案/认证、体验成员、Android/iOS 各一台真机均未核实；相机拒绝转文件、上传下载预览、键盘安全区、五档宽度/130% 字体、弱网/账号切换、真实邮箱收件均未执行。
- 不把工具已登录和静态 UI 可见写成 T14、T21 或 TASK-10/14 完成。完整 T14 按规格继续保留 `NOT_RUN`；本记录仅支持 `PASS_LIMITED_SIMULATOR_ONLY`。

没有修改学生动态表单实现，也没有用 mock 冒充真联调。
