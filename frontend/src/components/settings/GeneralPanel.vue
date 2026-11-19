<script setup>
// 设置页「通用」面板：本机显示与隐私偏好。
//
// 独立成组件的原因：这些偏好完全存在浏览器本地（localStorage），不经过后端、不随会话变化，
// 与 SettingsDialog 里其它七个「配置服务端」的面板在数据流上毫无关系。
// 混在同一个 3000 行的文件里，每次改一个开关都要在几千行里翻找对应状态与样式。
//
// 状态只在本组件内维护：父组件不需要知道「是否允许外链图片」——
// 真正消费这个设置的是 markdown 渲染层（见 utils/imagePrefs.js 的事件广播），
// 而它读取的是 localStorage，与本组件的 ref 是同一份真相的两个视图。
import { ref } from 'vue'
import { allowRemoteImages, setAllowRemoteImages } from '../../utils/imagePrefs.js'

const remoteImagesOn = ref(allowRemoteImages())

/**
 * 切换外链图片加载。
 *
 * <p>先更新本地 ref 再落盘：开关要立刻响应点击（不等任何异步），
 * 而 setAllowRemoteImages 会同步广播事件，已渲染的消息随即重算。
 */
function onToggleRemoteImages(v) {
  remoteImagesOn.value = !!v
  setAllowRemoteImages(!!v)
}
</script>

<template>
  <div class="set-panel">
    <div class="panel-head">
      <h3>显示与隐私</h3>
    </div>
    <p class="panel-tip">这些偏好只保存在本机浏览器里，不影响服务端配置，也不随会话变化。</p>

    <div class="toggle-row">
      <div class="toggle-main">
        <span class="toggle-title">加载模型回复中的外链图片</span>
        <span class="toggle-desc">
          关闭后，回复里的外链图片（<code>![](https://…)</code>）不会自动加载，
          而是显示成可点击的链接。这样图片所在服务器就不会收到你的请求，
          也就无法通过图片地址追踪「谁在什么时候看了这段内容」。
          内嵌图片与会话里的附件预览不受影响。
        </span>
      </div>
      <button
        class="toggle-switch"
        :class="{ on: remoteImagesOn }"
        role="switch"
        :aria-checked="remoteImagesOn"
        :title="remoteImagesOn ? '当前：允许加载' : '当前：已拦截'"
        @click="onToggleRemoteImages(!remoteImagesOn)"
      >
        <span class="toggle-knob"></span>
      </button>
    </div>
  </div>
</template>

<style scoped>
/* ===== 开关行 ===== */
.toggle-row {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  padding: 12px 14px;
  margin-top: 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
}

.toggle-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.toggle-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.toggle-desc {
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--dsw-text-2);
}

/* 开关本体：滑块用真实子元素，靠 transform 移动（不触发重排） */
.toggle-switch {
  position: relative;
  width: 42px;
  height: 24px;
  flex-shrink: 0;
  margin-top: 2px;
  border-radius: 999px;
  border: 1px solid var(--dsw-border-strong);
  background: var(--dsw-bg-input);
  transition:
    background 0.16s,
    border-color 0.16s;
}

.toggle-switch.on {
  background: var(--dsw-accent);
  border-color: var(--dsw-accent);
}

.toggle-knob {
  position: absolute;
  top: 2px;
  left: 2px;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: #fff;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.25);
  transition: transform 0.16s ease;
}

.toggle-switch.on .toggle-knob {
  transform: translateX(18px);
}
</style>
