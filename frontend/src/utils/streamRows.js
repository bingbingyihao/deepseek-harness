// 流式过程行的归组：把 SSE 增量按「模型轮次」聚成可渲染的行。
//
// 为什么单独成模块：App.vue 有三处要改这些行（新增思考行、追加正文、合并工具卡），
// 而它们共同遵守一组不变量——
//   1. 一行 = 一次模型调用的产出（思考 → 正文 → 工具卡）；
//   2. 行一旦收束（closed）就不再写入，后续增量必须开新行；
//   3. 「补充说明行」只承载用户那句补充，不承载任何模型产出；
//   4. 每行有稳定 key，插入/删除行时不能让别的行串位。
// 这四条散在三个函数里时很容易被后续改动破坏（补充说明重叠正是这样来的），
// 收到一处之后，谁想加一种行类型只需在这里改。

/** 行内是否为空（刚开轮次时的占位行）。 */
export function isEmptyRow(row) {
  if (!row) return true
  return (
    !row.supplement &&
    !(row.think && row.think.length) &&
    !row.text &&
    !(row.tools && row.tools.length)
  )
}

/** 该行是否为「补充说明」行（只承载用户那句补充）。 */
export function isSupplementRow(row) {
  return !!(row && row.supplement)
}

/**
 * 过程行工厂。
 *
 * @param {() => string} nextKey 生成稳定 key（由调用方持有计数器，保证全局唯一）
 * @param {{ supplement?: { content: string, time: string } }} [init]
 */
export function createRow(nextKey, init = {}) {
  const row = { key: nextKey(), closed: false, think: [], text: '', tools: [] }
  if (init.supplement) {
    row.closed = true
    row.supplement = init.supplement
  }
  return row
}

/**
 * 取「可以继续写入」的当前行；需要时开新行。
 *
 * <p>何时必须开新行：
 * <ul>
 *   <li>还没有任何行；</li>
 *   <li>末行已收束（上一轮已经结束）；</li>
 *   <li>末行是补充说明行——这一条是关键：若复用补充行，模型正文会被写进
 *       那句补充的气泡里，界面上就变成「气泡与正文叠在一起」。</li>
 * </ul>
 *
 * @param {Array} rows 行数组（会被原地修改）
 * @param {() => string} nextKey
 * @returns 可写入的行
 */
export function ensureOpenRow(rows, nextKey) {
  let row = rows[rows.length - 1]
  if (!row || row.closed || isSupplementRow(row)) {
    row = createRow(nextKey)
    rows.push(row)
  }
  // 兼容：早期创建的行可能没有 key，就地补一个，保证渲染时永远有稳定 key
  if (!row.key) row.key = nextKey()
  return row
}

/**
 * 收束末行（下一批增量会落到新行里）。
 *
 * @param {Array} rows
 */
export function closeLastRow(rows) {
  const last = rows[rows.length - 1]
  if (last) last.closed = true
}

/**
 * 把一条思考行追加到当前轮。
 *
 * @returns {boolean} 是否真的写入了（空行返回 false，避免产生空占位）
 */
export function appendThink(rows, nextKey, line) {
  if (!line) return false
  ensureOpenRow(rows, nextKey).think.push(line)
  return true
}

/** 把一段正文增量追加到当前轮。 */
export function appendText(rows, nextKey, text) {
  if (!text) return false
  const row = ensureOpenRow(rows, nextKey)
  row.text += text
  return true
}

/**
 * 把一条工具卡事件合并到当前轮。
 *
 * <p>同一个工具会先收到 running、再收到 done，两次事件携带同一个 id：
 * 必须按 id 合并成一张卡，否则界面上会先出现一张「运行中」再出现一张「已完成」。
 */
export function appendTool(rows, nextKey, tool) {
  if (!tool || tool.id == null) return false
  const row = ensureOpenRow(rows, nextKey)
  const i = row.tools.findIndex((t) => String(t.id) === String(tool.id))
  if (i >= 0) row.tools.splice(i, 1, { ...row.tools[i], ...tool })
  else row.tools.push(tool)
  return true
}

/**
 * 插入一条「补充说明」行。
 *
 * <p>先丢掉末尾的空占位行（否则补充上方会留一段空白），再收束当前行，
 * 最后插入补充行。这样后续增量自然落到新行里，补充就排在了它该在的位置。
 *
 * <p>不在这里处理「找不到直播中的消息」的情况：那是调用方的事
 * （要么与后端对齐，要么退化成独立消息），塞进来会让本模块依赖会话状态。
 *
 * @param {Array} rows
 * @param {() => string} nextKey
 * @param {{ content: string, time: string }} supplement
 */
export function insertSupplementRow(rows, nextKey, supplement) {
  while (rows.length && isEmptyRow(rows[rows.length - 1])) {
    rows.pop()
  }
  closeLastRow(rows)
  rows.push(createRow(nextKey, { supplement }))
}
