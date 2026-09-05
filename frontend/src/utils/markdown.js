import { marked } from 'marked'
import hljs from 'highlight.js'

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

// 转义 Markdown 中的原始 HTML，防止 XSS（渲染结果会通过 v-html 注入）
renderer.html = function (rawHtml) {
  if (rawHtml.replace instanceof Function) {
    return rawHtml.replace(/[&<>"']/g, (c) => {
      const entities = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }
      return entities[c]
    })
  }
}

marked.use({
  renderer,
  gfm: true,
  breaks: true,
})

export function renderMarkdown(text) {
  return marked.parse(text || '')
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
