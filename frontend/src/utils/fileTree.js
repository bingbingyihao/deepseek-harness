// 变更文件清单 → 目录树 的转换（纯函数，无副作用，便于单测与复用）。
//
// 为什么不在模板里递归现算：树结构需要在「切换快照 / 切换对比基线」时重建，
// 也要支持「全部折叠」「只展开有改动的目录」这类操作，抽成纯函数后这些都好实现。

/**
 * 把扁平的变更文件列表构建成目录树。
 *
 * @param files 每项至少包含 { path, status, additions, deletions }（其余字段原样带到节点上）
 * @param options.collapseSingleChild 是否把「只有一个子目录」的链条合并成一行（如 a/b/c）
 * @returns { tree, fileCount, dirCount }
 *   树节点形如：
 *     { name, path, dir: true, children: [...], fileCount, additions, deletions }
 *     { name, path, dir: false, file, status, additions, deletions }
 *   children 已按「目录在前、再按名称」排序，保证每次渲染顺序稳定。
 */
export function buildFileTree(files, { collapseSingleChild = true } = {}) {
  const list = Array.isArray(files) ? files : []
  // 用普通对象做索引，最后再转成数组：几十万文件时也比反复 find 快得多
  const root = { name: '', path: '', dir: true, children: new Map() }

  for (const file of list) {
    const path = String(file?.path || '')
    if (!path) continue
    // 兼容 Windows 风格的路径（后端统一输出 /，这里只是防御）
    const segments = path.replace(/\\/g, '/').split('/').filter(Boolean)
    if (!segments.length) continue

    let node = root
    for (let i = 0; i < segments.length; i++) {
      const isLeaf = i === segments.length - 1
      const name = segments[i]
      const childPath = segments.slice(0, i + 1).join('/')

      if (isLeaf) {
        // 文件始终是叶子；同名目录与文件不会冲突（路径唯一）
        node.children.set(name, {
          name,
          path: childPath,
          dir: false,
          file,
          status: file.status || 'M',
          additions: Number(file.additions) || 0,
          deletions: Number(file.deletions) || 0,
        })
      } else {
        let child = node.children.get(name)
        if (!child) {
          child = { name, path: childPath, dir: true, children: new Map() }
          node.children.set(name, child)
        }
        node = child
      }
    }
  }

  // 自底向上汇总：每个目录记录其下文件数与增删行数，用于在折叠时也能看到规模
  const finalize = (node) => {
    if (!node.dir) {
      return { fileCount: 1, additions: node.additions, deletions: node.deletions }
    }
    let fileCount = 0
    let additions = 0
    let deletions = 0
    for (const child of node.children.values()) {
      const sum = finalize(child)
      fileCount += sum.fileCount
      additions += sum.additions
      deletions += sum.deletions
    }
    node.fileCount = fileCount
    node.additions = additions
    node.deletions = deletions
    // 目录在前、文件在后；同类按名称排序（数字前缀也按人类习惯排）
    node.children = Array.from(node.children.values()).sort(compareNodes)
    return { fileCount, additions, deletions }
  }

  const { fileCount, additions, deletions } = finalize(root)
  let tree = root.children

  if (collapseSingleChild) {
    tree = tree.map(collapse)
  }

  // 统计目录数（用于「共 N 个目录 / M 个文件」这类提示）
  let dirCount = 0
  const countDirs = (nodes) => {
    for (const n of nodes) {
      if (n.dir) {
        dirCount += 1
        countDirs(n.children)
      }
    }
  }
  countDirs(tree)

  return { tree, fileCount, dirCount, additions, deletions }
}

/** 目录优先，其次按名称（自然序，让 v2 排在 v10 前面）。 */
function compareNodes(a, b) {
  if (a.dir !== b.dir) return a.dir ? -1 : 1
  return a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: 'base' })
}

/**
 * 折叠「只有一个子目录、且自身没有文件」的链条：把 a → b → c 合成一个节点。
 *
 * <p>为什么需要：Java 项目里 `src/main/java/com/company/...` 这种深链条在树里会
 * 白白占掉 5 行，而它们完全没有分支信息。合并成 `src/main/java/com/company` 一行后，
 * 真正有内容的层级才出现在视野里——这也是 VS Code / IntelliJ 折叠空目录的做法。
 */
function collapse(node) {
  if (!node.dir) return node
  node.children = node.children.map(collapse)

  // 只在下级唯一且仍是目录时继续合并
  while (node.children.length === 1 && node.children[0].dir) {
    const only = node.children[0]
    node = {
      ...only,
      // 名称用「父/子」拼起来，路径以最深一级为准（点击整行时定位到该目录）
      name: `${node.name}/${only.name}`,
      path: only.path,
      children: only.children,
    }
  }
  return node
}

/**
 * 收集「默认应该展开的目录路径」。
 *
 * <p>默认展开策略：改动文件数 ≤ threshold 的全部展开，超过则只展开根下第一层——
 * 一轮对话改了 2000 个文件时全展开会把列表撑成几千行，反而找不到东西。
 * 用户仍可手动逐个展开/折叠，也可以用「全部展开」按钮。
 */
export function defaultExpandedPaths(tree, { threshold = 30 } = {}) {
  const out = new Set()
  const walk = (nodes) => {
    for (const n of nodes) {
      if (!n.dir) continue
      // 只展开「规模不大」的目录：文件多的目录默认折叠，避免一屏铺出几百行
      if (n.fileCount <= threshold) out.add(n.path)
      walk(n.children)
    }
  }
  walk(tree)
  return out
}

/** 全部目录路径（供「全部展开」使用）。 */
export function allDirPaths(tree) {
  const out = []
  const walk = (nodes) => {
    for (const n of nodes) {
      if (!n.dir) continue
      out.push(n.path)
      walk(n.children)
    }
  }
  walk(tree)
  return out
}

/**
 * 在树中查找某个文件路径的祖先目录（用于「定位到某文件」时自动展开沿途目录）。
 *
 * <p>实现要点：节点的 {@code path} 始终是该目录的完整相对路径（折叠节点也一样，
 * 取的是最深一级），因此只要判断「目标路径是否以 目录路径 + / 开头」即可，
 * 不需要去拆解折叠后 name 里的多级片段——那样极易在折叠层数上算错。
 *
 * @returns 祖先目录路径数组（由外到内，不含文件本身）
 */
export function ancestorDirsOf(tree, filePath) {
  const target = String(filePath || '').replace(/\\/g, '/')
  const out = []
  const walk = (nodes) => {
    for (const n of nodes) {
      if (!n.dir) continue
      const dirPath = String(n.path || '')
      if (!dirPath || !target.startsWith(`${dirPath}/`)) continue
      out.push(dirPath)
      walk(n.children)
      return true
    }
    return false
  }
  walk(tree)
  return out
}
