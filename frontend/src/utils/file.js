// 文件相关工具：图片扩展名识别（文件编辑器里这类文件“只能预览、不能编辑”）
// 与后端 FileService.IMAGE_EXTS 保持一致；svg 属文本源码，仍按代码编辑处理

export const IMAGE_EXTS = ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico', 'avif']

const IMAGE_SET = new Set(IMAGE_EXTS)

/** 取文件名的小写扩展名（不含点；无扩展名返回空串）。 */
export function extOf(name) {
  const base =
    String(name || '')
      .split(/[\\/]/)
      .pop() || ''
  const i = base.lastIndexOf('.')
  return i < 0 ? '' : base.slice(i + 1).toLowerCase()
}

/** 按扩展名判断文件是否为“图片预览”类文件。 */
export function isImagePath(path) {
  return IMAGE_SET.has(extOf(path))
}
