# 团队协作 Agent（项目群聊）

> 状态：设计 + 实现中（分支 `feat/team-collab-agents`）
> 目标读者：要维护这块代码的人

## 1. 一句话说明

用户在「项目群」里说一句话，**核心 agent（项目经理兼调度）**判断当前该谁干活，
把活派给对应角色的 agent；每个 agent 在自己**独立的沙箱目录**里干活，
干完把结论与产物交回群；用户随时可见每一步，并可随时插话纠偏。

用户不再需要逐环节手动推进，只需在关键节点确认。

## 2. 角色与阶段

| 阶段 | role_key | 角色 | 主要产出 | 默认能力 |
| --- | --- | --- | --- | --- |
| 1 | `requirement_collector` | 需求收集师 | 需求清单（目标/角色/场景/约束/待确认项） | 只读 |
| 2 | `requirement_analyst` | 需求分析师 | 需求规格（范围/优先级/验收标准/风险） | 只读 |
| 3 | `design_writer` | 设计文档输出师 | 技术设计（架构/数据模型/接口/表结构） | 只读 |
| 4 | `coder` | 代码落地师 | 可运行的代码改动 | 全部允许 |
| 5 | `tester` | 测试师 | 测试用例 + 执行结果 + 缺陷清单 | 全部允许（需跑命令） |
| 6 | `deployer` | 部署师 | 部署方案 + 部署记录 + 验证结果 | 全部允许 |
| 7 | `acceptor` | 验收师 | 验收报告（逐条对照验收标准） | 只读 |
| 8 | `feedback_handler` | 客户反馈师 | 反馈归类 + 下一轮迭代建议 | 只读 |
| — | `manager` | 项目经理（核心 agent） | 调度决策、群内播报、交付总结 | 只读 |

**阶段顺序是软约束**：默认按上表推进，但允许跳回（用户提意见 → 回到需求分析或代码落地），
也允许跳过（用户说「直接写代码」）。由核心 agent 根据用户意图判断，不由代码硬编码卡死。

## 3. 分层设计

```
team_group        项目群（= 一个完整的开发周期）
  ├─ team_member  群成员 = 一个角色实例 = 一个隐藏 chat_session + 一个沙箱目录
  ├─ team_message 群消息（整体上下文：用户 / 核心 agent / 各角色 agent / 系统事件）
  ├─ team_task    派活记录（一次派活 = 一条任务，含指令、状态、结论）
  └─ team_artifact 交付产物（任务产出的文件，已复制进共享区）
```

### 3.1 沙箱目录

```
{teams根目录}/                          ← harness.team-work-dir，默认 {数据目录}/teams
  └─ {groupUuid}/
       ├─ shared/                       ← 共享区：各环节交付的产物，后端负责中转写入
       ├─ sandbox/requirement_collector/
       ├─ sandbox/requirement_analyst/
       ├─ sandbox/coder/
       └─ ...                           ← 一个角色一个沙箱，互不可见
```

- 每个角色 agent 的 `chat_session.workspace_id` 指向**自己的沙箱**，
  因此现有全部文件/命令类工具（`read_file`/`write_file`/`run_command`/`git_*` …）**天然受限在沙箱内**，
  无需为群聊改造任何工具。
- agent 之间**不直接共享文件**。要共享的东西必须经后端：agent 在结论里声明产物相对路径，
  后端从该 agent 沙箱读出、复制到 `shared/`、登记到 `team_artifact`。
- 这样做的原因：让 agent A 的沙箱挂到 agent B 的写入范围里，等于取消了沙箱；
  而「后端中转 + 产物登记」既保住了隔离，又让每一份共享文件都可追溯到「谁在哪个任务里产出的」。

### 3.2 消息即上下文

`team_message` 是全局上下文。每次派活，拼给 agent 的输入是：

```
[角色工作要点]（系统提示，见 TeamRoles）
[项目群最近 N 条消息]（按 token 预算从新往旧取，带发言人与角色标识）
[共享区产物清单 + 关键产物正文摘录]
[本次任务指令]（核心 agent 生成）
```

不给 agent 灌全量消息：长项目几万字，全塞进去既贵又会让 agent 分不清哪些是它该干的。
按「最近 N 条 + 产物清单」已经足够它接上上下文。

## 4. 调度算法（核心 agent）

核心 agent 不是一个常驻进程，而是**每次决策做一次模型调用**，输入是群消息 + 阶段状态 + 成员状态，
输出是严格 JSON（由 `TeamCoordinator` 解析，解析失败走兜底）：

```json
{
  "thought": "内部判断（只落库不展示给用户）",
  "speak": "要发到群里的播报（给用户看的自然语言；可为空表示不播报）",
  "action": "assign | ask_user | finish",
  "role": "coder",
  "instruction": "派给该角色的任务指令（具体、可执行、含边界）",
  "expectArtifacts": ["相对沙箱的产物路径"],
  "stage": "code"
}
```

- `assign`：派活给 `role`，等它跑完再决策一次（同一轮用户消息内最多推进 `max-steps` 个环节，默认 3）。
- `ask_user`：需要用户拍板（信息不足 / 方案取舍 / 验收确认），本轮到此为止，等用户回复。
- `finish`：本轮结束（可能是整个项目验收通过，也可能是暂时没有下一步）。

**防跑飞的三道闸**：单轮环节上限、单任务超时、任务失败后同一角色不自动重试第二次
（连续失败两次改为 `ask_user`，把问题摊给用户，而不是换个法子重试）。

## 5. 对原需求的设计改进（要点）

1. **按环节串行、失败即暂停**：不要让 9 个 agent 一起并行刷消息。
   并行只在「同一环节内多个 agent 互不依赖」时才有价值，而本流程本质是串行的流水线；
   盲目并行会产出一堆互相矛盾的结论，用户也没法确认。
2. **核心 agent 必须输出结构化决策，而非自由文本**：调度靠 JSON 字段（action/role/instruction），
   不然「它到底派给谁了」只能靠正则猜。同时保留 `speak` 字段让它能自然地跟用户说话。
3. **产物必须登记，不能只在 agent 的沙箱里躺着**：用户看不见沙箱路径，
   且沙箱随会话生命周期可能被清理。所以每份交付都复制进 `shared/` 并落 `team_artifact`。
4. **沙箱隔离靠既有机制，不新建一套权限**：复用 `chat_session.workspace_id` + 现有工具，
   不引入第二套「agent 权限系统」，减少面。
5. **阶段可回退，不做硬状态机**：真实项目一定会反复改需求。
   用「软顺序 + 记录当前 stage 用于展示」就够了，硬状态机会让用户想回退时被卡住。
6. **给用户的确认点要少而关键**：只在「需求清单成型」「方案取舍」「验收结论」三处强制确认，
   其余环节自动推进并在群里有播报即可，否则用户又变成逐节点「下一步」的点击工。
7. **群聊生命周期有终点**：验收通过后可「封存」群（只读），并把全部消息 + 产物 + 任务记录导出，
   满足「导出给用户方便后续查阅」。
8. **不在群聊里塞工具审批**：技术实现细节（是否允许写文件、跑命令）用**角色默认权限**决定，
   不把 Ask 审批弹到群聊页——否则用户会被一堆技术弹窗打断。
   需要收紧时由用户在群设置里改该角色的权限。
9. **模型调用方向安全**：群成员身份（派给谁、用哪个沙箱）由后端按角色表决定，
   **不接受模型输出里的任意路径/会话 id**，避免被群消息里的注入内容引导到别的目录。
10. **只读角色的交付物由后端代写**：需求收集师、设计文档输出师这类角色只有只读权限，
    它们的产物天然只存在于回复正文里。若不管，这些角色永远交不出文件，
    用户在产物面板里只看得到代码落地师的文件——「需求清单、设计文档」这些最该沉淀的东西反而丢了。
    解法不是给它们写权限（写权限还包含 `run_command` 等执行能力，为一个只需思考的角色配执行能力是拿安全换便利），
    而是**由后端把正文落成固定文件名的 markdown**（`requirements.md` / `design.md` / `acceptance-report.md` …）。
    同名覆盖，所以多轮迭代时产物面板里永远是最新版，不会堆一堆 v1/v2。
11. **沙箱里已有真实文件时不代写**：若该角色本轮确实产出了别的文件（比如顺手补了 schema），
    就不再硬塞一份文档，避免产物重复。

## 6. 数据模型

见 `backend/doc/schema.sql` 的 `team_*` 五张表。要点：

- `team_group.current_stage` 只用于展示与推送上下文，不参与强制卡点。
- `team_member.session_id` 为该角色的隐藏会话（不与用户在侧栏列表里混在一起）。
- `team_message.meta` 存 JSON（如产物清单、任务 id、错误原因）。
- `team_task.status`：`pending / running / done / failed / cancelled`。
- `team_artifact.path` 为 agent 沙箱内相对路径，`shared_path` 为 `shared/` 内相对路径。

## 7. 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v1/teams` | 新建项目群（建目录、建成员沙箱、建隐藏会话） |
| GET | `/api/v1/teams` | 群列表 |
| GET | `/api/v1/teams/{id}` | 群详情（含成员、阶段、状态） |
| DELETE | `/api/v1/teams/{id}` | 删除群（连带清理沙箱目录） |
| GET | `/api/v1/teams/{id}/messages` | 群消息列表 |
| POST | `/api/v1/teams/{id}/messages` | 用户发消息（触发调度，返回 SSE 事件流） |
| GET | `/api/v1/teams/{id}/events` | 续播：接入正在进行的调度 |
| POST | `/api/v1/teams/{id}/stop` | 停止当前调度 |
| GET | `/api/v1/teams/{id}/tasks` | 任务列表 |
| GET | `/api/v1/teams/{id}/artifacts` | 产物列表 |
| GET | `/api/v1/teams/{id}/artifacts/content` | 读产物内容（预览） |
| PATCH | `/api/v1/teams/{id}/members/{roleKey}` | 改角色权限 / 模型 |
| POST | `/api/v1/teams/{id}/archive` | 封存群 |
| GET | `/api/v1/teams/{id}/export` | 导出群记录（ZIP） |

SSE 事件：`message`（新群消息）、`member`（成员状态变化）、`task`（任务状态变化）、
`stage`（阶段变化）、`notice`、`done`、`error`、`heartbeat`。

## 8. 前端

- 侧栏新增「新建项目群」；群列表与普通会话并列（不同图标），点击进入 `/team/{uuid}`。
- 群聊页三栏：左侧成员面板（9 角色状态 + 沙箱入口）／中间消息流／右侧任务与产物。
- 移动端：成员与任务收进底部抽屉。
- 消息流里每条 agent 消息标角色头像与名称，产物卡片可点开预览（复用文件预览接口）。

## 9. 落地计划

1. schema + 实体/Mapper
2. `TeamRoles`（角色定义与工作要点）、`TeamWorkspaceService`（目录与沙箱）
3. `TeamGroupService` / `TeamMessageService`（群与消息）
4. `ChatStreamService.runHeadless`（无头运行，供 agent 复用完整工具循环）
5. `TeamAgentRunner`（拼 prompt、跑 agent、收产物）
6. `TeamCoordinator`（调度循环）+ `TeamEventHub`（SSE 广播）
7. `TeamController`
8. 前端 `TeamChat.vue` + 组件
9. 文档与 README 更新