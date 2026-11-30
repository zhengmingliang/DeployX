# DeployX Changelog

## [1.1.3] - 2026-11-29

> 结果可信与部署闭环专项：按 `docs/1.1.3-预计增强.md` 实施第一阶段/第二阶段能力——失败/取消绝不假成功、配置与凭据不静默丢失、预检前移失败、主机指纹信任链、统一终态历史与三级进度、计划快照与预演、一键诊断包。测试 291 个全绿，Plugin Verifier 2024.1/2024.2/2024.3/2026.x 验证通过。

### ✅ 结果可信（错误绝不显示成功）
- **前后置命令失败语义**（2.1）：新增 `CommandFailurePolicy`（默认 FAIL/可选 WARN）。FAIL 下前置命令失败**立即中止部署**（备份/上传不再执行）、后置命令失败计入整体失败；旧 JSON 缺省自动 FAIL，未知值不放宽
- **统一终态历史**（2.2）：部署/上传/拉取每组经唯一 `finalizeGroup` 出口写入恰好一条终态历史；新增 **PARTIAL_SUCCESS** 状态（文件已生效但解压/后置失败，◐ 图标，归入"失败"过滤）；取消写 CANCELLED、异常写 FAILED，worker 异常不再被吞掉
- **备份 fail-closed**（2.3）：备份源存在性检查三态判定（EXISTS/NOT_FOUND/CHECK_FAILED）——连接中断/超时/shell 错误不再被当成"首次部署"跳过备份；`mkdir -p` 结果强制检查
- **SFTP 失败聚合**（6.4）：单文件 put/下载失败按路径+原因聚合，任一失败整体失败（不再 WARN 后假成功）；批量 worker 改 Future.get 收集终态
- **RSYNC_ONLY 严格契约**（6.5）：rsync 不可用时硬失败并给出修复动作，不再静默降级 SFTP
- **错误码重试**（6.3）：`TransferErrorKind` 八类分类（结构化退出码/异常优先，中英文文本兜底）；仅 NETWORK/TIMEOUT 可重试，指数退避+抖动、逐 100ms 响应取消；远程浏览器不再对非幂等操作统一重放

### 🛡 数据与凭据安全
- **配置原子写**（6.1）：六类 JSON 全部 fsync+原子 rename，替换前保留 `.bak`；损坏文件进入**写保护**（自动保存拒绝覆盖）+ IDE 通知一键从备份恢复；新增结构化 `LoadResult`
- **凭据持久化反馈与失败保护**（6.2）：`savePassword` 返回结构化结果（PERSISTED/MEMORY_ONLY/FAILED）；任一密码不可用/仅内存/写入失败时拒绝写入清密码后的 JSON，保留原配置供重试；新增、编辑、复制与导入不再假成功，服务器列表失败回滚；passwordCache 改 ConcurrentHashMap
- **服务器密码跨重启持久化修复**：每台服务器使用独立 PasswordSafe `serviceName`，修复 KeePass/系统钥匙链中多台服务器共用服务名导致后保存密码覆盖先保存密码的问题；旧共用键按服务器 ID 兼容读取并在后续保存迁移，旧 `.passwords.dat` 同步使用独立新键
- **rsync 下载强制校验**（8.3）：GitHub 源固定 v0.1.3 + 官方 SHA-256（实测核对）；无哈希源拒绝安装；zip-slip 防护升级目录边界判断；先校验暂存再替换旧安装
- **SSH 主机指纹信任链**（6.6）：ACCEPT_NEW（默认，首次记录变化阻断）/ STRICT / NO 三模式 + 服务器固定 SHA-256 指纹 + `~/.deploy-x/ssh_known_hosts.json` 信任库 + known_hosts 导入；JSch 与 rsync 同策略；指纹变化给出 MITM 警告

### 🔍 失败前移与部署闭环
- **统一预检 PreflightService**（3.1）：写操作前零变更检查（本地路径/目标与备份目录权限/磁盘空间/远程工具/归档格式/排除规则/同目标锁/传输模式），全部只读且单条复合命令；阻断错误写 FAILED 终态
- **完整部署预演**（3.2）：`previewDeployPlan` 与真实执行共用状态机计划——服务器/后端/步骤链/备份源→目的地/解压命令/前后置命令/文件清单，严格零写操作；部署按钮新增预演下拉动作
- **自动补偿**（3.3）：解压/后置失败或上传后取消时（可选配置）立即用本次部署备份恢复服务器；补偿结果写入步骤链，失败升级提示
- **releaseId 与计划快照**（3.5）：每次部署固化映射/命令/路径/文件清单 SHA-256（上限 200），历史详情显示发布标识——映射被改后仍可审计当时配置

### 📊 可观测性
- **三级进度视图**（4.1）：TaskEvent 总任务-服务器-阶段事件总线；每服务器一行阶段符号 + 上传实时字节；失败/取消不显示 100%；聚合规则明确
- **报告绑定任务 ID** + 失败通知结构化「原因→建议修复」（按错误分类，中英文同判定）+ 查看日志快捷入口（4.4）
- **runId JSONL 运行事件**（7.1）：`~/.deploy-x/runs/events.jsonl` 异步落盘，轮转 5×10MB 硬上限；按 runId 检索目标/阶段/终态
- **可靠性统计**（7.3）：成功率/阶段平均耗时/后端分布/错误码 TopN/重试次数本地聚合
- **一键诊断包**（7.4）：设置页导出脱敏 ZIP（版本/传输模式/配置结构不含密码私钥/最近事件/统计），导出前可预览清单；SecretRedactor 增强 JSON 引号键脱敏

### ⚡ 性能
- **rsync 统一读循环**（5.4）：独立读取线程+100ms 轮询（无输出挂起时取消依然生效）；SFTP 分块传输逐块取消+真实字节进度；远程编辑器先 stat 再限流读取
- **UI 批量节流**（5.1）：日志合并队列（80ms 批量追加）+ 进度最新值队列，高频事件不再逐次打 EDT
- **历史防抖落盘**（5.2）：记录锁内零磁盘 IO，1.5s 防抖合并写盘，shutdown hook 兜底刷写；全库共享 SimpleDateFormat → 线程安全 DateTimeFormatter

### 🧩 结构与平台
- **部署状态机**（9.1）：DeploymentStep/StepResult/DeploymentPlan + 终态推导规则唯一化（单路径=批量）
- **环境配置模型**（3.4）：EnvironmentProfile 继承/变量覆盖/服务器集合/生产确认门 + environments.json 存储与解析 API
- **能力矩阵**（8.4）：远端 shell 探测（无 bash 回退 `sh -c`）；加密私钥 passphrase（PasswordSafe）；ProxyJump（rsync 路径）
- **版本化 Schema**（9.4）：配置文件 `{"schemaVersion":1,"items":[...]}` 包装（旧裸数组可读自动迁移）；记录 ID 全面 UUID（8000 并发唯一）
- **构建链**（8.1）：CI 新增 verify.yml（JDK17 对齐 + test/buildPlugin/verifyPlugin）；本地 verifyPluginMatrix 任务对 2024.1/2024.2/2024.3 三 IDE 验证
- **结构拆分**（9.2）：DeployHistoryWriter 从 DeployService 拆出（历史写入单一路径）；4 份 rsync 读循环归一 runRsyncProcess

### 🐛 其他修复
- 新增/编辑服务器对话框缩短主机指纹与 SSH 跳板等长标签，格式说明改为输入框占位文字和悬浮提示，并加宽表单，避免输入区域被标签挤窄
- 目标服务器选择弹窗支持调整大小，列表加宽并按实际服务器行高与展开映射自适应高度，多服务器场景可一次查看更多目标，超出后再滚动
- 终端会话创建失败真实反馈并释放 SSH 连接；初始 cd 直接写 shell channel（删除 sleep(600)）（8.2）
- resize 反射死代码移除（resize 由 SshTtyConnector.resize 真实实现）
- 回滚清单命令按格式分流（tar.bz2/xz/tar 此前必然列表失败）；回滚后置失败 PARTIAL_SUCCESS（2.4）
- rsync 参数统一构造 RsyncArgumentsBuilder（compress 配置生效、out-format 恒在、引号词法解析）（2.5）
- 远程路径选择器目录清单 INFO→DEBUG 且脱敏；命令日志统一 SecretRedactor（7.2）

### ⚠️ 行为变更（兼容性说明）
- 前置/后置命令失败默认**中止/计入失败**（1.1.2 及之前仅警告继续）；需要旧行为请在映射中勾选"仅警告并继续"
- RSYNC_ONLY 在 rsync 不可用时**不再降级 SFTP**（硬失败）；需要降级请切换 AUTO
- `~/.deploy-x/*.json` 首次保存后变为 `{"schemaVersion":1,"items":[...]}` 包装格式（旧格式可读，回滚到 1.1.2 需手工展开）
- 备份文件名加入任务 ID 后缀（`前缀_bak_时间戳_任务id`），清理前缀匹配已兼容

### 📋 已知事项（后续版本）
- IntelliJ Platform Gradle Plugin 1.x → 2.x 迁移（1.x 对 242+ 构建仅警告；verifyPlugin 当前全部通过，迁移安排在 1.1.4）
- FileSyncToolWindowPanel（2700+ 行 UI）进一步拆分（1.1.4）
- 环境配置 UI 管理界面、波次发布、Git 变更集部署（1.1.4+）

---

## [1.1.1] - 2026-11-02

> 安全加固与稳定性专项：全面代码审查后的 16 项整改（P0×6 / P1×6 / P2×4），另含 GitHub Actions 自动发布工作流。

### 🔐 安全加固
- **密码存储收拢至 PasswordSafe**：移除弱加密的本地备份文件 `~/.deploy-x/.passwords.dat`（原为 AES/ECB + 可预测密钥 + 默认 0644 权限，存在被同机用户解密的风险）。密码生命周期统一由 IntelliJ 官方 PasswordSafe 凭据库管理；启动时自动把旧版 `.passwords.dat` 中的密码单向迁移至 PasswordSafe 后**立即删除该文件**
- **rsync 密码认证泄露修复**：`sshpass` 从命令行参数（`ps aux` 可见明文）改为 `SSHPASS` 环境变量（`-e`）传递；SSH_ASKPASS 回退路径的密码临时文件与辅助脚本创建后立即收紧为 POSIX 0600（写入密码前生效）
- **rsync-win.zip 供应链防护**：Windows 一键安装 rsync 时，下载包解压执行前新增 SHA-256 完整性校验（`EXPECTED_SHA256` 按下载源 pin，不匹配抛 `SecurityException` 拒绝执行；上游公布官方 checksum 前暂为跳过 + 告警）

### 🐛 严重缺陷修复（P0）
- **终止任务不再崩溃**：任务被终止（终止按钮 / IDEA 进程取消）或任务体异常时，后台结果为 null 曾被 `result as T` 强转非空导致 EDT 抛 `TypeCastException`；回调签名改为可空 `T?`，全部 13 处调用点空安全处理
- **备份清理不再误删最新备份**：`pruneOldBackups` 原假设 `find` 输出按时间倒序（实际取决于文件系统 inode 顺序），直接 `drop(keep)` 会随机误删包括最新在内的备份；现按真实 mtime 显式倒序后再清理，解析失败（如 BusyBox find）宁可不删
- **zip 部署可正常回滚**：回滚解压命令原来硬编码 `tar -xzf`，zip 备份 100% 失败；现按备份扩展名分流（`.zip`→`unzip -o`、`.tar.gz/.tgz/.tar.bz2/.tar.xz/.tar`→对应 `tar -x*f`），备份内容列表同样分流（`unzip -l` / `tar -t`）
- **单文件部署可正常回滚**：单文件部署的 `targetPath` 是文件路径，直接作为 `tar -C` 参数报 "Not a directory"；现自动取父目录作为解压目标
- **远程文件树取消后可重试**：目录列表被取消时节点停留在 `loaded=true` + 加载占位符残留，重新展开永不加载；现取消路径完整复位节点状态

### ⚡ 性能优化（P1）
- **备份预检批量探测**：备份前的远程存在性检查从逐文件 `test -e`（O(N) 次 SSH 往返，广域网 100 文件约 20 秒）合并为单条复合 Shell 命令（O(1) 次往返）
- **SFTP 上传目录缓存**：会话级 `knownDirs` 缓存已确认的远程目录，整路径命中直接跳过、命中层级跳过，深层多文件上传从 O(文件数×深度) 次协议往返降为 O(实际目录数×深度)
- **远程浏览器断线自动重连**：`withRetry` 原只捕获 `IOException`，JSch 协议异常（`SftpException`/`JSchException`）直接穿透导致重连失效；现统一捕获并重连，用户取消信号原样上抛

### 🛠 架构与维护性（P1/P2）
- **Action 无状态化**：`AbstractDeployAction` 的 `hiddenServerCount`/`selectedPaths` 实例字段（IDE 进程级单例，多窗口并发触发会互相覆盖）改为不可变 `ActionContext` 沿调用链传递
- **配置导入密钥绑定修复**：非覆盖导入时服务器 ID 重命名为 `<id>_imported`，但密钥路径映射以原始 ID 为键；原用重命名后的 ID 查找导致密钥绑定丢失并误报缺失，现按原始 ID 查找
- **UI 间距令牌统一**：新增 `DeployXSpacing`（`subIndent`/`cmdIndent`/`strut`/`strutMedium`，全部 `JBUI.scale` 缩放），替换操作面板、服务器选择对话框、历史工具栏中 12/22/28px 等魔数缩进与未缩放 strut，高分屏不再挤压
- **右键菜单收拢**：项目视图 / 编辑器右键菜单顶层原平铺 10 个 Action 且与二级菜单完全重复；现仅保留「部署」在顶层，其余 9 个动作收拢进 DeployX 二级菜单（同时挂载编辑器右键），快捷键全部不变
- **构建脚本去个人化**：硬编码的 `/home/zml/...` IDE 路径改为自动探测链（`IDEA_HOME` 环境变量 → `ideaHome` 属性 → 常见 Toolbox 安装位置取最新）；`gradle.properties` 清理过期死配置

### 🚀 工程化
- **GitHub Actions 自动发布**：推送 tag 自动构建并发布到 JetBrains Marketplace；CI 无本地 IDE 时回退 `compile-libs` + 官方 SDK 下载
- **Marketplace 发布修复**：changeNotes 超出 64KB TEXT 限制导致的 500 错误，构建脚本自动截取最近 2 个版本；发布 Token 支持环境变量 / gradle.properties / `~/.gradle/gradle.properties` 三级回退

### ✅ 测试
- 新增 8 个测试文件、30+ 用例：`PasswordSecurityTest`（不再生成弱加密文件）、`CancelableTaskCallbackTest`（取消/异常/正常三态回调）、`BackupPruneTest`（乱序保留最新、解析失败放弃、批量探测注入防护）、`RollbackCommandsTest` 扩充（zip/tar 分流、单文件父目录）、`RsyncAuthSecurityTest`（0600 权限）、`SftpDirCacheTest`（缓存命中契约）、`ImportKeyBindingTest`（重命名后密钥绑定）、`RsyncChecksumTest`（SHA-256 标准向量 / 匹配 / 不匹配 / 跳过）；全量测试通过

## [1.1.0] - 2026-10-13

> UI 全面优化，依据《DeployX-UI优化实施方案》《交互原型 · 全流程》《设计规范 · 令牌与组件》《现状问题标注》。逐项映射见 `docs/1.1.0-UI优化变更说明.md`。

### 🔧 第三轮补充（同为 1.1.0）
- **Marketplace 错误与 UI 卡顿（Freeze）上报**：接入 JetBrains 官方 `JetBrainsMarketplaceErrorReportSubmitter`，支持在 Marketplace 管理后台的 Exceptions 与 Freezes 页签中收集用户未捕获异常与 UI 卡顿堆栈、线程转储（dump）及 CPU 性能快照
- **历史页常驻详情区**：旧记录的步骤链为推断时，直接在步骤链后标「（推断）」，与详情对话框一致（tooltip 仍给完整说明）
- **拉取记录**保存真实步骤结果（`stepResults`），不再一直按推断显示
- **#28 结果判定回退说明**：状态区优先用任务返回的 success 标志；拿不到结果（异常 / 返回前被终止 / 旧调用未传标志）时回退到进度文字是否含「失败 / fail / error」。回退只影响状态区图标与通知级别，不影响历史记录；英文界面无标志时路径含 error 可能误判
- **行为变化**：预览推送 / 预览拉取在只有一台服务器且没有可选映射时，跳过选择对话框直接执行
- **日志页复制按钮（#26）**：「复制日志」（仅当前页签）与「复制全部日志」（全部页签）两个功能都保留，改为纯图标按钮节省空间，tooltip 写明作用范围；修复服务器子页签的复制图标点击无反应（InplaceButton 回调不触发，改为标准图标 JButton）；「全部」子页签的复制图标 tooltip 不再写「此服务器」
- 删除不再使用的 `manageServersLink`（入口已移到服务器下拉的「管理服务器…」）

### ✨ 第二轮（同为 1.1.0）
- **自建页签行**：窄宽下「操作」页签不再隐藏；各页工具动作放在页签行右侧；设置按钮一次点开
- **操作页**：按 review 修正 P0/P1/P2 项；任务结果改由返回的 success 标志判定，不再靠进度文字（#28）
- **回滚确认框**：展示将执行的命令原文；警告此后 N 次部署也会被覆盖；新增「回滚前先备份当前状态」（默认勾选）、「回滚后执行上传后命令」；保留回滚进度框
- **历史页**：两行卡片 + 今天/昨天/更早分组，默认选中第一条；常驻详情区（服务器/映射/本地/远程/备份、步骤链 ✔✖–、变更文件）；按类型「重新部署/推送/拉取」、失败为「重试」；单条删除；填充配置、详情进「更多」（详情亦可双击）；工具栏保留刷新 / 清空（带确认）
- **服务器选择对话框**：服务器—映射一体勾选列表（勾选后展开该服务器的映射单选）；副标题显示所选路径；部署模式流程说明；无可用服务器时对话框内空状态 +「添加目录映射…」；常驻搜索；命令选项按所选映射启用；保留双击确认
- **脚本页**：两行卡片列表 + 行内详情（编辑 / 完成就地编辑名称与命令，带行号；运行于下拉；参数输入；预览命令 / 显示模板）；「运行」直接运行 /「运行…」对话框，▾ 换服务器；复制命令；更多：复制为新脚本、导出 JSON、删除；插入前置 / 后置、编辑对话框、打开设置等原入口保留在更多与右键菜单；页签工具栏「+ 新建」「重新加载」
- 新增单测：`RollbackCommandsTest`、`HistoryDetailTest`、`ScriptCardTest`、`TaskOutcomeTest` 等（共 65 个通过）

### ✨ 新功能 / 体验
- **工具窗口骨架**：「操作 / 日志 / 历史 / 脚本」改为平台内容页签（ContentManager），去掉自绘胶囊 Tab 与全局 5 图标栏；每个页签自带工具栏，设置进标题栏 gear 菜单
- **操作页表单**：TitledBorder 方框改为「标题 + 分隔线」（`GroupHeader`），分组收敛为「源与目标」「部署流程」；备份 / 解压目录勾选后才出现
- **内置浏览按钮**：本地 / 远程路径改为 `ExtendableTextField` 内置图标（Shift+Enter），本地文件夹图标、远程服务器图标
- **服务器下拉**：id 与名称相同只显示一次（不再「164 - 164」），附灰色 `user@host:port` 与状态点
- **命令框**：去掉行号 gutter，含义不明的「+」改为下方「插入脚本…」链接
- **底部操作栏**：左「拉取 ▾」（拉取 / 预览拉取），右主按钮「部署 ▾」（部署 / 快速推送 / 预览推送），主体记住上次模式；信息不全时置灰
- **状态区**：空闲时两行摘要（将要做什么 + 流程），缺项红字附文字；运行中进度条 + 取消；完成后结果行 + 日志 / 报告 / 关闭；完成同时发平台通知（带「日志」「报告」动作）
- **部署目标对话框**：只列出覆盖所选路径的服务器（多选取交集），底部「已隐藏 N 台」+「添加映射…」；确认按钮写具体动词；页脚「已选 N 台」与未选校验；列表高度自适应；≤5 台隐藏搜索框；映射三行完整显示不截断；修正「下方」方位文案
- **无映射通知**：附「添加映射…」动作直达设置
- **历史页**：搜索 + 全部 / 成功 / 失败 / 可回滚 过滤胶囊（带计数）；两行记录（状态文字 + 动作 + 服务器 + 可回滚标签 + 今天/昨天/更早；等宽路径）；不可回滚写明原因；清空历史先确认
- **日志**：空状态文案
- **回滚确认框**：「取消」为默认按钮并获得焦点，「回滚」红色描边；警告色改用 JBColor

### 🛠 重构
- 新增 `DeployXColors`（JBColor 令牌）、`GroupHeader`、`PathField`、`ServerComboRenderer`、`StatusArea`
- 新增纯逻辑：`ServerDisplay`、`OperationSummary`、`DeployMode`、`TargetCandidates`、`HistoryFilter`
- `FileSyncToolWindowPanel` 实现 `Disposable`，随内容页签注销语言 / 服务器监听

### ✅ 测试
- 新增 `ServerDisplayTest`、`OperationSummaryTest`、`TargetCandidatesTest`、`HistoryFilterTest`（共 39 个单测全部通过）
- `test` 任务移除 gradle-intellij-plugin 注入的 IDE JVM 参数，纯逻辑单测可直接运行

## [1.0.8] - 2026-08-18


### ✨ 新功能
- **拉取 / 预览拉取**：操作面板新增「拉取」「预览拉取」两个按钮，从服务器拉取文件到本地
  - 复用现有 `DeployService.downloadBatch` 路径（rsync/SFTP 走 `TransferService.download`，LOCAL 服务器走 `LocalTransferService`）；`SyncService.previewPull` 镜像 `previewSync`，参数方向相反便于阅读
  - 操作面板的「拉取」会按表单中的本地路径 / 远端路径解析映射（复用 `MappingManager.resolveMappingByLocalPath` 的最长前缀匹配），构造 `DownloadItem` 后调用 `executePullBatch`
  - 「预览拉取」生成 `UpdateReport(operationType=PULL)` 并写入 `lastUpdateReportText`，顶部「复制报告」按钮可一键复制预览结果
  - 新增 `toolwindow.button.pull` / `toolwindow.button.previewPull` / `toolwindow.progress.pulling|pullComplete|previewPulling|previewPullComplete` / `toolwindow.log.startPull|startPreviewPull|batchPullStart|batchPreviewPullStart` 等文案（EN + zh_CN）

- **操作按钮重排 + 终止按钮迁移 + 自动切日志页**：操作面板按钮重排为「预览 | 预览拉取 | 部署 | 拉取 | 快速推送 | 保存为映射」
  - 1.0.6 修复"执行中不可见终止按钮"时把"自动跳日志页"禁用了；1.0.8 把终止按钮迁到日志面板顶部工具栏最右侧，使日志页与终止按钮就近、始终可见，从而**恢复**预览/部署/拉取等动作执行后**自动切到日志页**的体验
  - 抽取 `switchToLogTab()`：`previewSync` / `startDeploy` / `quickPush` / `pullFromServer` / `previewPull` / `executeUploadBatch` / `executeDeployBatch` / `executePreviewBatch` / `executePullBatch` / `executePreviewPullBatch` / `executeDeploy` / `executePush` / `redeployFromHistory` 全部接入
  - 进度面板从「进度条 + 状态 + 终止」简化为「进度条 + 状态」，布局更紧凑

- **日志面板按服务器分组独立复制**：每个服务器分组 Tab 内部顶部加「复制日志」按钮
  - 1.0.7 之前切换到不同服务器分组 Tab 后点击顶部「复制报告」复制的是 `lastUpdateReportText`（最后一次合并报告），不是当前 Tab 的日志。1.0.8 改为：每个 Tab 自己持有 `JBTextArea`，「复制日志」按钮直接读自己 area 的文本
  - 顶部「全部」Tab 同样改造为「复制全部日志」按钮，行为一致
  - 新增 `toolwindow.action.copyLog` / `toolwindow.action.copyAllLog` 文案（EN + zh_CN）

- **本地文件路径支持浏览目录**：操作面板「本地文件」由 `JBTextField` 改为 `TextFieldWithBrowseButton`，新增浏览按钮
  - 弹窗使用 `FileChooserDescriptorFactory.createSingleFileOrFolderDescriptor()`，**同时支持选文件或选目录**
  - 选目录后表单会直接写入目录路径，部署/快速推送等后端已按字符串路径工作，传目录会自然走目录部署路径，无需改后端
  - 新增 `toolwindow.button.browseLocal` 文案（EN + zh_CN）

- **嵌套映射手动选择（次优先级父目录映射）**：同一远程服务器配置了包含父子目录关系的多条路径映射时（如本地 `.../collection-server/target/lib` → 服务端 `.../WEB-INF/lib/`，同时本地 `.../collection-server/target` → 服务端 `/app/cdb/collection`），选中子目录路径默认仍自动匹配最深层级（子目录）映射，现在允许用户手动改选次优先级（父目录）映射，支持不同场景下的灵活部署需求
  - **服务器选择对话框内嵌映射面板**：Deploy / Sync to Server / Quick Push / Pull from Server 的服务器选择对话框中，当所选服务器存在多条候选映射时新增「目录映射」列表，按优先级（最深层级在前）展示 `名称（本地目录 → 远程目录）`，默认选中自动匹配项并标注「默认」；多选服务器时每台服务器的选择互相独立、各自记忆
  - **独立映射选择对话框**：新增 `MappingSelectionDialog`，供无服务器选择对话框的入口使用——预览同步（Preview Sync）、工具窗口操作面板的「快速推送」「拉取」；同一路径匹配到多条嵌套映射时弹出，取消即中止本次操作
  - **Quick Push 跳过逻辑收紧**：单服务器且无命令时原本直接执行不弹对话框；现在若存在映射歧义也会弹对话框，保证父目录映射可被选到
  - 选用映射后，上传/拉取/备份/解压/前后置命令等全部按所选映射的配置执行（`sourceBaseDir`/`remoteBaseDir`/`relativePath` 均按所选映射重新计算）
  - 新增 `dialog.mapping.select.*` / `dialog.server.select.label.mapping` / `dialog.server.select.mapping.hint` 文案（EN + zh_CN）

- **手动快速推送映射选择一致性修复**：工具窗口「快速推送」此前按映射注册顺序取第一条匹配（非最具体），与右键 Quick Push 的最长前缀行为不一致；现统一为「优先用户选择，否则最深层级」


### 🐛 Bug 修复
- **多嵌套映射匹配错位**：修复同一项目下配置嵌套映射（如 `/opt/.../report_ui_mdc` 和 `/opt/.../report_ui_mdc/public/webExcel`）时，选中内层文件被错误归到外层映射的问题
  - 原因：`MappingManager.findMappingByLocalPath` / `resolveMappingByLocalPath` 用 `firstOrNull()` 取匹配项，列表顺序决定了结果，往往取到外层（更宽）映射
  - 修复：新增私有 `pickMostSpecific` / `pickMostSpecificResolved`，按 `normalizePath(mapping.localDir).length` 倒序取最长前缀（最具体）的映射；长度相同时保留插入顺序
  - 仅修改单数方法（多数调用方按唯一映射走），复数方法 `findMappingsByLocalPath` / `resolveMappingsByLocalPath` 保持不变（设置面板、远程浏览器仍需全部匹配用于筛选）

- **映射编辑对话框「目标服务器」下拉关闭态截断**：修复 `MappingEditDialog` 中 `serverCombo`（`ComboBoxWithWidePopup`）关闭状态下因 FormBuilder 给的列宽不够，文本被省略号截断的问题
  - `ComboBoxWithWidePopup` 只保证弹层比输入框宽，关闭态仍按 `FormBuilder` 分配的列宽显示
  - 修复：在 `setupServerCombo` 末尾按最长项的字符串宽度（`fontMetrics.stringWidth`）+ 48px padding 显式设置 `serverCombo.preferredSize`，强制 FormBuilder 给出足够列宽
  - 弹层宽度仍由 `prototypeDisplayValue` + `setMinLength` 控制，未受影响


### 🛠 重构
- **`executeDownloadBatch` 委派给 `executePullBatch`**：原 `executeDownloadBatch` 改名为 `executePullBatch`（保留旧名做兼容委派），语义更清晰
- **`buildLogTabContent` 抽取**：把"复制按钮 + 滚动文本区"的日志 Tab 容器从 `getOrCreateServerLogArea` 与"全部" Tab 构造处抽出共享
- **`setupLocalPathBrowser` 抽取**：本地路径浏览逻辑独立方法，避免 `setupActions` 过长
- **`copyLogText` 抽取**：复制文本到剪贴板并提示，公共方法
- **`MappingManager` 新增伴生纯函数**：`pickResolvedByServer(resolvedMappings, serverId, preferredMappingId)`（手动选择优先，回退最长前缀）、`sortByPriority`（按 `localDir` 长度倒序稳定排序）、`formatMappingEntry`（候选项展示格式）、`normalizeLocalDir`；`ActionUtils.pickMostSpecificByServer` 改为委托，行为不变
- **`ActionUtils` 新增** `pickResolvedByServer` / `buildResolvedByServerId`（按服务器归并去重候选）/ `hasMappingChoices`（歧义检测）
- **`ServerSelectionResult` / `MultiServerSelectionResult`** 新增 `mappingId` / `mappingIdsByServerId` 字段（默认值向后兼容）


### ✅ 测试
- **`MappingManagerLongestPrefixTest`**：覆盖嵌套映射多匹配、最长前缀胜出、平局取先插入、空列表、路径归一化（正反斜杠 + 尾斜杠）
- **`MappingChoiceTest`**：覆盖默认取最深层级、手动选父目录映射胜出、未知/空白首选 ID 回退、跨服务器首选 ID 忽略、无候选返回 null、优先级排序（含平局稳定性）、映射条目格式化


---


## [1.0.7] - 2026-08-09


### ✨ 新功能
- **映射项目视图**：映射设置新增「项目 / 全部」切换
  - 项目视图（默认）：只展示属于当前已打开项目的映射（映射 `localDir` 等于或位于任一已打开项目 `basePath` 之下即视为属于该项目），映射很多时不再杂乱
  - 全部视图：展示所有映射（1.0.7 之前的行为）
  - 因映射设置面板为应用级配置（`applicationConfigurable`），「当前项目」取 `ProjectManager.openProjects` 的**全部**已打开项目--映射属于任一已打开项目即在项目视图中展示，确保当前项目必然命中；无打开项目时自动回退到全部视图并提示
  - 项目归属判断与 `findMappingsByLocalPath` 同口径（归一化后 `==` 或 `startsWith("$base/")`）

- **远程浏览器路径下拉预填映射目录**：首次打开时下拉里原本只有当前路径（通常是 `/`），现在会一并列出当前服务器已配置的映射远程目录
  - 路径历史优先在前，映射候选在后；去重后展示，点击即可跳转
  - 映射目录不写入 `browserPathHistory`，只有用户真正进入过的路径才会记入历史（不改持久化结构）


### ⚡ 性能优化
- **远程浏览器目录切换提速**（用户反馈切换目录偏慢，三方向优化）
  - **短 TTL 目录列表缓存**：`BrowserSession` 按路径缓存目录列表约 5 秒（`ConcurrentHashMap<String, CacheEntry>`），命中即返回快照副本、跳过 SFTP `ls` 往返
    - 主动刷新（刷新按钮 / 右键刷新 / `reloadRoot` 路径切换）调用 `invalidateCache(path)` 绕过缓存，确保看到最新内容
    - 上传 / 新建目录 / 删除成功后失效对应路径缓存，不会展示陈旧条目
    - 连接重置（`forceDisconnect`）/ 会话关闭（`close`）清空全部缓存
  - **缓存命中同步填充**：新增 `tryCachedListDirectory(path)` 在 EDT 上只读探测缓存，命中时直接同步填充子节点，跳过 `Task.Backgroundable` 调度 + `invokeLater` 往返，树瞬时展开


### 🐛 Bug 修复
- **项目视图过滤不到当前项目映射**：修复项目视图取 `openProjects.lastOrNull()` 作为「当前项目」可能选错（数组顺序不保证是最近激活顺序），导致当前打开项目的映射不展示的问题。改为匹配**任一**已打开项目，当前项目必然命中
- **展开目录后残留「加载中...」占位节点**：修复 1.0.7 初版用 `treeModel.nodesWereInserted` 做细粒度优化时，该事件不会通知 JTree 移除旧占位子节点，导致展开目录后占位「加载中...」行残留、需手动刷新才消失的问题。回退为 `treeModel.reload(node)`（与 1.0.6 行为一致，已验证可正确清除占位行）
- **右键刷新导致目录自动折叠**：修复右键刷新 / 上传 / 新建目录后用 `removeAllChildren + treeModel.reload(node)` 刷新节点时丢失子树展开状态、目录自动折叠的问题。新增 `refreshNodePreservingExpansion` 辅助方法：刷新前记录展开路径、刷新后恢复，体验更平滑；删除节点改用 `nodesWereRemoved` 精确事件避免折叠兄弟节点


### 🛠 重构
- **`listDirectory` 拆分**：原 `listDirectory` 拆为公开缓存入口 `listDirectory` + 私有 `listDirectoryRemote`（实际 SFTP `ls`），便于缓存层包裹
- **`applyEntriesToNode` 抽取**：`loadChildren` 中「填充子节点 + 更新状态 + 根节点记录历史/展开」逻辑抽取为独立方法，同步缓存路径与后台任务路径共用
- **`refreshNodePreservingExpansion` 抽取**：右键刷新 / 上传 / 新建目录的「重置节点 + 重新加载 + 保持展开」逻辑统一抽取，消除重复并修复折叠问题


---

## [1.0.6] - 2026-07-27


### ✨ 新功能
- **终止部署/同步**：部署、同步、下载、推送、预览过程中可点击"终止"按钮立即停止当前操作
  - 新增取消信号载体 `DeployCancelToken`，贯穿 UI → DeployService → TransferService → RsyncWrapper/SftpTransferClient
  - **硬终止语义**：点击终止后立即销毁正在运行的 rsync 子进程（`Process.destroyForcibly()`），或断开 SSH 命令通道，并跳过批次中剩余分组
  - rsync 传输循环、SFTP 上传/下载循环、本地拷贝循环均内置取消检查点，响应即时
  - 并行批次（多服务器）中每个 worker 尽早检查取消标志提前退出，不阻塞 `CountDownLatch`
  - 已完成传输的文件保留，半传文件由 rsync/本地拷贝下次增量同步自动修复
  - 操作面板新增"终止"按钮，任务运行时启用、完成后自动禁用；进度标签显示"已终止"

- **本地服务器（投产增量更新）**：服务器配置新增"本地"类型（`ServerType.LOCAL`），用于将当前项目文件增量更新到本地指定目录
  - 典型场景：投产增量文件更新--把项目里改动的文件按映射目录结构增量拷贝到本地投产目录
  - 复用映射的 `remoteDir` 字段作为本地目标目录，一个本地服务器可对应多个映射，各自指定不同目标目录
  - 新增 `LocalTransferService`：基于 `java.nio.file.Files` 实现增量拷贝（按文件大小 + 修改时间判断，与 rsync 语义一致），支持排除规则、dry-run 预览、取消令牌
  - `TransferService` 入口统一分流：LOCAL 服务器走本地拷贝，SSH 服务器走 rsync/SFTP，调用方无感知
  - `DeployService` 适配：LOCAL 服务器跳过所有 SSH 步骤（远程命令、备份、解压），直接本地拷贝并生成报告
  - 服务器编辑对话框新增"类型"下拉，LOCAL 类型隐藏 host/port/user/auth 字段；服务器表格新增"类型"列
  - 映射编辑对话框：LOCAL 服务器的"目标目录"浏览按钮改用本地目录选择器
  - 守卫：`RemoteFileBrowserService`/`TerminalService` 对 LOCAL 服务器禁用并提示；工具窗口"浏览远程"/"打开终端"对 LOCAL 服务器提示不支持


### 🐛 Bug修复
- **新增服务器后侧边栏下拉不刷新**：修复在设置页新增/编辑/删除服务器后，DeployX 侧边栏操作页的"目标服务器"下拉列表不更新、点刷新按钮也无效、需重启 IDE 的问题。`ServerManager` 新增变更监听机制（`addChangeListener`），增删改服务器后主动通知所有已打开的工具窗口面板在 EDT 上刷新下拉，实时同步
- **执行中自动跳转日志页导致终止按钮不可见**：修复上传/部署执行时 `appendLog` 每次写日志都强制 `tabbedPane.selectedIndex = 1` 跳转日志页，导致操作页的终止按钮和进度条不可见的问题。移除强制跳转，日志在后台追加，用户可主动切换查看
- **IDEA 进程窗口取消按钮无效**：修复 `Task.Backgroundable` 设置了 `canBeCancelled=true` 但从不检查 `ProgressIndicator.isCanceled`，导致用户点击 IDEA 自带进度窗口的取消按钮无法终止任务的问题。`launchCancelableTask` 新增守护线程轮询 `indicator.isCanceled`，一旦检测到取消立即联动触发 `cancelToken.cancel()`，与"终止"按钮等效
- **新增/复制服务器未校验 ID 唯一性**：修复添加或复制服务器时输入已存在的 ID 会直接保存成功，导致 ID 冲突的问题。`ServerEditDialog.doValidate` 在新增/复制模式（ID 可编辑）下通过 `ServerManager.getServer` 检查 ID 是否已存在，重复时阻止保存并提示"已存在相同 ID 的服务器，请使用其他 ID"


### 🛠 重构
- **取消信号贯穿传输层**：`RsyncWrapper`（4 处执行点）、`SftpTransferClient`（上传/下载/dry-run）均新增 `cancelToken` 参数，在读取循环中检查取消状态，捕获 `DeployCancelledException` 时销毁进程/断开通道并返回"已终止"结果
- **`launchCancelableTask` 统一任务生命周期**：`FileSyncToolWindowPanel` 提取泛型辅助方法，统一管理 11 个后台任务的 cancelToken 创建/销毁与终止按钮启用/禁用，消除重复样板代码
- **`ServerConfigDeserializer` 兜底 `type` 字段**：新增 `type` 字段解析（缺失/null/非法值兜底为 SSH），避免 1.0.3 同款 NPE 回归；测试补充 4 个用例覆盖


---

## [1.0.5] - 2026-07-11


### ✨ 新功能
- **部署回滚**：在历史标签页选中有备份的部署记录可一键回滚
  - **回滚确认对话框**：显示服务器、目标路径、备份文件、文件数量、部署时间等关键信息，支持预览备份文件列表
  - **执行进度对话框**：实时显示回滚状态、进度条、执行日志；支持取消（回滚不可取消；完成后自动刷新历史、更新报告输出成功通知
  - **回滚服务**：基于 tar 解压恢复，支持错误处理和日志记录；服务层异常捕获 + 底层复用 SshConnection 执行远程命令
  - **历史集成**：仅 DEPLOY 类型、`canRollback=true`、`backupFilePath` 非空的记录才显示回滚按钮
  - **视觉标识**：可回滚的历史记录前自动添加 🔄 图标，直观识别
  - **完整 i18n**：中英文双语 Bundle 覆盖所有 UI 文案

- **远程文件浏览器**：在 IDE 侧边栏以树形结构浏览远程服务器文件系统，支持：
  - **查看**：懒加载目录树，显示文件大小/修改时间/图标；切换服务器、路径跳转（支持历史记忆）、新建/删除目录、刷新
  - **编辑**：双击远程文本文件直接在 IDE 主编辑器中打开，完整语法高亮；`Ctrl+S` 自动写回远程服务器（基于 `LightVirtualFile` + `FileDocumentManagerListener`）；超过 5MB 的文件拒绝打开并提示改用下载
  - **下载**：右键下载文件/目录到本地，或从树中拖拽文件到项目视图直接下载
  - **上传**：从项目视图或系统文件管理器拖拽本地文件/目录到浏览器树，自动上传到目标远程目录
  - **路径历史**：按服务器记忆成功进入过的路径（最多 20 条），可快速跳转、删除单条或清空
  - **自动映射与路径记忆**：首次打开按当前项目路径匹配映射自动定位远程目录；记忆每台服务器上次打开的目录
  - 侧边栏工具窗口（非模态，右键菜单/Alt+Shift+Z/工具窗口按钮均可打开），浏览远程文件不阻塞本地编辑
  - 持久化 SFTP 通道复用 + 自动重连，浏览延迟低；通道异常时自动重连重试
  - 完整中英文双语支持


### 🐛 Bug修复
- **操作按钮占空间**：工具栏按钮改为紧凑无边框风格（icon-only），节省路径栏空间；历史标签页按钮同步改为无边框紧凑样式
- **窗口图标区分**：新增独立的远程文件浏览器图标
- **路径切换报错**：SFTP 通道异常时新增自动重连+重试机制，修复物理路径时偶发 `inputstream is closed` 错误
- **密钥认证文件同步失败**：修复使用密钥认证的服务器在文件同步/部署时报 `Permissions 0644 for 'xxx' are too open` 的问题。根因：终端使用 JSch 库（不检查文件权限），而 rsync 使用系统 ssh（OpenSSH 强制要求私钥权限为 `0600`）。新增自动权限修复机制：检测到私钥权限过松时自动创建临时副本并设置正确权限（仅所有者可读写），传输完成后自动清理临时文件。用户无需手动修改密钥文件权限即可正常部署
- **回滚对话框 Bundle 缺失**：修复 `rollback.dialog.fileCount.unknown` 等 18 个国际化 Key 未定义导致显示原始 Key 的问题；补全中英文双语资源
- **RollbackService 空指针**：修复 Swing 后台线程中 `serviceOf()` 返回 null 的问题。根因：IDEA 服务管理器在非 EDT 线程获取服务存在时序问题。改为构造函数中预取服务实例、后台线程复用，同时 `@Service` 注解改为 `@Service(Service.Level.APP)` 确保注册正确
- **更新报告混入 stderr**：增强 rsync 文件传输行解析逻辑，排除 mise 工具输出、shell 命令标记（`$` / `>`）、版本信息行（`vX.Y.Z`）等非文件输出，确保报告文件列表准确
- **更新报告误判 GLIBC/动态库错误行**：修复远端 shell 初始化或工具链（mise/asdf 等）因 GLIBC 版本不足打印的动态库错误行（如 `/lib64/libc.so.6: version 'GLIBC_2.18' not found (required by ...)`）被 `isFileTransferLine` 误判为已传输文件，导致报告"总文件数"虚增、错误信息被列入"实际更新的文件"的问题。新增基于子串的诊断行过滤（`not found`、`required by`、`glibc`、`libc.so`、`shared object` 等）。进一步改用 rsync `--out-format=::%n::` 定界输出精确识别文件传输行（默认选项分支），从根本上避免 stderr 诊断行被误判；无定界行时回退启发式解析，兼容用户自定义 rsync 选项与 SFTP 后端
- **备份命名无意义**：修复备份文件统一命名为 `backup_{时间戳}.tar.gz`、无法辨识备份来源的问题。改为以备份文件/目录名（取首个相对路径的末段名，可截断）为前缀 + `_bak` + 日期，例如 `updates_bak_20260712_025456.tar.gz`；多文件时为 `xxx_nfiles_bak_{时间戳}.tar.gz`
- **备份命名 `_bak_` 标识缺失**：修复 `doBackup` 对目录或非压缩文件打包时命名缺少 `_bak_` 标识（为 `{源名}_{时间戳}.tar.gz`）与其他备份分支不一致的问题；同时修正 `.tar.gz` 等双扩展名压缩包备份时扩展名被错误拆分（`foo.tar.gz` → `foo.tar_bak_...gz`）的问题
- **备份路径返回目录而非文件**：修复 `doBackup` 成功后返回备份目录路径（而非具体备份文件路径）导致更新报告"备份位置"仅显示目录、回滚时 `test -f` 校验失败的问题。现统一返回具体备份文件路径
- **清空历史按钮图标语义误导**：修复历史标签页「清空」按钮使用历史图标（`AllIcons.Vcs.History`，时钟样式）导致语义与"清空所有历史记录"不符、易被误解为查看历史的问题。改为垃圾桶图标（`AllIcons.Actions.GC`）；同步将顶部「清空日志」按钮的自定义灰色图标替换为平台 `AllIcons.Actions.GC`，颜色随主题自适应，与工具栏其他图标风格统一


### 🛠 重构与体验优化
- **回滚功能细节优化**：
  - 移除对话框中 `<b>` 粗体标签，视觉风格与 IDE 统一
  - 文件数量"未知"改为更友好的提示文案："待确认（回滚执行后将显示实际文件数）"
  - 统一时间格式为 `yyyy-MM-dd HH:mm:ss`，所有历史记录时间显示更规范
  - 备份文件命名规则优化：`{源目录名}_bak_{时间戳}.tar.gz` 替代泛用的 `backup_*.tar.gz`，便于识别来源

- **脚本编辑器复用 IDEA 编辑器能力**：将项目中所有脚本/命令编辑场景从 Swing 原生组件（`JBTextArea` + 手写 `LineNumberGutter`）迁移到 IDEA 平台 `EditorTextField`，统一获得语法高亮、行号、代码折叠、当前行高亮、主题自适应等编辑器能力。

  改造方案对比图见 [docs/script-editor-refactor.svg](docs/script-editor-refactor.svg)。

  **改造范围（8 处场景）**：
  - 可编辑场景：`ScriptEditDialog` 命令模板编辑区、`CommandFieldWithScriptButton` 多行编辑、`CommandFullscreenDialog` 全屏编辑
  - 只读预览场景：`ScriptRunDialog` 命令预览、`ScriptTabPanel` 脚本库预览
  - `MappingEditDialog` 的前置/后置命令输入自动跟随 `CommandFieldWithScriptButton` 升级

  **新增**：
  - `ScriptEditorFactory`：统一创建可编辑/只读 `EditorTextField`，自动探测 Shell Script FileType（IDEA Ultimate 默认提供），未找到时降级 PlainText，保证不依赖外部插件
  - 内置行号、滚动条、当前行高亮；project 为 null 时手动补设语法高亮器，确保无 project 上下文也有高亮
  - 修复 `EditorTextField` 在 `DialogWrapper` 中回车键触发"确定"按钮的问题（拦截 Enter 手动换行）
  - 修复粘贴多行命令变成一行的问题（强制多行模式 `setOneLineMode(false)`）
  - 修复 Tab 键被焦点切换拦截的问题（拦截 Tab 手动插入缩进）

  **移除**：
  - 删除 `LineNumberGutter.kt`（手写行号边栏，`EditorTextField` 内置 gutter 完全替代）
  - `CommandFullscreenDialog` 移除 `sourceFont` 参数（编辑器字体由平台统一管理）

- **大文件拆分**：降低单文件复杂度，不改任何对外 API
  - `BackupService`：从 `DeployService` 抽取 `doBackup`/`doBackupSelected`/`doUnzip` + `BackupResult`/`UnzipResult`，仅依赖 `SshConnection` 参数
  - `ReportBuilder`：抽取 `buildReportGroup` 纯函数；`RemotePathUtils` 抽取 `joinRemotePath` 供备份/报告/部署共享
  - `UiButtonFactory`：从 `FileSyncToolWindowPanel` 抽取 5 个无状态按钮/Action 工厂方法
  - 清理 `DeployService` 未使用字段 `rsyncWrapper`，瘦身约 190 行

- **历史记录持久化实际传输文件**：`HistoryRecord` 新增 `transferred_files` 字段，结构化保存 rsync 实际传输的文件路径（不再只存于报告字符串），增量同步时精确反映本次变更的文件；旧记录兼容（默认空列表）

- **历史按钮间距统一**：移除弹性 `HorizontalGlue`，按钮间距全部改为固定值（功能按钮间 3px、回滚/查看详情与清空间 6px），间距统一可预测

- **历史详情改为弹窗对话框**：原右侧常驻详情面板（`JSplitPane`）占用水平空间且无法关闭，改为双击历史记录或点击「查看详情」按钮弹出 `HistoryDetailDialog`，展示更新文件清单与关键信息，关闭即消失；历史面板恢复单列列表布局


---

## [1.0.4] - 2026-07-10


### ✨ 新功能
- **批量部署**：支持同时选择多个服务器，文件将并行上传到所有选中的服务器，大幅提升多环境部署效率；服务器选择对话框支持按住 Ctrl/Shift 多选，终端也支持同时打开多个服务器连接

- **导出配置时包含 SSH 密钥文件**：导出加密配置时，若存在使用密钥认证的服务器，会提示用户是否将密钥文件内容一并加密导出。导入到另一台机器时自动解密并保存到本地密钥目录（`~/.deploy-x/keys/`），服务器配置的密钥路径自动指向本地文件，无需手动复制密钥。若不选择导出密钥文件，仍按原有方式仅导出服务器配置（密钥路径保留但内容不导出）
- **远程路径选择对话框新增「新建目录」按钮**：在添加/编辑映射、侧边栏操作的远程路径选择对话框中，新增新建目录功能，支持直接在远程服务器上创建目录，无需切换到终端手动操作，创建成功后自动刷新目录列表并选中新目录。
- **服务器下拉列表宽度自适应**：在添加/编辑映射对话框中，目标服务器下拉列表自动适配最长服务器名称的宽度，确保完整显示服务器ID和名称，避免内容截断。



### 🐛 Bug 修复
- **配置导入后服务器丢失密码**：修复导入加密配置后，服务器密码在内存中丢失导致 SSH 连接失败的问题。根因：`ConfigExporter.importConfig` 在保存密码到 PasswordSafe / `.passwords.dat` 后，传给 `ServerManager` 的是 `server.copy(password = "")` 的副本，导致内存中的 `ServerConfig.password` 为空，SSH 密码认证失败。现已改为直接传入带密码的 `ServerConfig`，`ConfigManager.saveServers()` 仍会在写入 `servers.json` 时清空密码字段，行为与现有逻辑完全一致
- **rsync 拉取方向反转**：修复「从服务器拉取」使用 rsync 模式时，生成的 `--files-from` 命令把本地目录当作源、远程目录当作目标，实际变成了上传而非拉取的问题。根因：`buildRsyncCommand` / `buildRsyncFilesFromCommand` 始终固定「本地→远程」的源/目标顺序，未根据 `SyncDirection.PULL` 交换。现已改为按 `options.direction` 动态交换：PULL 时 `远程源 → 本地目标`，PUSH 时维持 `本地源 → 远程目标`，单文件 `pull` 与批量 `pullFilesFrom` 均正确
- **拉取日志不清晰**：修复「从服务器拉取」的执行日志误用「预览分组」标题、信息不明确的问题。下载分组现使用独立的「从服务器拉取分组」标题，并明确打印「拉取方向: 远程服务器 → 本地」「远程源目录 (服务器)」「本地目标目录」，与上传分组的「上传方向: 本地 → 远程」对称，日志一眼可辨操作方向与源/目标
- **Alt+Shift+Z 菜单缺少「从服务器拉取」**：修复 `Alt+Shift+Z` 快捷操作菜单中没有「从服务器拉取」项的问题。已将 `DeployX.PullFromServer` 加入 `ShowDeployXMenuAction` 的菜单列表（位于「同步到服务器」之后），与右键子菜单保持一致
- **rsync 拉取目录/映射根时文件数为 0**：修复「从服务器拉取」选中目录或映射根（相对路径为空）时，`--files-from` 列表为空条目，rsync 实际传输 0 个文件的问题（日志表现为 `[FILES-FROM]` 后无内容、`Number of regular files transferred: 0`）。根因：`DownloadItem.relativePath` 对目录/映射根场景为空，而 `--files-from` 模式无法处理空条目。现已拆分相对路径——空项走整目录递归拉取（普通 `rsync 远程源/ 本地目标`，自动只传差异文件），非空项仍走 `--files-from` 精确拉取，二者可混合并合并结果。SFTP 降级模式下空相对路径同样改为递归下载整个远程目录

- **历史 Tab 展示空白**：修复侧边面板「历史」Tab 在工具窗口初次构建时因 `HistoryManager` 尚未就绪而加载到空列表、之后一直显示为空白（无任何内容）的问题。现改为：① 每次切换到「历史」Tab 时自动重新加载最新记录；② 列表为空时显示明确的占位提示「暂无历史记录」，替代原先令人困惑的空白界面
- **「从服务器拉取」不记录历史**：修复「从服务器拉取」（双向同步的下载路径）执行后历史面板没有任何记录的问题。根因：`downloadBatch` / `processDownloadGroup` 只负责传输，从不调用 `HistoryManager.addRecord`，且 `HistoryRecord.OperationType` 没有拉取类型。现已新增 `PULL` 类型，并在拉取成功/失败后写入历史（仅实际拉取写，dry-run 预览不写），历史列表摘要对 PULL 显示「远程 → 本地」方向；历史「重新部署」对 PULL 记录改为执行「重新拉取」（远程 → 本地），更新报告 operationType 新增 `PULL` 渲染
- **「同步到服务器 / 推送到服务器」不记录历史**：修复右键「同步到服务器」「推送到服务器」执行后历史面板没有记录的问题。根因：这两条路径走 `uploadBatch` → `processUploadGroup`，而历史写入只存在于 `deployBatch` 的 `processDeployGroup` 中。现已在 `processUploadGroup` 内新增 `saveUploadGroupHistory`（type = `UPLOAD`），仅在非 dry-run 的实际同步/推送成功或失败后写入历史；预览（dry-run）明确不写历史
- **历史列表单击误跳转日志页**：修复在「历史」Tab 中单击某条记录会立即跳转到「日志」页签、无法单独选中的问题。根因：`addListSelectionListener` 在单击选中时就触发 `showHistoryDetail()`，其内部 `appendLog` 会切到日志 Tab。现改为 `MouseListener` 双击才查看详情并跳转，「日志」页签；单击仅做选中，不影响后续「重新部署 / 复制报告 / 填充配置」等操作

### 🛠 重构
- **rsync 下载目录统一**：Windows 下 rsync 自动下载解压目录从 `~/.deployx/rsync-win/` 迁移至 `~/.deploy-x/rsync-win/`，与插件其他配置文件（`servers.json`、`.passwords.dat` 等）统一使用 `.deploy-x` 目录。首次访问时自动检测并迁移旧的 `.deployx/rsync-win/` 目录（若存在），用户无需手动操作

---

## [1.0.3] - 2026-07-08

### ✨ 新功能
- **历史记录复制/导出报告**：历史记录 Tab 新增"复制报告"和"导出报告"按钮，可从任意历史记录复制/导出 Markdown 报告（不再仅限最新一次）
- **SFTP 支持 dry-run**：SFTP 降级模式现在支持 dry-run 预览（列出待上传文件而不实际传输），预览同步不再强制要求 rsync
- **传输失败自动重试**：传输失败时自动重试最多 3 次（间隔 2 秒），仅对网络/连接类失败重试，认证失败和路径不存在不重试。`SyncResult` 新增 `attempts` 字段
- **部署后系统通知**：批量上传/部署完成后，当 IDE 窗口未聚焦时弹出 OS 级系统通知，同时始终显示 IDE 气泡通知（可在设置中开关）。Linux 走 libnotify，macOS 走通知中心；Windows 10/11 改用 PowerShell 调 WinRT Toast API（稳定显示在通知中心），弃用平台 `SystemNotifications` 在 Windows 上走的 `java.awt.TrayIcon` 经典托盘气泡（已废弃、`SystemTray.isSupported()` 返回 false 或 AWTException 被吞掉时静默失败）。旧实现因 SVG 图标无法被 ImageIcon 加载也已弃用 `java.awt.SystemTray`
- **新增「通用」设置 Tab**：在 DeployX 主设置页最前面新增「通用」Tab，集中放置语言、系统通知等跨模块通用设置项，后续可继续扩展。语言设置从独立子页并入此处，「部署后系统通知」开关从 rsync Tab 迁入此处（解决该开关埋在 rsync Tab、用户找不到的问题）
- **服务器分组/标签**：服务器新增分组（`group`）字段和逗号分隔标签（`tags`），`ServerManager` 提供 `getGroups()`/`getAllTags()` 用于过滤
- **配置导入导出（加密）**：一键导出全部插件配置（服务器含密码、映射、脚本）为 AES-256-GCM 加密 JSON 文件，在另一台机器上用密码解密导入；ID 冲突可选覆盖或新增
- **多服务器并行部署**：服务器选择对话框支持多选，部署到多个服务器时分组并行执行（线程池，最多 4 并发），`HistoryManager` 加 `synchronized` 保证线程安全
- **命令输入框脚本集成**：上传前/上传后命令输入框统一支持三种操作模式——手动输入命令、从脚本库引用脚本（ScriptRef 标记）、将脚本内容插入到编辑光标位置。该优化统一应用于添加/编辑映射界面和侧边栏操作面板
- **映射编辑对话框脚本输入区域重新设计**：命令输入框从单行升级为多行（带行号边栏 + 代码滚动），字体 13pt Monospaced，对话框 700×800。输入框末端新增全屏按钮，点击后弹出专属全屏编辑对话框（右上角恢复按钮），方便编辑长脚本。全屏/暗色主题下使用 `JBColor` 自动适配

### 🐛 修复
- **服务器列表加载为空**：修复新增服务器 `group`/`tags` 字段后，升级到 1.0.3 的用户打开"服务器管理"看不到任何已保存服务器的问题。根因：旧 `servers.json` 缺失这两个字段，Gson 反序列化时将其设为 `null`（不触发 Kotlin 默认值），随后 `ConfigManager.loadServers` 调用 `server.copy(password = pwd)` 触发 `NullPointerException: parameter group`，异常被吞掉后返回空列表。新增 `ServerConfigDeserializer` 对所有可空/缺失字段做兜底（`group->""`、`tags->[]`），并在 `ConfigManager`/`ConfigExporter` 的 Gson 实例上注册，覆盖配置加载与加密导入两条路径
- **ScriptRef 引用脚本不执行**：修复 `# DeployX ScriptRef: {...}` 标记在 SSH 执行前未被解析、bash 当作注释跳过导致脚本不执行的问题。新增 `ScriptRefResolver`，在 DeployService 的 6 处执行点统一注入解析逻辑——将标记行替换为实际渲染命令后发送到 SSH；脚本不存在时生成 echo 警告而非静默失败

### 🎨 优化改进
- IDE 最低兼容版本从 233 调整为 233.8（IntelliJ IDEA 2023.3.8+）
- **命令输入框交互优化**：ScriptRef 引用标记在文本框中以人类可读格式显示（`#[DeployX] 脚本引用: echo — name=张三` + JSON 标记），替代原始 JSON 字符串；脚本库按钮、全屏/恢复按钮分别使用语义化图标（`AddMulticaret`/`ExpandComponent`/`CollapseComponent`）
- **Dark 主题适配**：行号边栏使用 `JBColor` 自动适配暗色/亮色主题，Dark 下背景为编辑器 gutter 标准暗色（`#313335`），无需手动切换

---

## [1.0.2] - 2026-07-08

### ✨ 新功能
- **脚本导出优化**：导出逻辑适配选中状态 - 未选中任何脚本时导出全部脚本，选中多个脚本时仅导出选中的脚本（JSON 数组形式）
- **脚本批量删除**：删除操作现在可一次性删除所有选中的脚本（此前只会删除选中的第一个）
- **脚本导入冲突处理**：导入时若脚本 id 已存在，提示用户选择「覆盖重复项」或「全部作为新脚本新增」
- **SSH_ASKPASS 密码认证回退**：Windows/Linux 上已安装 rsync 但缺少 sshpass 时，自动回退使用 SSH_ASKPASS 机制提供密码，密码认证的 rsync 仍可正常工作，无需降级 SFTP
- **rsync 一键下载安装（Windows）**：设置面板检测到未安装 rsync 时显示「一键下载安装」按钮，自动下载（GitHub releases，失败切换国内镜像）、解压到 `~/.deploy-x/rsync-win/`、自动配置路径；下载失败提供手动下载链接
- **首次传输安装提示（Windows）**：首次传输时未检测到 rsync 则弹窗询问是否自动安装。选「是」下载安装；选「否」记住选择并静默降级 SFTP（不再提示）。`RSYNC_ONLY` 模式下用户拒绝后也降级 SFTP

### 🪟 Windows rsync 同步优化
- `-e` 后的 ssh 命令整体加引号，避免被 cygwin rsync 错误拆分
- Windows 盘符路径（如 `C:\Users\...`）转换为 Cygwin 风格（`/cygdrive/c/Users/...`），避免盘符被误识别为远程主机
- `--files-from` 改用临时文件（使用完自动删除）替代 stdin 传入

### 🐛 Windows rsync 密码认证修复
修复 Windows 无 sshpass 时密码认证同步报 `exit code 12` / `0 bytes received` 的问题（三个根因，均已实测验证修复）：
- **askpass 脚本格式**：精简 Cygwin rsync 包不含 `sh.exe`，cygwin ssh 通过 `posix_spawnp` 调用 askpass（不解析 shebang），`.sh` 脚本因找不到 `/bin/sh` 报 `No such file or directory`。改用 `.cmd` 脚本（`@type "路径"`），由 `cmd.exe /c` 执行
- **ssh 来源错误**：rsync `-e "ssh ..."` 用裸 `ssh` 时会找到 Windows 原生 `C:\Windows\System32\OpenSSH\ssh.exe` 而非 cygwin ssh，导致 SSH_ASKPASS 机制不兼容。改为显式使用 `rsync.exe` 同目录下的 `ssh.exe`
- **缺少递归**：`-a` 在 `--files-from` 模式下不会展开为 `-r`，选中目录同步时只创建空子目录、不传文件。现已显式补加 `-r`

### 🐛 目录同步修复（全平台）
- 修复选中目录同步时只创建空子目录、不传输目录内文件的问题（同上 `-a`/`-r` 根因，Linux/macOS 同样受影响）

### 🐛 更新报告修复
- **rsync 诊断行误判**：修复 SSH 的 `Warning: Permanently added ...` 等诊断行被误判为文件传输行、拼成远程路径写入报告"实际更新的文件"的问题
- **目录创建行误判**：修复 rsync 输出的目录创建行（如 `antrun/`、`classes/db/desktop/`，以 `/` 结尾）被误判为文件传输行的问题，报告现在只列出实际传输的文件，与 rsync 统计 `Number of regular files transferred` 一致
- **空传输回退问题**：修复增量同步跳过所有文件（0 transferred）时，报告"实际更新的文件"回退到选中路径（含目录）的问题。现在 0 传输时显示"无文件变更"提示，不再误列选中目录或未变更文件

### 🎨 优化改进
- **SSH 优化**：新增 `-o UserKnownHostsFile=/dev/null`，消除精简 Cygwin 环境下 `Could not create directory '/home/<user>/.ssh'` 警告
- **Alt+Shift+Z 菜单定位修复**：改用 `guessBestPopupLocation(dataContext)` 定位弹窗，修复多个 IDEA 项目窗口时菜单弹到错误窗口的问题
- **changelog 统一**：统一 `build.gradle.kts` 与 `plugin.xml` 的 changelog 内容，插件市场显示完整中英文双语版本

---

## [1.0.1] - 2026-07-05

### ✨ 新功能
- **国际化支持**：新增中英文双语界面，支持在 `Settings → Tools → DeployX → Language` 中切换语言（English / 简体中文 / 跟随系统），免重启即时生效
- **DeployXBundle 国际化访问器**：基于 ResourceBundle 的统一国际化访问，精确控制 locale，避免 JVM 默认 locale 干扰
- **语言变更监听机制**：切换语言后，已打开的工具窗口、对话框会即时刷新文案，业务状态不受影响
- **右键菜单动态国际化**：Action 文案随当前语言实时刷新
- **Alt+Shift+Z 快捷操作菜单**：新增快捷键 `Alt+Shift+Z` 快速呼出 DeployX 操作菜单，无需右键即可快速执行常用操作
- **新增操作快捷键**：
  - `Alt+Shift+D` / `Alt+Shift+2`：Deploy（完整部署）
  - `Ctrl+Alt+Y`：Sync to Server（同步上传）
  - `Ctrl+Alt+Shift+P` / `Alt+Shift+3`：Quick Push（快速推送）
  - `Ctrl+Alt+T` / `Alt+Shift+4`：Open SSH Terminal（打开终端）
- **服务器编辑对话框内联测试连接**：添加/编辑服务器时可直接点击"测试连接"按钮验证 SSH 连通性，无需先保存到列表；测试在后台线程执行，不阻塞 UI
- **服务器选择对话框搜索框**：在 `Alt+Shift+Z` 菜单、"打开 SSH 终端"、"部署"、"同步到服务器"等弹出的服务器选择对话框中新增搜索框，支持按 id / 名称 / 主机 / 用户名 实时过滤（不区分大小写）
- **键盘自动聚焦搜索框**：服务器选择对话框打开后无需点击搜索框，直接输入字母/数字即可自动聚焦到搜索框并输入；仅一个匹配结果时按 `Enter` 直接确认
- **密钥文件输入框浏览按钮**：服务器编辑对话框中的密钥文件输入框支持手动输入和文件选择器两种方式
- **服务器选择对话框双击确认**：双击列表项直接确认选择，无需再点 OK 按钮
- **设置面板搜索过滤**：服务器管理 / 映射管理设置面板顶部新增搜索框，支持按 ID / 名称 / 主机 / 用户名（服务器）或名称 / 本地目录 / 服务器 / 远程目录（映射）实时过滤
- **服务器密码加密存储**：服务器密码通过 IntelliJ `PasswordSafe` 加密存储，不再以明文写入 `servers.json`；兼容旧版明文密码，首次加载时自动迁移到 PasswordSafe 并清空 JSON 中的明文

### 🎨 优化改进
- 改进了工具窗口 UI 布局，支持动态语言切换
- 优化了设置页面布局，新增独立的 Language 设置子页面
- 脚本库功能支持国际化
- **右键菜单顺序调整**：将 Deploy 移到 Sync 前面，更符合常用操作习惯
- **更新报告优化**：
  - 修复了上传目录时报告只显示目录名、不显示目录下实际更新文件的问题
  - 新增 `实际更新的文件` 区块，列出 rsync 实际传输的所有文件列表
  - 报告中显示备份文件的具体位置（配置了备份时）
  - 改进了 rsync 输出解析逻辑，精确识别文件名行，过滤进度信息、统计行和计数行
  - 支持 `lib/xxx.jar` 等嵌套目录下文件的完整显示
- **认证方式联动**：服务器编辑对话框中认证方式选择 `PASSWORD` 时仅显示密码输入框，选择 `KEY` 时仅显示密钥文件输入框，避免误填不相关字段
- **服务器选择对话框尺寸加大**：列表高度由 200 加大到 320，对话框宽度由 460 加大到 580，便于浏览较多服务器
- 服务器选择对话框在过滤后保留之前选中的服务器（按 id 恢复），减少切换焦点
- **DeployService 移除 `!!` 强制非空**：9 处 `sshConnection!!` 改为局部非空变量（forEach 内用 `?: return@forEach` 优雅退出，函数体内用 `requireNotNull`），避免后续重构时 NPE
- **抽取 AbstractDeployAction 模板方法**：DeployAction / SyncFileAction / QuickPushAction 三个 Action 共有的"获取文件 → 解析映射 → 选择服务器 → 显示工具窗口 → 执行批处理"流程抽取到 `AbstractDeployAction<T>` 基类，公共方法（`getSelectedFiles` / `showNotification` / `buildCommandAvailability`）移到 `ActionUtils`；三个 Action 从 100+ 行精简到 50 行左右
- **Script 搜索统一改为实时过滤**：`ScriptPickerDialog` / `ScriptSettingsPanel` 的搜索框从 `addActionListener`（需按 Enter）改为 `DocumentListener` 实时过滤，与服务器选择对话框行为一致
- **RemotePathChooserDialog 改用 ProgressManager**：将裸线程 `thread(start=true, isDaemon=true)` 改为 `ProgressManager.run(Task.Backgroundable, canBeCancelled=true)`，支持用户取消；新增 `@Volatile isCancelled` 标志，`dispose()` 时通知后台任务退出，避免对话框关闭后访问失效的 UI 组件
- **Manager 线程安全改造**：`ServerManager` / `MappingManager` 内部列表从 `mutableListOf` 改为 `CopyOnWriteArrayList`，读操作无锁、写操作复制数组；API 完全兼容，避免后台 Action 与 EDT 并发导致的 `ConcurrentModificationException`
- **抽取硬编码中文到 i18n**：把 `SshConnection` / `DeployService` / `ScriptManager` / `SyncService` / `UpdateReportFormatter` / `SftpTransferClient` / `RsyncWrapper` / `ScriptConfig` 等 8 个文件中约 143 处硬编码中文字符串抽取到 `DeployXBundle.properties` / `DeployXBundle_zh_CN.properties`，英文用户不再看到中文残留

### 🐛 Bug 修复
- 修复英文状态下语言设置菜单显示原始 key（如 `%settings.language.configurableName`）的问题
- 修复切换语言后已打开的工具窗口面板未刷新文案的问题
- 修复打开设置页面时的 PluginException 异常
- 修复服务器选择对话框过滤后选中索引越界的问题（原 `doOKAction` 和 `updateCommandOptions` 基于 `servers` 而非过滤后的列表）
- 删除 `SshConnection` 中遗留的 `println("[DEBUG] ...")` 和 `printStackTrace()` 调试输出，避免污染控制台和泄露内部细节
- 修复 `RemotePathChooserDialog` 关闭对话框后后台线程仍访问失效 UI 组件的潜在问题

---

## [1.0.0] - 2026-06-30

### ✨ 新功能
- **服务器管理**：支持 SSH 密码认证和密钥认证，支持连接测试、复制服务器配置、设置默认服务器
- **目录映射**：配置本地目录与远程目录的映射关系，使用自动生成的唯一 ID 管理，名称允许重复
- **智能文件传输**：
  - 支持 `AUTO` / `RSYNC_ONLY` / `SFTP_ONLY` 三种传输模式
  - 基于系统 `rsync` 进行增量传输；rsync 不可用时可自动降级为 JSch SFTP
  - 支持上传文件、目录、多文件批量上传
  - 多文件上传使用 `rsync --files-from` 合并传输，并保持相对路径
- **一键部署**：完整部署流程，按分组执行备份、上传、解压和前后置命令
- **智能备份**：部署前自动备份，支持选择文件打包备份，备份源可独立配置
- **自动解压**：上传后可按配置自动解压压缩包
- **远程命令执行**：支持上传前命令和上传后命令，可单独启用/禁用
- **SSH 终端**：一键打开远程服务器终端，协议层认证真正免密登录
- **脚本库**：可复用的远程命令片段，支持参数化、上下文插值与危险确认
- **日志与历史**：
  - 工具窗口内置"日志"Tab，实时显示 rsync/SFTP 命令与传输输出
  - 支持按服务器拆分日志子 Tab
  - 内置"历史"Tab，可查看部署记录并快速重新部署
- **Markdown 更新报告**：每次上传/部署后生成更新报告，可复制或导出，便于他人按服务器路径增量拉取文件
- **预览同步**：支持 dry-run 预览（需本机可用 rsync）

### 🎨 优化改进
- 插件正式命名为 **DeployX**（从 File Sync Tool 重命名）
- 新增插件图标，视觉设计更统一
- 工具窗口支持右侧停靠，内置操作/日志/历史三个 Tab
- 跨平台传输支持，兼容 Windows、macOS 和 Linux
- 完善的错误处理和连接重试机制
- SSH 连接失败时提供详细的异常信息

---

## [0.x.x] - Beta 版本历史

### 核心功能迭代
- 支持基本的文件同步功能
- 实现 rsync 增量传输
- 添加 SFTP fallback 支持
- 支持多文件批量上传
- 实现按服务器/映射分组的部署流程
- 添加备份和解压功能
- 添加远程命令执行功能
- 实现历史记录功能
- 添加按服务器拆分的日志功能

---

## 版本说明

版本号格式：`主版本.次版本.修订号`

- 主版本号：不兼容的 API 变更
- 次版本号：向下兼容的功能性新增
- 修订号：向下兼容的问题修正

[1.0.6]: https://github.com/zhengmingliang/DeployX/compare/v1.0.5...v1.0.6
[1.0.5]: https://github.com/zhengmingliang/DeployX/compare/v1.0.4...v1.0.5
[1.0.4]: https://github.com/zhengmingliang/DeployX/compare/v1.0.3...v1.0.4
[1.0.3]: https://github.com/zhengmingliang/DeployX/compare/v1.0.2...v1.0.3
[1.0.2]: https://github.com/zhengmingliang/DeployX/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/zhengmingliang/DeployX/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/zhengmingliang/DeployX/releases/tag/v1.0.0
