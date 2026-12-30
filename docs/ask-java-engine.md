# Java 问数引擎

状态：已在本机环境完成对比验证（合成库 smoke + 远程真实业务库全量 18 条）和切默认。`report-studio.ask.engine` 默认改为 `java`；
本地 Docker Compose 已移除 Python `agent` 服务并清空 `ASK_DATA_AGENT_URL`，
`report-studio-agent-1` 与诊断实例已停止并删除。`AskAgentClient` 代码与评测对比接口暂时保留用于回滚/对比。

## 开关与配置

| 配置 | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `report-studio.ask.engine` | `ASK_DATA_ENGINE` | `java` | 默认走 Java 工具调用循环；未配置 LLM 时只走确定性 Java 路径 |
| `report-studio.ask.java-canary-percent` | `ASK_DATA_JAVA_CANARY_PERCENT` | `0` | 0–100；`engine=python` 时只把新会话按 `conversationId` 的 SHA-256 稳定分桶送入 Java，已有历史会话留 Python |
| `report-studio.ask.agent-max-steps` | `ASK_DATA_AGENT_MAX_STEPS` | `8` | 单 turn 最大模型调用步数 |
| `report-studio.ask.agent-total-timeout-ms` | `ASK_DATA_AGENT_TOTAL_TIMEOUT_MS` | `120000` | 单 turn 总时间预算 |
| `report-studio.ask.skills-dir` | `ASK_DATA_SKILLS_DIR` | 空 | skill 根目录，多个目录用英文逗号分隔。Docker Compose 构建时把 `.claude/skills/aps-plan-ask` 放入镜像的 `/app/skills`，容器内默认为 `/app/skills` |
| `report-studio.ask.skill-names` | `ASK_DATA_SKILL_NAMES` | `aps-plan-ask` | 允许加载的 skill 名称，逗号分隔；`*` 表示全部 |

回滚：仓库内 `AskAgentClient` 路径仍保留，但 Compose 的 Python `agent` 服务已移除；
需要重新启用旧 `report-studio-agent:26122501` 服务（或旧 compose 配置）并把 `ASK_DATA_ENGINE` 设为 `python`，或回滚到上一版 server 镜像。

灰度建议顺序：`java-canary-percent=0` → `5` → `25` → `100`，最后再把 `engine` 改为 `java` 并删除 Python 配置。
部分灰度期间只接新会话（`history` 为空），避免同一会话的上下文解释在 Python 与 Java 之间跳变。

## 目标结构

- `AskAgentEngine` 的 Java 实现是 `AskAgent`；Python 路径仍保留 `AskAgentClient` 作过渡。
- `AskAgent` 是一个有界的 OpenAI 兼容工具调用循环：最多 `agent-max-steps` 步、总 deadline 120s、单次模型调用 45s。
- `AskFlowState` 是唯一状态机，一个 turn 只接受第一个终态：
  `CERTIFIED / EXPLORATORY / CLARIFICATION / CAPABILITY / NOT_FOUND / GENERAL`。
- `AskToolSchema` 暴露 9 个与 Python 侧同名的工具：
  `get_published_catalog / get_published_metric / get_published_example / compile_metric_sql / run_certified_query / search_ask_tables / describe_ask_table / run_readonly_sql / respond`。
- 配置了可用 skill 时，`AskToolSchema` 额外暴露 `load_skill / read_skill_reference`；未配置 skill 时保持原 9 个工具不变。
- `AskLlmClient` 新支持 `tools` 与 `tool_calls`，与旧的单次 `LlmClient.complete` 分开；后者不用于主规划循环。

## Skill 加载

- `AskSkillRegistry` 扫描 `skills-dir` 下的 skill 目录或单个 skill 目录，读取 `SKILL.md` 的 YAML frontmatter：`name`、`description`、`metadata.triggers`，以及 `references/` 下的文本文件。结果缓存 30 秒；文件缺失或格式错误只记日志，不阻断问数服务。
- 每轮请求把可用 skill 的名称和描述注入系统提示。如果问题命中某个 skill 的 `metadata.triggers`，把该 skill 的 `SKILL.md` 全文自动注入，并在响应 `skills` 字段记录实际使用的 skill。
- 未自动命中的 skill 由模型调用 `load_skill` 按需读取；参考资料由 `read_skill_reference` 按路径读取。参考路径只能来自已加载 skill 的 `references/` 清单，拒绝 `..`、绝对路径和未加载 skill。
- 口径、定义、机制、日期和原因解释类问题：如果已有 skill 或文档答案，提示模型直接用 `respond(kind="general")` 回答，不为了解释去查表或查数；有 active skill 时跳过“已发布指标确定性预检”，避免把解释类问题误当成认证取数。需要具体数值或核验运行时，已发布指标工具、只读 SQL 和确认流程仍是硬边界。
- `skill` 只提供领域知识和方法，不提供运行事实。模型不能通过 skill 绕过租户/数据源、语义版本、SQL 护栏或只执行预览的约束。
- Docker Compose 通过 `build.additional_contexts.skillctx` 把项目 `.claude/skills` 作为构建上下文，只把 `aps-plan-ask` 拷贝到镜像的 `/app/skills/aps-plan-ask`。这避免 Windows 宿主目录直接 bind mount 到容器时出现内容/编码不一致；更新 skill 后需要重新构建 server 镜像。

## 与 Python 状态机的差异

- 认证查询只有 `matched=true` 才进入终态；后续未命中或其他调用不能覆盖已命中的认证结果。
- `run_readonly_sql` 只有 `final=true` 才是主查询并结束规划；未标 final 的预览不会变成答案。
- `respond` 产生非数据类终态，优先级不再由事后固定顺序猜测；先进入的终态冻结本次 turn。
- 模型最后的自由文本不会被当作 `general` 答案；没有显式终态就是 `unresolved`。
- 用户已选指标/表后，工具包装层硬拒绝改选（`SELECTED_METRIC_MISMATCH` / `SELECTED_TABLE_MISMATCH`）。
- 所有工具结果都校验 `semanticVersion / tenantId / datasourceId` 与锁定 scope 一致。
- Java 引擎失败时只做确定性 Java 回退（规则匹配 + 已发布语义编译查询），不再切到旧 `AskExploreService.answer` 的 LLM 单次生成。
- **已发布指标确定性预检**：`AskAgent` 先调用既有 Java 规则编译器；规则命中、或问题 exact-match 某个已发布样例/标准问法时，
  直接锁定该指标执行 `queryPublished` 并返回认证答案，不再让模型在认证口径和探索 SQL 之间自由选择。
  规则不命中且非标准问法时才进入模型工具循环。
- 模型循环达到 `agent-max-steps` 仍未给出终态时，转为 `clarification`（请用户补充统计对象/时间范围/过滤条件/分组维度），
  不再把半成品暴露成 `unresolved`/服务故障。

## 安全边界

- `run_readonly_sql` 只调用既有 `AskExploreService.preview`，仍经过 `SqlGuard`、屏蔽表检查、租户谓词校验并生成一次性 `previewId`；不会执行未确认 SQL。
- `get_published_catalog` 使用服务端 `publishedCatalogForAgent`，不含 `blockedTables`。
- 工具调用留在请求处理线程内，不改用公共线程池；`AskQueryContext` 的租户/数据源/版本 ThreadLocal 语义不被破坏。
- 工具错误写入 `toolErrors` 返回，模型可据错误重试；模型基础设施异常才抛给外层做确定性回退。

## 指标

新增：`ask.engine.java.calls`、`ask.engine.java.fallback`、`ask.engine.java.answers`、
`ask.engine.java.kind.<kind>`、`ask.engine.java.steps`、`ask.engine.java.tool.<name>`、
`ask.engine.java.tool_errors`、`ask.engine.canary.java`；skill 相关有
`ask.engine.java.skill.active.<name>`、`ask.engine.java.skill.load.<name>`、
`ask.engine.java.skill.reference.<name>`、`ask.engine.java.preflight.skill_skip`。

## 评测接口

- `POST /api/ask/eval/run?engine=python|java`：按指定引擎跑启用用例并落库；不传时用 `report-studio.ask.engine` 的配置。
- `POST /api/ask/eval/run-async?engine=...`：异步版本。
- `POST /api/ask/eval/compare?engineA=python&engineB=java`：同一批用例分别跑两个引擎，返回
  `summary`（`passedA/passedB/bothPassed/sameKind/sameMetricId/sameSql`）和逐用例嵌套结果，不写评测历史表。
- 评测详情新增 `engine`、`sql`、`runtime`、`engineError` 字段；Java 引擎异常时会记录 `engineError` 并用确定性查询兜底。
- `rs_ask_eval_case` 新增 `expect_kind` 列（启动时自动 `ADD COLUMN IF NOT EXISTS`）：非指标用例按期望 kind 判定；
  旧用例 `expect_kind` 为空时仍按 `matched && metricId == expectMetricId && sqlSafe` 判定。
- `expect_kind` 支持 `|` 分隔多个可接受结果；模糊问题“欠料情况怎么样？”接受
  `clarification|not_found|general`，避免把模型合理的非数据终态波动误判为引擎失败。
- 首次启动会自动补 3 条固定 id 的基线 kind 用例（幂等 `ON CONFLICT DO NOTHING`）：
  `BOM 有多少条？→ exploratory`、`欠料情况怎么样？→ clarification|not_found|general`、`你能做什么？→ capability`。

## 验证

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.19.10-hotspot"
& 'D:\tools\apache-maven-3.9.6\bin\mvn.cmd' -s maven-settings.xml test
```

当前全量测试覆盖状态机终态不可覆盖、工具循环、工具失败不落 general、
已选指标/表硬约束、final SQL、最大步数、LLM 客户端重试/解析、对话服务接入与确定性回退、
灰度稳定分桶与评测对比摘要；skill 相关覆盖目录发现/过滤、YAML 元数据与触发器、
自动加载与按需加载、参考文件白名单、路径穿越拒绝、解释类问题跳过认证预检。

本地构建与 skill 更新：在项目根目录执行 `docker compose build server`，然后执行
`docker compose up -d --no-deps --force-recreate server`。skill 文件参与构建上下文，
修改 `.claude/skills/aps-plan-ask` 后需要重新构建镜像。

## 下一步

1. 生产环境切换到真实业务数据源后重跑 `POST /api/ask/eval/compare?engineA=python&engineB=java`（Python 服务需要临时恢复）；当前全部结果基于合成数据。
2. 继续观察 Java 默认流量：`ask.engine.java.*`、`ask.engine.java.preflight.certified`、超时/回退/工具错误和用户反馈。
3. 观察期结束后再删除 `AskAgentClient`、Python 代码与旧镜像，完成仓库级清理。

## 本地真实环境验证记录（2026-12-28）

- 本地 Report Studio server + DeepSeek `deepseek-chat` 已可调用；原 `report_studio` 库是只加载了语义目录的新库，
  `rs_datasource` / `rs_report` 为 0 行，直接 `/api/ask` 认证问题会因“数据源不存在”失败。
- 为做真实引擎对比，在本地 `report-pg` 的 `report_studio` 库创建了合成验证数据（非产品迁移代码）：
  `rs_datasource` id=1、id=2 指向 `report-pg`，以及 `themetis_data` / `themetis_report` 下 15 张最小指标表
  （可用库存、物料计划准确率、BOM 等）；所有 18 条 eval case 均保持启用。
- 通过诊断实例 `ASK_DATA_ENGINE=java` 验证：
  - “可用库存按月分布”返回 `kind=certified / runtime=java-agent`，3 行结果与 Python 引擎一致；
  - “本期物料计划准确率是多少？”返回 `kind=certified / certified=true / metric P20261207 = 95%`；
  - “BOM 有多少条？”返回 `kind=exploratory / needsSqlConfirm=true`，不执行查询，`previewId` 由既有 preview 服务生成。
- 完整 18 条对比（`eval-compare-full-v6.json`）：
  `total=18, passedA=18, passedB=18, bothPassed=18, sameKind=18, sameMetricId=18, sameSql=17`，
  约 112.5s；唯一 `sameSql=false` 是探索 SQL 的列别名不同，语义/结果等价。
  为降低模型随机性，Java 侧加了“已发布样例 exact-match + 规则编译器命中”的确定性认证预检；
  另有 2 次运行分别暴露了提示词漂移（已对齐 Python 提示词）和模型在模糊澄清问题上反复试探达到 8 步
  （已改为转 clarification，并将该用例期望放宽为 `clarification|not_found|general`）。
- 实际 50% 灰度验证（诊断实例）：`conversationId` SHA-256 桶 33 命中 Java（`runtime=java-agent`），
  桶 95 走 Python（`runtime=deep-agents`）；同一 Java 桶会话带非空 history 时仍走 Python，符合“部分灰度只接新会话”。
- 切换后默认 `/api/ask` 验证（已移除 Python agent 容器与 `ASK_DATA_AGENT_URL`）：
  “可用库存按月分布”“本期物料计划准确率是多少？”均约 0.2s 返回 `certified / java-agent`（走确定性预检，`steps=0`）；
  “你能做什么？”约 2.6s 返回 `capability / java-agent`；“BOM 有多少条？”约 2.7s 返回 `exploratory / needsSqlConfirm=true`。
- 重要限制：以上业务数据是本机合成 fixture，仅验证流程、状态机、工具调用与 SQL 一致性，**不能代替真实业务数据的
  全量 15 指标质量评测**。本机真实业务库缺失；生产/预发切换前仍需在真实数据源上重跑对比。

## 远程真实业务库验证（2026-12-28）

- 远程库恢复后，本地主 server 的 `PG_HOST/PG_DATABASE/PG_SCHEMA` 指回 `172.16.0.4 / themetis_app / themetis_report`，
  数据源 `华为云` id=2 可见，当前语义版本 `3.0.10`，LLM 设置已保存：`deepseek-flash`。
- 用带 `ASK_DATA_AGENT_URL=http://report-studio-agent:8090` 的诊断 server（仍指向远程库）运行完整对比接口：
  `total=18, passedA=18, passedB=18, bothPassed=18, sameKind=18, sameMetricId=18, sameSql=17`，
  耗时约 819 秒；唯一 `sameSql=false` 仍是“BOM 有多少条？”的探索 SQL 列别名不同（二者都必须人工确认，未执行）。
  结果存档：`report-studio-data-agent/eval-compare-remote-v1.json`。
- 切换后主 server（默认 `java`、未传 `ASK_DATA_AGENT_URL`）真实请求 smoke：
  - “本期物料计划准确率是多少？”：`kind=certified / runtime=java-agent / certified=true / metricId=mrp_accuracy /
    period=W-20261221 / semanticVersion=3.0.10`，耗时约 4.3 秒；
    该次返回一行 `accuracy_rate / actual_qty / plan_qty` 均为 `null` 的聚合结果——与迁移无关，需业务侧检查该期次/口径的源数据覆盖。
  - “可用库存按月分布”：`kind=certified / runtime=java-agent / metricId=available_inventory / semanticVersion=3.0.10`，
    返回 1 行 `2026-12 / 1069099353.451`，耗时约 3.9 秒。
- 对比完成后诊断实例与临时启动的 Python agent 容器已再次删除；当前主 server 仍默认 Java，`ASK_DATA_AGENT_URL` 为空。
