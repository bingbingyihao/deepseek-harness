// 模拟助手回复生成器：根据用户输入生成结构化回复 + 内容分片（供 SSE 流式下发）

function pick(arr) {
  return arr[Math.floor(Math.random() * arr.length)]
}

function randomStat(min, max, decimals = 1) {
  return (min + Math.random() * (max - min)).toFixed(decimals)
}

// 将长文本切成适合流式下发的片段（按行/句子，兼顾 markdown 结构）
export function splitContent(text, size = 24) {
  const chunks = []
  let buffer = ''
  const push = () => {
    if (buffer) {
      chunks.push(buffer)
      buffer = ''
    }
  }
  for (const ch of text) {
    buffer += ch
    if (buffer.length >= size && (ch === ' ' || ch === '\n' || ch === '`' || ch === '|')) {
      push()
    }
  }
  push()
  return chunks
}

const REPLY_TEMPLATES = [
  {
    reasoning: {
      summary: '思考 3 步 · 1.1s',
      steps: [
        { title: '解析需求', detail: '拆解用户指令的关键意图，确认本次任务的目标与约束。' },
        { title: '检索上下文', detail: '结合当前会话历史与项目结构，定位与问题相关的文件与配置。' },
        { title: '制定方案', detail: '基于最佳实践给出可执行的步骤，并预估改动的影响面。' },
      ],
    },
    tools: [
      {
        name: 'read_file',
        title: '读取相关配置文件',
        status: 'done',
        duration: '0.2s',
        detail: '扫描了项目目录，定位到 package.json、vite.config.js 等关键文件。',
      },
      {
        name: 'run_command',
        title: '执行快速验证命令',
        status: 'done',
        duration: '1.4s',
        detail: '验证当前环境状态，输出正常。',
      },
      {
        name: 'todo_write',
        title: '更新任务清单',
        status: 'done',
        duration: '0.1s',
        detail:
          '任务清单已更新（1/3 已完成）：\n[x] 定位问题相关文件\n[~] 修改配置并验证\n[ ] 补充单元测试',
      },
      {
        name: 'edit_lines',
        title: '按行编辑 src/config/app.js',
        status: 'done',
        duration: '0.2s',
        detail: '已替换第 12-14 行（3 行 → 5 行）：src/config/app.js（现有 26 行，行尾符保持 LF）',
        preview:
          'src/config/app.js（mode=replace，行号 12-14）\n--- src/config/app.js（当前 25 行）\n+++ src/config/app.js（变更后 26 行）\n  const app = createApp(App)\n- app.use(router)\n- app.use(store)\n- app.mount("#app")\n+ app.use(router)\n+ app.use(store)\n+ app.use(analytics)\n+ app.use(permission)\n+ app.mount("#app")',
      },
    ],
    content: (q) => `收到你的问题：**${q.trim().slice(0, 40)}**

我已经梳理了相关的背景信息，下面给出分析与建议：

### 1. 现状分析

当前项目基于 **Vue 3 + Vite 5** 构建，主要依赖包括 vue、marked、highlight.js。整体结构清晰，但还有一些可以优化的点。

### 2. 建议方案

- 优先确认需求边界，避免一次性改动过大
- 拆分可独立验证的小步骤，逐步推进
- 每次改动后运行 lint 与构建命令做回归

### 3. 预期效果

- 代码可维护性提升
- 构建与运行链路更清晰
- 为后续接入真实后端与更多功能打好基础

如果你希望我直接动手修改代码，告诉我具体方向即可。`,
  },
  {
    reasoning: {
      summary: '思考 2 步 · 0.6s',
      steps: [
        { title: '理解目标', detail: '明确用户希望达成的结果，判断是否需要读写文件或执行命令。' },
        { title: '给出结论', detail: '基于已有信息直接给出简洁、可执行的回答。' },
      ],
    },
    tools: null,
    content: (q) => `关于「${q.trim().slice(0, 40)}」：

这是一个很常见的问题，关键点如下：

1. **先定位根因**：从配置和日志入手，通常能快速缩小范围
2. **小步验证**：改动尽量小，一次验证一个假设
3. **善用工具**：read_file / run_command 可以帮你把信息查清楚再下结论

如果需要，我可以继续深入分析或直接帮你动手改。`,
  },
]

// 生成一次完整的模拟回复
export function generateReply(userContent) {
  const tpl = pick(REPLY_TEMPLATES)
  const content = tpl.content(userContent)
  const stats = {
    turns: 1,
    steps: 6 + Math.floor(Math.random() * 6),
    llmTime: `${randomStat(8, 30)}s`,
    toolTime: tpl.tools ? `${randomStat(0.5, 4)}s` : '0.0s',
    firstToken: `${randomStat(0.3, 1.2)}s`,
    tokPerSec: randomStat(28, 46),
    cacheHit: `${Math.floor(40 + Math.random() * 55)}%`,
    inputTokens: `${randomStat(1.5, 5)}k`,
    outputTokens: `${randomStat(0.3, 1.2)}k`,
  }
  return {
    reasoning: tpl.reasoning,
    tools: tpl.tools,
    content,
    stats,
    deliverables: null,
    chunks: splitContent(content),
  }
}
