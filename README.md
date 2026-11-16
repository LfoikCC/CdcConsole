# Fluxa Console

一个控制面贯通 **数据接入 → 数据开发 → 数据分析**：CDC 增量同步、可视化数据流编排、数据集管理与 BI 看板，共用同一套登录、权限和审计。后端 Spring Boot 3 / Java 21，前端 Vue 3 + Vite。

| 能力 | 菜单位置 | 说明 |
| --- | --- | --- |
| 同步任务 | 同步任务 / 任务监控 / 告警中心 | CDC 增量同步：多源表、多目标订阅、可靠投递、位点恢复、数据核对 |
| 数据准备 | 数据准备 → 数据账户 / 数据集 | 统一管理源/目标连接；把库表、SQL、Excel、离线落地物化成数据集 |
| 数据开发 | 数据开发 → 数据流 | DAG 画布编排：数据库/SQL/数据集节点 + 14 种算子，支持手动运行与定时调度 |
| 数据分析 | 数据分析 → 数据看板 | 基于数据集搭建看板：12 类图表卡片，发布后生成只读快照 |

## 目录（按关注点跳转）

- 入门：[启动与构建](#启动与构建) · [登录与权限](#登录与权限) · [测试](#测试)
- 数据接入：[任务配置](#任务配置) · [可靠投递](#可靠投递) · [位点与目标表恢复](#位点与目标表恢复) · [运维与 API](#运维与-api)
- 数据准备：[数据账户与数据集](#数据账户与数据集)
- 数据开发：[数据流与算子](#数据流与算子)
- 数据分析：[数据看板](#数据看板)

## 启动与构建

需要 JDK 21、Maven 3.9+。执行 `mvn package` 会安装前端依赖、构建 Vue 页面并打入 Spring Boot JAR。运行 `java -jar target/cdc-platform-0.1.0-SNAPSHOT.jar` 后访问 `http://localhost:8080`。前端开发可在 `frontend/` 执行 `npm ci && npm run dev`；Vite 默认代理 `/api` 到 `127.0.0.1:8080`。

如果通过 Docker 容器运行 Maven 并挂载源码，请额外挂载独立 volume 到 `/workspace/frontend/node_modules`，隔离 Linux 原生模块与宿主机的 macOS `node_modules`；宿主机开发依赖仍用宿主机 `npm ci` 安装。

默认 H2 数据库及事件缓存位于 `./data`。通过 `CDC_DATA_DIR` 修改路径，通过 `SERVER_PORT` 修改端口。首次启动由 Flyway 建表；旧配置库会 baseline 到 V1 并迁移到任务模型。原表映射保留，但写入 API 已废弃（HTTP 410）。迁移后的任务处于停止状态，不复用旧 CDC checkpoint。

## 登录与权限

仅提供 Web 控制台，同源 REST 和 fetch SSE 使用 H2 持久化的 8 小时会话。首次安装创建管理员 `admin / admin123`；后续启动不会重置。登录页不展示或预填默认凭据。请在上线前通过当前用户菜单修改密码。

- 只读用户：查看业务、审计及脱敏连接。
- 普通用户：已有任务运维、订阅暂停恢复、连接测试、重试、核对、恢复和审计导出。
- 管理员：业务配置、用户、SMTP、邮件规则和系统设置。

所有 API（含兼容接口和 SSE）均强制鉴权。写请求先获取 `GET /api/auth/csrf`，随后携带 `X-CSRF-Token`；登录时轮换会话。Cookie 为 HttpOnly / SameSite=Strict，HTTPS 使用 Secure。反向代理须正确传递 HTTPS 协议，并保持同源和长连接；不要将 API 跨站公开。停用、删除、角色变更及重置密码会撤销关联会话与 SSE。用户名不重复使用，最后一名启用管理员受保护。

侧栏“监控 / 审计日志”记录真实操作和恢复结果。日志仅保存脱敏配置，不保存密码或业务行。默认保留 180 天，可通过 `cdc.audit.retention-days` 调整。普通用户及管理员可导出当前过滤的 CSV。

## 任务配置

从“同步任务”创建任务，依次选择连接与同步模式、源数据库和多张表及目标对象、字段映射和性能档位，最后做连接、主键、类型、目标表和 CDC 前置条件校验。目标表通过元数据选择；Kafka 从 broker 的 Topic 列表逐表选择。源/目标表均需有主键（Kafka 目标例外）；一个任务内不能将两张源表映射到同一目标表。

- `FULL_INCREMENTAL`：Debezium 一致性快照 Upsert 到目标，再从快照位点消费变更；不清空目标表，也不删除目标端独有的历史行。
- `INCREMENTAL_ONLY`：首次启动从当前日志位点消费，不复制已有行。
- MySQL 须启用 `log_bin=ON`、`binlog_format=ROW`、`binlog_row_image=FULL`，并授予所需复制权限。SQL Server 需要数据库和每张源表启用原生 CDC。
- StarRocks 作为源端仅支持主键快照对比轮询，不保证严格一致；其目标端使用 Stream Load。

暂停保留采集位点、投递位点和待投递批次，恢复时先按序投递积压批次，再继续投递新事件。停止会清除源端采集器位点，并将当前未完成批次标记为 `CANCELLED`；批次文件保留用于审计，但下次启动不会重放。运行期间只能改任务名称和描述；改连接、模式或字段映射需先停止。单表失败时其余表继续运行，任务进入 `DEGRADED`；全部失败则为 `FAILED`。抓取时间由后端生成 `Instant`，按任务时区（默认 `Asia/Shanghai`）格式化。

## 可靠投递

任务内每张表采用独立的顺序投递队列，并维护两个互不混用的位点：

- `capturePosition`：CDC 批次写入本地不可变 `.ready` 文件、执行 `fsync`、原子重命名并登记成功后推进。Debezium 只等待可靠落盘，不等待远程目标恢复。
- `deliveryPosition`：目标端确认整个批次成功后推进，用于表示业务数据实际同步进度。

服务重启时会先恢复中断的 `DELIVERING` 批次和数据库中尚未登记的 `.ready` 文件，再允许对应表继续采集。目标端不可用时从本地批次重试，不重新扫描源表或重跑全量快照。同一 mapping 同时最多投递一个批次，失败的头部批次不会被后续批次越过；不同 mapping 可以并行。

关系型目标按主键实现幂等写入：MySQL 使用批量 `INSERT ... ON DUPLICATE KEY UPDATE`，SQL Server 使用带 `HOLDLOCK` 的参数化 `MERGE`，DELETE 使用完整映射主键。连接和 `PreparedStatement` 在同一 mapping 的连续批次间复用，每个批次使用一个事务，任意语句失败时整批回滚。

StarRocks 使用 Stream Load。`STEADY` 每个请求最多 500 行，`FREQUENT` 最多 2000 行，同时受 10 MB 请求体限制；一个本地批次可以拆成多个 part，所有 part 成功后才推进投递位点。part 使用稳定 label，重试时先确认既有 label 的状态，DELETE 通过 `__op=1` 写入主键表。

可重试错误默认最多执行 6 次（首次加 5 次重试），退避约为 1、2、4、8、16 秒并带抖动。超过次数后只停止失败表，保留批次文件和双位点。待投递数据默认上限为 10 GB；达到上限时对应采集回调失败且不提交采集位点，以形成背压而不是丢弃事件。成功批次文件默认保留 7 天。

## 位点与目标表恢复

任务详情“位点”区分源采集与各目标投递位置、真实本地积压和采样历史。MySQL 显示 binlog 文件/位置/行，SQL Server 显示 LSN，StarRocks 为快照差异轮询。未知事件时间不推算；活动任务每分钟采样，源端检查按连接和数据库缓存最多一分钟。只读查看不会访问源数据库，诊断执行源端只读查询。

单表重跑、从失败批次继续、从上次成功投递后继续及按本地采集时间回放均明确选择目标表。预检验证文件、校验和、连续性、映射版本和 generation，返回五分钟计划，提交再次校验。恢复串行接管该目标表，保持其他表/目标继续运行，不回退共享 Debezium 位点。文件引用及游标持久化；目标失败可重试同一作业，重试使用相同批次 ID / Stream Load label，主动回放使用新 label，处理量单独统计。

全量重跑先完整落盘目标专属快照，再追平持久化序号及源端边界；MySQL 需要查询 binlog 状态权限，SQL Server 必须启用 SNAPSHOT 隔离及允许读取 CDC 时间/LSN 映射。采集未追过边界时不能假装成功。扫描不完整的快照需要显式重试扫描；完整快照投递失败可从已有文件继续。StarRocks 源仍采用快照差异轮询，不能等同事务日志 CDC。

默认按主键覆盖，**不清空目标**，源已不存在的历史目标行不会自动删除。Kafka 回放重新发送消息，必须确认重复风险并由下游按事件 ID 去重。保留期默认七天，但可回放范围以实际连续有效文件为准；不支持任意源位点编辑、跳过日志缺口、历史时点还原或 TRUNCATE 同步。

运维 API：`/api/tasks/{id}/checkpoints`、`/checkpoints/history`、`/checkpoints/diagnose`、`/recoveries/precheck`、`/recoveries`、`/recoveries/{recoveryId}/actions/{pause|resume|retry}`。任务整体暂停或停止时请先恢复任务，再提交恢复操作。

数据库 Logo 来源及使用说明见 [frontend/public/brands/README.md](frontend/public/brands/README.md)。DBX 入口、Host API、Bearer 免登录配置、探针和插件打包已移除；旧 Git 历史不改写。
## 运维与 API

任务详情包含概览、表配置、运行实例、指标、日志和数据核对。每分钟采样指标，默认保留 7 天；告警可确认或解决。数据核对按业务变更时间字段计算已闭合的半开窗口，先比较 `ROW_COUNT` 和用户选择字段的 `SUM`、`MIN`、`MAX`、空值数、布尔计数等指标；只有聚合不一致时才流式扫描窗口并按主键分批查询另一端，定位目标缺失、目标冗余和字段不一致。CDC DELETE 通过独立审计表验证目标端是否仍可见。每次运行统计全部差异，但最多保存 1000 条明细；只报告，不自动修复。Kafka 目标不支持数据核对。

每张表启用核对时必须选择已映射的日期时间字段和至少一个业务核数字段。建议为源端、目标端的核对时间字段建立索引。新任务默认延迟 120 分钟、窗口 60 分钟，并可选择定时核对和全量同步完成后自动核对。数据核对支持增量窗口、指定时间范围和全量三种模式；全量模式可能产生较高查询负载，应在低峰期或只读副本执行。旧任务升级后核对配置默认为关闭，不再运行旧式全表主键核对。

主要接口：

- `GET/POST /api/tasks`、`GET/PUT/DELETE /api/tasks/{id}`；更新配置提交 `version` 做乐观锁。
- `POST /api/tasks/validate`、`POST /api/tasks/{id}/actions/{start|pause|resume|stop}`。
- `GET /api/tasks/{id}/{instances|metrics|logs|reconciliations}`，`POST /api/tasks/{id}/reconciliations`。提交核对异步返回 HTTP 202 和运行 ID；请求可指定 `INCREMENTAL`、`RANGE` 或 `FULL`、表 ID、时间范围和是否下钻。
- `GET /api/tasks/{id}/reconciliations/{runId}` 返回每张表的指标和分类统计；`GET /api/tasks/{id}/reconciliations/{runId}/discrepancies` 使用 `page`/`size`/`type` 查询差异明细。
- `GET /api/tasks/{id}/delivery-batches` 使用 `status`/`page`/`size` 查询本地投递批次；`POST /api/tasks/{id}/delivery-batches/{batchId}/retry` 只重放指定失败批次，不重置源端位点或重新执行快照。
- 日志使用 `page`/`size` 服务端分页；指标可传 `page`/`size` 获取分页结果，不传时返回图表所需的时间范围序列。
- `GET /api/alerts`、`POST /api/alerts/{id}/{acknowledge|resolve}`、`GET /api/runtime/events`（SSE）。
- `GET/POST /api/sources`、`GET/POST /api/targets` 及各自的元数据、连接测试接口。

## 数据账户与数据集

“数据账户”统一管理数据库连接，原来的“数据连接”页面已并入此处。连接既用于同步任务的源/目标，也用于数据集探查与数据流落地。

数据集是数据开发和 BI 的共同输入，共四种来源：

- `TABLE` 库表：从已配置账户选择库和表。
- `SQL` 自定义查询：编写只读 SQL 物化为数据集。
- `EXCEL` 上传：上传 Excel 文件并物化。
- `EXTRACT` 离线落地：由数据流中的数据集输出节点写入。

数据集用「字段名（别名）→ 原始字段」维护映射，可查看样本行、追加/替换数据、刷新。BI 通过 `datasetId` 取数，数据流的 `DATASET_INPUT` 节点也直接消费数据集。

主要接口：`/api/datasets`（CRUD）、`/api/datasets/db/inspect`、`/api/datasets/extract`、`/api/datasets/excel`、`/api/datasets/{id}/rows`、`/append`、`/replace`、`/refresh`；账户接口见 `/api/accounts`。

## 数据流与算子

“数据流”是一张 DAG：节点负责取数或落地，连线定义数据流向。前端在画布上拖拽编排，后端由 `DevFlowExecutor` 执行（手动运行或按 CRON / INTERVAL 定时调度），运行状态为 `RUNNING / SUCCEEDED / FAILED`。

节点类型：

- 来源：`DB_INPUT` 数据库输入、`SQL_INPUT` SQL 输入、`DATASET_INPUT` 数据集输入、`SUB_FLOW` 子数据流。
- 落地：`DB_OUTPUT` 数据库输出、`DATASET_OUTPUT` 数据集输出（即离线数据集）。
- 算子 `OPERATOR`：字段选择、行过滤、排序、去重、分组聚合、添加计算列、值替换、Null 值替换、合并列、行拼接、关联数据、行转列、列转行、SQL 算子，共 14 种。`UNION` / `JOIN` 需要两个上游输入。

编辑时可对节点做结果预览；保存前做 DAG 校验（连线、必填配置、上游列是否存在）。运行详情记录每个节点的执行情况和日志，可取消正在运行的实例。

主要接口：`/api/flows`（CRUD）、`/validate`、`/schedule`、`/schedule/preview`、`/schedule/presets`、`/runs`、`/runs/{runId}/cancel`、`/nodes/{nodeKey}/preview`。前端路由：`/dev/flows`、`/dev/flows/:id/edit`、`/dev/flows/:id/runs/:runId`。

## 数据看板

“数据看板”基于数据集搭建，一个看板由若干卡片组成，卡片按 12 列网格定位（`x/y/w/h`）并携带配置（维度、指标、筛选、格式化）。卡片类型包括：数据表、指标卡、柱状图、条形图、折线图、面积图、饼图、漏斗图、柱线组合、堆积柱状、散点图、文本。

- 指标聚合支持 `SUM / COUNT / COUNT_DISTINCT / AVG / MIN / MAX`；数值可配置货币符号、K/M/万/亿缩放与单位。
- 数据表卡片支持服务端分页与多维聚合统计；发布页为只读，走服务端分页接口。
- 看板状态为 `DRAFT / PUBLISHED`：发布会生成冻结快照，未发布时编辑态实时查询；只读用户只能查看已发布快照。

主要接口：`/api/bi/dashboards`（CRUD）、`/publish`、`/unpublish`、`/data`、`/query`、`/cards/{id}/rows`、`/datasets/{id}/values`。前端路由：`/bi/dashboards`、`/bi/dashboards/:id/edit`、`/bi/dashboards/:id`。

## 测试

`mvn test` 运行后端测试；`cd frontend && npm test` 运行前端单元测试。应用测试会验证 Flyway V11 可从空库和旧库升级，批次文件测试会验证稳定批次 ID、校验和与恢复读取；核对适配器测试覆盖 MySQL、SQL Server 和 StarRocks 的标识符引用、聚合表达式与批量参数限制。`MySqlTaskIntegrationTest` 使用 Testcontainers MySQL 8.4 验证全量、并发写入、增删改、暂停恢复以及目标端独有行保留。测试需要可访问的 Docker daemon；没有 Docker 时该测试会跳过，务必检查测试报告的 `skipped` 数。独立的 SQL Server、StarRocks Stream Load 和真实 MySQL 到 StarRocks 故障恢复验收仍需要可用环境；千万级数据上线前应在低峰期或只读副本压测，并覆盖“目标已提交但本地成功标记尚未写入”等进程终止点。

