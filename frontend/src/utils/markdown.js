import { marked } from 'marked'
import hljs from 'highlight.js'
import DOMPurify from 'dompurify'

// 渲染器：自定义代码块（带语言标签 + 复制按钮）
// 注意：marked v14 中 renderer.code 接收的是 Token 对象
const renderer = new marked.Renderer()

renderer.code = function (token) {
  const code = typeof token === 'string' ? token : token.text
  const infostring = typeof token === 'string' ? undefined : token.lang
  const lang = (infostring || '').split(/\s+/)[0] || ''
  const validLang = lang && hljs.getLanguage(lang)
  const html = validLang
    ? hljs.highlight(code, { language: lang, ignoreIllegals: true }).value
    : hljs.highlightAuto(code).value
  const langLabel = validLang ? lang : 'text'
  return (
    `<pre class="code-block" data-lang="${langLabel}">` +
    `<div class="code-head">` +
    `<span class="code-lang">${langLabel}</span>` +
    `<button type="button" class="code-copy" data-copy>复制</button>` +
    `</div>` +
    `<code class="hljs">${html}</code>` +
    `</pre>`
  )
}

// 原文 HTML：显式转义为纯文本展示（模型/文件内容属不可信输入，不做原样注入）
renderer.html = function (token) {
  const raw = typeof token === 'string' ? token : token.raw || token.text || ''
  return raw.replace(/[&<>"']/g, (c) => {
    const entities = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }
    return entities[c]
  })
}

marked.use({
  renderer,
  gfm: true,
  breaks: true,
})

export function renderMarkdown(text) {
  const html = marked.parse(text || '')
  // 第一道防线：DOMPurify 白名单清洗（剥离 script / on* 事件 / javascript: 链接等）。
  // 显式禁止 style 属性，防止 AI 内容注入 position:fixed 遮罩、样式钓鱼等 CSS 干扰
  const clean = DOMPurify.sanitize(html, { FORBID_ATTR: ['style'] })
  // 第二道防线：DOM 级链接协议白名单 + 外链打开方式，防止 DOMPurify 升级后行为变化造成回归
  if (typeof document === 'undefined') return clean
  const host = document.createElement('div')
  host.innerHTML = clean
  host.querySelectorAll('a[href]').forEach((a) => {
    const href = (a.getAttribute('href') || '').trim()
    // //host 协议相对链接属于外部跳转，须与 http(s)/mailto 同等对待（新标签 + noopener），
    // 不能落进 relative 分支在当前标签打开后跳到外部站
    const protocolRelative = href.startsWith('//')
    const external = protocolRelative || /^(https?:|mailto:)/i.test(href)
    const relative = !external && (/^[#./]/.test(href) || href.startsWith('/'))
    if (!external && !relative) {
      // 协议不明（javascript: / data: / vbscript: 等）的链接退化为纯文本，禁止点击
      a.removeAttribute('href')
    } else if (external) {
      a.setAttribute('target', '_blank')
      a.setAttribute('rel', 'noopener noreferrer')
    }
  })
  host.querySelectorAll('img[src]').forEach((img) => {
    const src = (img.getAttribute('src') || '').trim()
    if (!/^(https?:|data:image\/)/i.test(src)) {
      img.removeAttribute('src')
    } else {
      // 外链图片可能用于追踪：不让请求携带来源信息
      img.setAttribute('referrerpolicy', 'no-referrer')
    }
  })
  // 宽表格（列多/单元格长）在窄屏会被压到不可读：套一层横向滚动容器，
  // 让表格保持自身宽度、由容器滚动，而不是撑破整条消息或裁掉右侧列
  host.querySelectorAll('table').forEach((table) => {
    if (table.parentElement?.classList.contains('md-table-scroll')) return
    const wrap = document.createElement('div')
    wrap.className = 'md-table-scroll'
    table.replaceWith(wrap)
    wrap.appendChild(table)
  })
  return host.innerHTML
}

export async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    const ta = document.createElement('textarea')
    ta.value = text
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  }
}
