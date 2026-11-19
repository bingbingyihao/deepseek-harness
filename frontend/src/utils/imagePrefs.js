// 图片渲染偏好：是否允许加载「外链图片」。
//
// 为什么需要这个开关：模型回复里的 markdown 图片（`![](https://…)`）会由浏览器
// 真的发出请求，于是对方的服务器就拿到了你的 IP、访问时间，以及「你正在看这段回复」这件事。
// 图片本身还可能是一段带参数的追踪地址（每人不同），足以把「谁打开了什么」关联起来。
// 项目已经给 img 加了 referrerpolicy=no-referrer（不泄露来源页），但只要请求发出去，
// 暴露就已经发生了。对在意隐私的用户，唯一有效的办法是根本不发请求。
//
// 默认值取「允许」：绝大多数用户希望图片能正常显示，改成默认拦截会让功能看起来变差。
// 在意的人可以在设置里关掉，关掉之后外链图片退化成可点击的链接（内容仍可主动查看）。
//
// 本地data: 图片不受影响：它们内嵌在页面里，不产生任何网络请求。

const STORAGE_KEY = 'dsw-allow-remote-images'

/** 当前是否允许外链图片（默认允许）。 */
export function allowRemoteImages() {
  try {
    // 只有明确存了 '0' 才算关闭；没存过/存储不可用都按默认允许
    return localStorage.getItem(STORAGE_KEY) !== '0'
  } catch {
    return true
  }
}

/** 设置是否允许外链图片，并广播变更（已在页面上的消息需要重新渲染才生效）。 */
export function setAllowRemoteImages(allow) {
  try {
    localStorage.setItem(STORAGE_KEY, allow ? '1' : '0')
  } catch {
    /* 存储不可用时仅当前会话生效 */
  }
  // 用自定义事件通知所有正在显示的消息：它们各自持有渲染结果，
  // 只有重算才会应用新设置。监听方见 utils/markdown.js 的订阅逻辑。
  window.dispatchEvent(new CustomEvent('dsw:remote-images-changed', { detail: { allow } }))
}

/** 订阅该偏好的变更（返回取消订阅函数）。 */
export function onRemoteImagesChanged(handler) {
  const listener = (e) => handler(!!e?.detail?.allow)
  window.addEventListener('dsw:remote-images-changed', listener)
  return () => window.removeEventListener('dsw:remote-images-changed', listener)
}
