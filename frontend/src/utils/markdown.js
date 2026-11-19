import { marked } from 'marked'
import hljs from 'highlight.js'
import DOMPurify from 'dompurify'
import markedKatex from 'marked-katex-extension'
import { allowRemoteImages } from './imagePrefs.js'
import 'katex/dist/katex.min.css'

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

/**
 * LaTeX 公式支持（`$…$` 行内 / `$$…$$` 块级）。
 *
 * 三个选项各自的必要性：
 * - throwOnError: false —— 流式输出过程中必然出现「半个公式」，此刻解析失败若抛错会让整条消息
 *   渲染中断；关掉后 KaTeX 把该公式以红色原文降级展示，其余内容照常显示。
 * - strict: false —— 宽松模式，容忍 Unicode 字符等模型常见写法，否则一条含中文的公式会刷满警告。
 * - nonStandard: true —— 标准规则要求 `$` 前后有空格，但模型普遍写成「设$x=1$时」这种紧贴
 *   中文的形式；不开这个选项，大量公式会原样露出美元符号而不被渲染。
 *
 * 必须在 marked.use(renderer…) 之后注册：KaTeX 是独立的 tokenizer 扩展，与自定义
 * code/html 渲染器互不冲突；代码块内的 `$` 不会被误判为公式（block 规则在 code 之后匹配）。
 */
marked.use(
  markedKatex({
    throwOnError: false,
    strict: false,
    nonStandard: true,
    // 同时输出 HTML 与 MathML：后者供读屏软件朗读，且便于复制为公式文本
    output: 'htmlAndMathml',
  })
)

export function renderMarkdown(text) {
  const html = marked.parse(text || '')
  // 第一道防线：DOMPurify 白名单清洗（剥离 script / on* 事件 / javascript: 链接等）。
  // 显式禁止 style 属性，防止 AI 内容注入 position:fixed 遮罩、样式钓鱼等 CSS 干扰。
  //
  // 公式相关的放行项（缺一不可，否则公式会排版残缺或丢失语义）：
  // - USE_PROFILES 的 mathMl：KaTeX 的 output 为 htmlAndMathml 时会输出 <math>/<mrow>/<mi> 等
  //   MathML 标签，DOMPurify 默认白名单里没有这一类，会把整棵 MathML 子树删干净；
  // - ADD_TAGS annotation/semantics：MathML 里承载「公式原始 TeX 源码」的节点，供读屏软件朗读、
  //   复制公式时还原为 LaTeX。DOMPurify 的 mathMl profile 不含它们，需显式放行
  //   （已实测：annotation 内只保留转义后的文本，脚本/事件属性一并不留）；
  // - ADD_ATTR mathvariant：KaTeX 在 <mi>/<mn> 上用该属性标记数学字母变体（如斜体变量）；
  //   encoding 则是 annotation 声明内容类型的属性。
  // 安全性不变：KaTeX 输出纯结构标签、不含脚本，annotation 内的尖括号会被转义成文本；
  // style 属性仍然被禁止（KaTeX 不用内联样式，公式排版全部依赖 katex.min.css 里的类）。
  const clean = DOMPurify.sanitize(html, {
    FORBID_ATTR: ['style'],
    ADD_ATTR: ['mathvariant', 'encoding'],
    ADD_TAGS: ['annotation', 'semantics'],
    USE_PROFILES: { html: true, mathMl: true },
  })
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
  const remoteAllowed = allowRemoteImages()
  host.querySelectorAll('img[src]').forEach((img) => {
    const src = (img.getAttribute('src') || '').trim()
    // data:image 是内嵌资源，不产生任何网络请求，任何设置下都放行
    const inline = /^data:image\//i.test(src)
    const remote = /^https?:/i.test(src)
    if (!inline && !remote) {
      // 协议不明或相对路径：保留原行为（移除 src，不加载）
      img.removeAttribute('src')
      return
    }
    if (remote && !remoteAllowed) {
      // 用户关闭了外链图片：替换成一个可点击的链接，内容仍可主动查看。
      // 这比留一个「裂图」好——用户至少知道这里原本有张图、也知道它指向哪里。
      const link = document.createElement('a')
      const alt = (img.getAttribute('alt') || '图片').trim() || '图片'
      link.href = src
      link.target = '_blank'
      link.rel = 'noopener noreferrer'
      link.className = 'md-img-blocked'
      link.textContent = `[外链图片已拦截] ${alt}`
      link.title = '你已在设置中关闭外链图片加载，点击可手动打开'
      img.replaceWith(link)
      return
    }
    // 外链图片可能用于追踪：不让请求携带来源信息
    img.setAttribute('referrerpolicy', 'no-referrer')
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
