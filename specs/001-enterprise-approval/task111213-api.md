# TASK-11/12 接口与运行约定

下列路径均带 `/api/v1` 前缀，采用现有 `{data,requestId,serverTime}` 包装。业务入口要求当前有效、已确认启用且不需强制改密的身份；Web 写入沿用 Cookie、精确 Origin 与会话绑定 CSRF。ID、版本、数量和金额为字符串。

## 通知

| 方法 | 路径 | 输入与结果 |
|---|---|---|
| GET | `/notifications` | `page=1&pageSize=20&unreadOnly=false`；结果 `items,total,page,pageSize,readBoundary` |
| GET | `/notification-sync` | 可传 `inboxRevision`；结果 `inboxRevision,lastDeliverySeq,notificationChanged,unreadCount,pendingCount,taskDigest,serverTime` |
| POST | `/notifications/{id}/read` | 空对象；只能操作本人通知，重复已读不再推进 revision |
| POST | `/notifications/read-all` | `{readBoundary}`；只处理签名边界 B 以内，后到消息不被误读 |
| GET | `/admin/mail-deliveries` | 管理员分页查持久任务状态；不返回收件邮箱、邮件正文或 SMTP 凭据 |

通知条目包含 `id,applicationId,deliverySeq,type,summary,createdAt,readAt`。通知跳转不授予正文权限。边界有效期 15 分钟，绑定当前用户；过期、篡改或跨用户使用返回 409，不要求当前 revision 与打开列表时相等。

同一业务事务写流程、通知、收件箱计数与邮件任务；收件箱按用户 ID 顺序锁定。同步摘要在只读可重复读事务中生成，任务摘要包含任务 ID、分配版本与申请版本，不以待办数量相等代替任务内容相等。

## 邮件、催办与维护

生产部署设置独立、稳定且不少于 32 字节的 `APP_NOTIFICATION_SIGNING_KEY`，各实例相同。未设置时使用进程随机值，重启后旧边界不可用。SMTP 变量为 `SMTP_HOST,SMTP_PORT,SMTP_USERNAME,SMTP_PASSWORD,SMTP_FROM,SMTP_STARTTLS`；`APP_ENTRY_URL` 为通知入口地址。凭据只从环境注入。

SMTP 在短事务领取与结果回写之间执行，不持业务锁等待网络。任务用两分钟租约与令牌防止旧领取者覆盖新结果；失败按 1、5、30 分钟退避，后续维持 30 分钟。邮件仅含申请编号、当前状态与入口链接，不放标题、正文、金额或附件。没有 SMTP 配置时站内与业务照常成功，任务保留为失败待重试；这不表示已送达外部邮箱。

催办默认每分钟扫描，按冻结截止时间与当前 PENDING 分配检查；申请锁后再次核对节点、分配版本和状态。每个节点分配版本至多生成一次，不修改申请版本。定时器延迟可用 `APP_NOTIFICATIONS_REMINDER_DELAY_MS`、`APP_NOTIFICATIONS_MAIL_DELAY_MS` 配置；200ms 仅用于隔离测试，不是生产策略。

备份协调器可调用 `NotificationMaintenance.setPaused(true)` 停止新领取与扫描，等待 `isQuiescent()` 返回 true。该检查要求本机在途为零、数据库无 PROCESSING 任务，不把租约过期当成网络发送已结束。当前没有公开的暂停 HTTP 入口，也没有整组备份完成的验收结论；恢复时由协调器调用 `setPaused(false)`。

## 相同票据预警

`GET /applications/{id}/receipt-warnings` 返回：

```json
{"hasWarning":true,"message":"相同文件提示","matches":[],"anonymousWarning":true}
```

只比对其他审批中或已通过报销单的 `EXPENSE_RECEIPT` 字节摘要；草稿、驳回、撤回及普通附件不参与。无原单正文权时只返回匿名布尔提示；有权时 `matches` 才包含 `applicationId,applicationNo`。预警不是重复报销认定，也不阻断提交，重拍、裁剪和格式转换不属于检测能力。

绑定、提交和正文读取成功后增加 `receiptWarnings`。幂等重放时现场复查，不将带权限的链接永久写入请求结果。财务打开正文使用同一接口重新判断当前权限。

## 授权统计

`GET /statistics?scope=PERSONAL|DEPARTMENT|ENTERPRISE&departmentId=...&submittedFrom=...&submittedTo=...`。默认个人；部门要求实际负责人或当前 STATISTICS 授权；企业要求显式企业 STATISTICS 授权，管理员没有隐式统计权。

时间支持 UTC ISO 时间或北京日期 `YYYY-MM-DD`，区间左闭右开。提交区间只筛已提交统计，部门取提交时快照，状态取当前值。结果字段为 `scope,departmentId,submittedFrom,submittedTo,submittedTotal,statusCounts,typeCounts,approvedAmounts,current,canDrillDown,summary`。`approvedAmounts` 分列 `purchaseExpected,travelBudget,reimbursement`，仅汇总已通过冻结金额，自定义仅计数量。`current` 的 `draftCount,pendingCount,overdueCount` 始终是本人当前存量，不受提交区间限制。`canDrillDown=false`，不把统计授权变为正文授权。

## 桌面流程详情

`GET /applications/{id}` 保留基础正文与附件契约；`GET /applications/{id}/workflow` 复用学生已实现的当前授权读取，返回 `nodes,currentNode,history,allowedActions,formSnapshot,rowVersion` 等流程信息，并现场附加票据预警。审批路径 `/tasks/{id}/approve|reject` 的 ID 必须为 `currentNode.id`，不能传申请 ID；撤回路径仍使用申请 ID。
