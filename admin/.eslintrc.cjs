/* eslint-env es2021 */
module.exports = {
  root: true,
  extends: ['plugin:vue/vue3-recommended', '@vue/eslint-config-prettier'],
  rules: {
    'vue/multi-word-component-names': 'error',
    // 关闭 vue/no-v-html：本项目唯一用到 v-html 的地方是 AdminIcon，
    // 渲染的是该文件里硬编码的 SVG 路径常量，不来自用户输入或接口数据。
    // 该规则针对「把外部数据当 HTML 渲染」，这里不适用；
    // 而在 Vue 模板注释里写 eslint-disable-next-line 并不生效，
    // 所以只能在配置层面关掉（安全前提已写进 AdminIcon 的注释）。
    'vue/no-v-html': 'off',
  },
}