<script setup>
// ============================================================
// 右侧「提问导航」：把每条用户提问压缩成一个小圆点
// ------------------------------------------------------------
// 目的：长会话往回翻很痛苦——用一列小点做「提问地图」，
//   · 默认只显示小点（不占正文宽度、不打扰阅读）；
//   · 鼠标移上去浮出详情卡（序号 / 提问摘要 / 时间），
//   · 点击直接跳到那条提问（由父组件负责滚动与高亮闪烁）。
// 移动端（无 hover）改为点击浮层查看详情，指针粗的设备单独放大点击区。
// ============================================================
import { computed, ref } from 'vue'

const props = defineProps({
  // 提问条目：[{ id, index, label, time, excerpt }]，index 从 1 开始
  items: { type: Array, default: () => [] },
  // 当前视口内（正在阅读的）提问序号，1 起；0 表示不在任何提问处
  activeIndex: { type: Number, default: 0 },
  // 窄屏下更紧凑（由父组件按断点下发，避免在组件里重复媒体查询）
  compact: { type: Boolean, default: false },
})

const emit = defineEmits(['jump'])

const railEl = ref(null)
// hover / 焦点 共用一个「当前浮出的条目」状态：离开即收起
const hovered = ref(null)
// 详情卡垂直位置（相对导航容器，px）：与浮出的圆点对齐
const tipTop = ref(0)
// 空间不足时改为向下展开（贴顶时向上会溢出）
const flipDown = ref(false)

const TIP_HALF = 46 // 详情卡半高的经验值：只用于判断「上方放得下吗」

function onEnter(item, ev) {
  hovered.value = item.id
  const dot = ev.currentTarget
  const rail = railEl.value
  if (!dot || !rail) return
  const dRect = dot.getBoundingClientRect()
  const rRect = rail.getBoundingClientRect()
  tipTop.value = dRect.top - rRect.top + dRect.height / 2
  flipDown.value = dRect.top - rRect.top < TIP_HALF
}

function onLeave() {
  hovered.value = null
}

/** 点击小点：直接跳到该条提问（移动端无 hover，点击即跳转，不再需要二次确认）。 */
function jump(item) {
  hovered.value = null
  emit('jump', item)
}

const hoveredItem = computed(() => props.items.find((i) => i.id === hovered.value) || null)
</script>

<template>
  <div
    v-if="items.length"
    ref="railEl"
    class="conv-rail"
    :class="{ compact }"
    aria-label="提问导航"
  >
    <div class="rail-track">
      <button
        v-for="item in items"
        :key="item.id"
        class="rail-dot"
        :class="{ active: item.index === activeIndex, hovered: item.id === hovered }"
        type="button"
        :aria-label="`跳到第 ${item.index} 次提问：${item.label}`"
        @mouseenter="onEnter(item, $event)"
        @mouseleave="onLeave"
        @focus="onEnter(item, $event)"
        @blur="onLeave"
        @click="jump(item)"
      >
        <span class="rail-dot-inner"></span>
      </button>
    </div>

    <!-- 悬浮详情：只渲染一份，跟随当前浮出的条目定位（避免 N 个隐藏节点） -->
    <div
      v-if="hoveredItem"
      class="rail-tip"
      :class="{ 'flip-down': flipDown }"
      :style="{ top: `${tipTop}px` }"
      role="tooltip"
    >
      <div class="tip-head">
        <span class="tip-index">#{{ hoveredItem.index }}</span>
        <span v-if="hoveredItem.time" class="tip-time">{{ hoveredItem.time }}</span>
      </div>
      <p class="tip-text">{{ hoveredItem.excerpt || hoveredItem.label }}</p>
      <p class="tip-hint">点击跳转</p>
    </div>
  </div>
</template>

<style scoped>
/* 贴在消息区右缘的一列小点：不抢正文宽度，只占一条窄窄的边。
   上下留白避开顶部搜索条与底部「回到底部」按钮，避免互相遮挡。 */
.conv-rail {
  position: absolute;
  top: 56px;
  bottom: 68px;
  right: 8px;
  z-index: 9;
  display: flex;
  align-items: center;
  /* 容器本身不吃鼠标事件，只有小点响应，正文仍可正常选中复制 */
  pointer-events: none;
}

.rail-track {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 7px;
  max-height: 100%;
  padding: 8px 3px;
  border-radius: var(--dsw-radius-pill);
  background: color-mix(in srgb, var(--dsw-bg-surface-2) 72%, transparent);
  border: 1px solid var(--dsw-border);
  pointer-events: auto;
  overflow-y: auto;
  /* 提问很多时允许内部滚动，但不显示滚动条（保持「一列小点」的干净观感） */
  scrollbar-width: none;
}

.rail-track::-webkit-scrollbar {
  width: 0;
  height: 0;
}

.rail-dot {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 12px;
  height: 12px;
  border-radius: 50%;
  padding: 0;
  cursor: pointer;
}

.rail-dot-inner {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dsw-text-3);
  opacity: 0.65;
  transition:
    transform 0.15s,
    background 0.15s,
    opacity 0.15s;
}

.rail-dot:hover .rail-dot-inner,
.rail-dot.hovered .rail-dot-inner {
  background: var(--dsw-accent-hover);
  opacity: 1;
  transform: scale(1.12);
}

/* 当前阅读位置：加长成小胶囊，比只变色更好认 */
.rail-dot.active .rail-dot-inner {
  height: 6px;
  width: 14px;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-accent);
  opacity: 1;
}

/* 键盘聚焦时给明确焦点环（默认会被 pointer-events 环境吞掉） */
.rail-dot:focus-visible {
  outline: 2px solid var(--dsw-border-accent);
  outline-offset: 1px;
}

/* ===== 悬浮详情卡 ===== */
.rail-tip {
  position: absolute;
  right: 26px;
  /* 垂直位置由行内 style 给出（对齐浮出的圆点），这里只做水平居中偏移 */
  transform: translateY(-50%);
  width: 254px;
  max-width: 46vw;
  padding: 9px 12px 8px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  pointer-events: none;
  z-index: 2;
}

.tip-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}

.tip-index {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--dsw-accent-hover);
  font-variant-numeric: tabular-nums;
}

.tip-time {
  font-size: 11.5px;
  color: var(--dsw-text-3);
  margin-left: auto;
}

.tip-text {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--dsw-text-1);
  /* 最多三行，超出省略：详情只做「这是哪一问」的提示 */
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-word;
}

.tip-hint {
  margin-top: 5px;
  font-size: 11px;
  color: var(--dsw-text-3);
}

/* 贴近顶部时向下展开（top 仍由行内样式给出，取消居中的位移） */
.rail-tip.flip-down {
  transform: none;
}

/* ===== 窄屏 / 触屏适配 ===== */
.conv-rail.compact {
  right: 2px;
  top: 6px;
  bottom: 6px;
}

.conv-rail.compact .rail-track {
  gap: 5px;
  padding: 6px 2px;
}

/* 触屏没有 hover：放大点击目标，浮层改由点击切换 */
@media (hover: none) {
  .conv-rail.compact .rail-dot {
    width: 16px;
    height: 16px;
  }

  .conv-rail.compact .rail-dot-inner {
    width: 7px;
    height: 7px;
  }

  .rail-tip {
    pointer-events: auto;
    max-width: 60vw;
  }
}
</style>
