// 设备与断点判断：基于 matchMedia 的响应式查询，供移动端适配使用。
//
// 与样式中的断点必须保持一致（见 styles/theme.css 的媒体查询）：
//   · MOBILE_QUERY  768px：抽屉式移动布局
//   · COMPACT_QUERY 1024px：窄屏间距微调
// 只在真机上「按宽度」判断而不是嗅探 UA：桌面端把窗口拖窄同样受益，也不怕平板横竖屏切换。
import { ref, onBeforeUnmount } from 'vue'

export const MOBILE_QUERY = '(max-width: 768px)'
export const COMPACT_QUERY = '(max-width: 1024px)'

/**
 * 响应式媒体查询：返回随查询命中与否实时变化的 ref。
 *
 * <p>组件卸载时自动移除监听，避免同一组件反复挂载造成监听泄漏；
 * 兼容旧版 Safari（只实现了 addListener / removeListener 的写法）。
 */
export function useMediaQuery(query) {
  const matches = ref(false)
  let mql = null
  let onChange = null

  if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
    mql = window.matchMedia(query)
    matches.value = mql.matches
    onChange = (e) => {
      matches.value = e.matches
    }
    if (typeof mql.addEventListener === 'function') mql.addEventListener('change', onChange)
    else if (typeof mql.addListener === 'function') mql.addListener(onChange)
  }

  onBeforeUnmount(() => {
    if (!mql || !onChange) return
    if (typeof mql.removeEventListener === 'function') mql.removeEventListener('change', onChange)
    else if (typeof mql.removeListener === 'function') mql.removeListener(onChange)
  })

  return matches
}

/** 是否为移动端窄屏（≤768px）：决定是否启用抽屉式布局。 */
export function useIsMobile() {
  return useMediaQuery(MOBILE_QUERY)
}

/** 是否为窄屏（≤1024px，含平板）：仅用于间距与排版微调。 */
export function useIsCompact() {
  return useMediaQuery(COMPACT_QUERY)
}
