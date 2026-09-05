// Monaco Editor 集成：配置 Worker（Vite 以 ?worker 打包）并导出编辑器实例
// 参考 monaco-editor-vue-demo（Vue CLI）的集成要点，适配当前 Vite 工程：
// - 必须在创建编辑器前完成 MonacoEnvironment 配置，Worker 按语言标签分派；
// - 编辑器实例统一从这里导出，保证全工程单例；
// - 预注册与全局主题（深色/浅色）对齐的暗/亮两套编辑器主题。
import editorWorker from 'monaco-editor/esm/vs/editor/editor.worker?worker'
import jsonWorker from 'monaco-editor/esm/vs/language/json/json.worker?worker'
import cssWorker from 'monaco-editor/esm/vs/language/css/css.worker?worker'
import htmlWorker from 'monaco-editor/esm/vs/language/html/html.worker?worker'
import tsWorker from 'monaco-editor/esm/vs/language/typescript/ts.worker?worker'
import * as monaco from 'monaco-editor'

self.MonacoEnvironment = {
  getWorker(_moduleId, label) {
    if (label === 'json') return new jsonWorker()
    if (label === 'css' || label === 'scss' || label === 'less') return new cssWorker()
    if (label === 'html' || label === 'handlebars' || label === 'razor') return new htmlWorker()
    if (label === 'typescript' || label === 'javascript') return new tsWorker()
    return new editorWorker()
  },
}

// 与全局 CSS 变量（--dsw-*）同源的编辑器配色，保证暗/亮主题下观感统一
const THEMES = {
  dark: {
    base: 'vs-dark',
    colors: {
      'editor.background': '#14161a',
      'editor.lineHighlightBackground': '#ffffff0a',
      'editorLineNumber.foreground': '#6b727c',
      'editorLineNumber.activeForeground': '#e8eaed',
      'editorIndentGuide.background1': '#ffffff10',
      'minimap.background': '#101216',
      'editorWidget.background': '#1a1d22',
      'editorWidget.border': '#00000000',
      'input.background': '#16181c',
      'input.border': '#ffffff1f',
      focusBorder: '#4d6bfeaa',
      'scrollbarSlider.background': '#ffffff2e',
      'scrollbarSlider.hoverBackground': '#ffffff4d',
      'scrollbarSlider.activeBackground': '#ffffff59',
    },
  },
  light: {
    base: 'vs',
    colors: {
      'editor.background': '#ffffff',
      'editor.lineHighlightBackground': '#0000000a',
      'editorLineNumber.foreground': '#8a919c',
      'editorLineNumber.activeForeground': '#1a1d21',
      'editorIndentGuide.background1': '#00000014',
      'minimap.background': '#f7f8fa',
      'editorWidget.background': '#f2f3f5',
      'editorWidget.border': '#00000000',
      'input.background': '#ffffff',
      'input.border': '#0000001f',
      focusBorder: '#4d6bfeaa',
      'scrollbarSlider.background': '#00000029',
      'scrollbarSlider.hoverBackground': '#00000045',
      'scrollbarSlider.activeBackground': '#00000059',
    },
  },
}

export function registerMonacoThemes() {
  for (const [key, cfg] of Object.entries(THEMES)) {
    monaco.editor.defineTheme(`dsw-${key}`, {
      base: cfg.base,
      inherit: true,
      rules: [],
      colors: cfg.colors,
    })
  }
}

/** 返回当前全局主题对应的编辑器主题 id（dark/light）。 */
export function editorThemeFor(appTheme) {
  return appTheme === 'light' ? 'dsw-light' : 'dsw-dark'
}

registerMonacoThemes()

export { monaco }
