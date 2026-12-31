# 0.4.10-rc1 三项安全边界与验收
本轮范围固定，不扩 Agent/后台做梦/额外产品功能。
1. 真实工具轮次：仅当用户模式许可且请求实际广告了 web_search、工具批次合法并正确结束才允许调用独立搜索。无广告、关闭、本轮超限、无 terminal 证明/畸形 extra/duplicate/超长 query、停止/撤权等均拒绝。实际非阻塞网络 opener 也须同时过 owner 与 search-only permit。搜索 schema/adapter+规范化来源+凭据存在性绑定；重新配置可能改变接收方，旧轮次不得自动向新服务外发，用户需重新发送。强制搜索未完成不冒成功。
2. 本地记忆读取/披露：普通会话的全局和会话阅读开关、敏感内容默认不注入、凭据样文本仍拒绝；敏感一次授权只绑定确切草稿、profile/revision、protocol、model、origin 且 HTTPS、无 Host override、search OFF。存储修改与撤权均使旧 read lease/guard 失效，最终预算裁剪与真实四协议开口保护并核作用域/状态/期限，工具数据外部搜索不因此得到敏感记忆授权。已发起的外部 HTTP不能召回；临时模式仍无持久记忆。隐私偏好不随聊天备份覆盖；实际新 prefs adapter + 合成 FakeContext 回归。
3. 恢复与准入：同 AppContainer 进程级 restore/run gate，精确 lease 跨 queued、running、取消、cleanup、detached 与 temporary；活任务拒绝恢复、恢复中拒绝新的任务，确定回滚不作已提交失效；成功/不确定状态 fence 使旧 owner 不能重续。导入临时活态消息 PENDING/STREAMING 规范为 INTERRUPTED，正文、reasoning、usage仍保留。OVERWRITE、MERGE、ROLLBACK、UNCERTAIN 四合成真实 SQLite v6场景已验证，但并非 Android SQLiteDatabase 実机调用。
4. 界面：真实 Android View/XML 结构和现有动作保留，简洁排版与安静日夜配色、原生模型选项 sheet、按 owner/message 的技术详情收放；隐私控制从真实侧栏入口使用，普通 busy 可以撤销，临时不显示。最终79个静态 source contract、87 XML parse 及资源声明、17个纯策略测试；AAPT 与实际原生 Gradle结果见验收包。没有模拟器/KVM/实机，不声称UI像素截图、延迟或性能目标通过。
全部验证使用合成数据，网络测试仅本地 MockWebServer，不包含或访问真实用户 Key、聊天、记忆或真实供应商服务。原开发纲领原字节保留。继续设备测试前先保护旧安装与备份，不要用卸载绕过签名兼容问题。
