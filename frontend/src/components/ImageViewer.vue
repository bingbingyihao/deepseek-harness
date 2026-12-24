<script setup>
// ============================================================
// 图片查看器（lightbox）：缩放 / 旋转 / 拖动 / 重置
// ------------------------------------------------------------
// 为什么自己写而不是引开源组件：
//   本项目运行时依赖只有 8 个（vue / monaco / marked / katex / dompurify…），
//   为了一个「点开看大图」把 viewer.js 这类组件连样式带依赖地引进来，
//   体积与主题适配的成本都不划算 —— 这里要的行为其实只有四件事：
//   放大、缩小、旋转、拖动，加起来不到 200 行。
//
// 交互约定（尽量贴近用户对图片查看器的既定期望）：
//   · 滚轮缩放（以鼠标位置为锚点，不是傻傻地放大中心）
//   · 双击在「适应窗口」与「原始大小」之间切换
//   · 拖动平移（放大后才有意义；未放大时拖动不生效，避免图片乱跑）
//   · R 旋转 90°，Esc / 点空白关闭，+/- 缩放，0 重置
//   · 触屏：双指捏合缩放 + 单指拖动
// ============================================================

import { computed, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  // 要查看的图片地址（空串表示不显示）
  url: { type: String, default: '' },
  // 图片名（底部标题与 alt）
  name: { type: String, default: '' },
})

const emit = defineEmits(['close'])

/** 缩放上下限：再小就看不清、再大只是马赛克，且会吃爆内存。 */
const SCALE_MIN = 0.2
const SCALE_MAX = 8
/** 每次按钮/键盘缩放的倍率（滚轮用连续值，见 onWheel）。 */
const SCALE_STEP = 1.25

const scale = ref(1)
// 旋转角度（度）：只在 0/90/180/270 之间走，非 90 倍数会让图片边缘出现锯齿与空白
const rotation = ref(0)
// 平移偏移（像素，相对居中位置）
const offsetX = ref(0)
const offsetY = ref(0)
// 拖动中
const dragging = ref(false)
let dragStartX = 0
let dragStartY = 0
let dragOriginX = 0
let dragOriginY = 0
// 双指捏合中
let pinchStartDist = 0
let pinchStartScale = 1

const visible = computed(() => !!props.url)
// 缩放百分比文案：给用户一个「我在看多大」的参照
const scalePercent = computed(() => `${Math.round(scale.value * 100)}%`)

const stageEl = ref(null)
// 舞台可用尺寸（px）：旋转 90/270 时要用它做「宽高互换」的适配
const stageSize = ref({ w: 0, h: 0 })
let stageObserver = null

// 旋转 90/270 后，图片的「视觉宽高」互换：
// 若仍按未旋转的盒子去套 max-width/max-height，转过来的那张会超出可视区被裁掉。
const isQuarterTurn = computed(() => rotation.value === 90 || rotation.value === 270)

// 适应窗口的尺寸上限：未旋转时用舞台的宽×高，旋 90/270 时互换
const fitBox = computed(() => {
  const { w, h } = stageSize.value
  if (!w || !h) return {}
  const [maxW, maxH] = isQuarterTurn.value ? [h, w] : [w, h]
  return { maxWidth: `${maxW}px`, maxHeight: `${maxH}px` }
})

const imageTransform = computed(() => {
  const parts = [`translate(${offsetX.value}px, ${offsetY.value}px)`]
  if (rotation.value) parts.push(`rotate(${rotation.value}deg)`)
  if (scale.value !== 1) parts.push(`scale(${scale.value})`)
  return parts.join(' ')
})

// 舞台尺寸跟随窗口变化（转屏、缩放窗口）：用 ResizeObserver 而不是 window.resize，
// 因为舞台高度还取决于工具栏/标题占了多少
function observeStage(el) {
  if (stageObserver) {
    stageObserver.disconnect()
    stageObserver = null
  }
  if (!el || typeof ResizeObserver === 'undefined') return
  stageObserver = new ResizeObserver((entries) => {
    const box = entries[0]?.contentRect
    if (box) stageSize.value = { w: Math.round(box.width), h: Math.round(box.height) }
  })
  stageObserver.observe(el)
}

watch(stageEl, (el) => observeStage(el))

// 重置瞬间的「禁用过渡」开关（见 reset 的说明）
const instantReset = ref(false)
let instantResetRaf = 0

/**
 * 重置到初始状态（适应窗口）——**瞬时复位，不做过渡动画**。
 *
 * <p>为什么必须关掉 transform 过渡：`.img-viewer-img` 上有
 * {@code transition: transform 0.16s}（用来让缩放/旋转平滑）。若不禁用，
 * 把角度从 270°/180° 直接写回 0 会被浏览器渲染成一段「转回去」的动画 ——
 * 用户按「重置」时看到的是图片又转了一下，而不是立刻回到初始状态。
 *
 * <p>所以顺序是：先关过渡 → 改值 → 等这一帧落定后恢复过渡
 * （不恢复的话，后续缩放/旋转会失去平滑感）。
 */
function reset() {
  instantReset.value = true
  scale.value = 1
  rotation.value = 0
  offsetX.value = 0
  offsetY.value = 0
  cancelAnimationFrame(instantResetRaf)
  // 两帧：第一帧让 class 与新的 transform 一起落到样式上（此时过渡已是 none，
  // 不会起动画）；第二帧再把过渡恢复回来。
  instantResetRaf = requestAnimationFrame(() => {
    instantResetRaf = requestAnimationFrame(() => {
      instantReset.value = false
    })
  })
}

/**
 * 缩放。
 *
 * @param {number} next 目标倍率
 * @param {{x?: number, y?: number}} [anchor] 锚点（相对图片中心的像素偏移）。
 *   滚轮缩放时传鼠标位置：不传锚点的话放大后想看的地方会跑出屏幕。
 */
function applyScale(next, anchor) {
  const clamped = Math.max(SCALE_MIN, Math.min(SCALE_MAX, next))
  if (clamped === scale.value) return
  if (anchor && scale.value > 0) {
    // 锚点处的内容在缩放前后保持不动：
    // 新偏移 = 旧偏移 - 锚点 * (新倍率/旧倍率 - 1)
    const ratio = clamped / scale.value
    offsetX.value = offsetX.value - anchor.x * (ratio - 1)
    offsetY.value = offsetY.value - anchor.y * (ratio - 1)
  }
  scale.value = clamped
  // 缩到「适应窗口」以内时把平移归零：
  // 此时图片整体已经装得下，留着偏移只会让它歪在一边（看起来像跑偏了）
  if (clamped <= 1) {
    offsetX.value = 0
    offsetY.value = 0
  }
}

function zoomIn() {
  applyScale(scale.value * SCALE_STEP)
}

function zoomOut() {
  applyScale(scale.value / SCALE_STEP)
}

/** 旋转 90°（顺时针）。 */
function rotate() {
  rotation.value = rotation.value + 90
  // 旋转后原来的平移方向不再成立：归零，避免图片转到画面外
  offsetX.value = 0
  offsetY.value = 0
}

function close() {
  emit('close')
}

// ---------- 滚轮缩放 ----------
function onWheel(e) {
  if (!visible.value) return
  // 必须阻止默认：否则滚轮会去滚动背后那一层弹窗
  e.preventDefault()
  // deltaY < 0 = 向上滚 = 放大
  const factor = e.deltaY < 0 ? 1.12 : 1 / 1.12
  const rect = e.currentTarget.getBoundingClientRect()
  applyScale(scale.value * factor, {
    // 锚点相对「视口中心」而不是相对图片左上角：
    // 图片是被 flex 居中的，用视口中心换算才对得上
    x: e.clientX - (rect.left + rect.width / 2),
    y: e.clientY - (rect.top + rect.height / 2),
  })
}

function onDoubleClick(e) {
  // 双击在「适应窗口」与「2 倍」之间切换；双击位置同样作为锚点
  if (scale.value > 1.05) {
    // 只复位缩放，不动旋转：用户双击的意图是「看小一点」，
    // 顺手把刚转好的方向也扳回去会让人以为点错了
    scale.value = 1
    offsetX.value = 0
    offsetY.value = 0
    return
  }
  const rect = e.currentTarget.getBoundingClientRect()
  const anchor = {
    x: e.clientX - (rect.left + rect.width / 2),
    y: e.clientY - (rect.top + rect.height / 2),
  }
  applyScale(2, anchor)
}

// ---------- 拖动平移 ----------
function onPointerDown(e) {
  // 只有放大后才允许拖动：未放大时图片本来就全在视野里，拖动只会让人以为出 bug
  if (scale.value <= 1 || e.button !== 0) return
  dragging.value = true
  dragStartX = e.clientX
  dragStartY = e.clientY
  dragOriginX = offsetX.value
  dragOriginY = offsetY.value
  try {
    e.currentTarget.setPointerCapture(e.pointerId)
  } catch {
    /* 某些环境不支持指针捕获，退化为普通拖拽，不影响功能 */
  }
}

function onPointerMove(e) {
  if (!dragging.value) return
  offsetX.value = dragOriginX + (e.clientX - dragStartX)
  offsetY.value = dragOriginY + (e.clientY - dragStartY)
}

function onPointerUp(e) {
  if (!dragging.value) return
  dragging.value = false
  try {
    e.currentTarget.releasePointerCapture(e.pointerId)
  } catch {
    /* 同上：忽略 */
  }
}

// ---------- 触屏双指捏合 ----------
function touchDistance(touches) {
  const [a, b] = touches
  return Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY)
}

function onTouchStart(e) {
  if (e.touches.length === 2) {
    pinchStartDist = touchDistance(e.touches)
    pinchStartScale = scale.value
  }
}

function onTouchMove(e) {
  if (e.touches.length !== 2 || pinchStartDist <= 0) return
  // 阻止浏览器自己的页面级缩放：这里要缩放的是图片，不是整个页面
  e.preventDefault()
  const ratio = touchDistance(e.touches) / pinchStartDist
  applyScale(pinchStartScale * ratio)
}

function onTouchEnd() {
  pinchStartDist = 0
}

// ---------- 键盘 ----------
const KEYMAP = {
  Escape: () => close(),
  r: () => rotate(),
  R: () => rotate(),
  '+': () => zoomIn(),
  '=': () => zoomIn(),
  '-': () => zoomOut(),
  0: () => reset(),
}

function onKeydown(e) {
  const fn = KEYMAP[e.key]
  if (!fn) return
  // Esc 关弹窗是全局约定；其余键只在没焦点输入时生效（本组件没有输入框，无需额外判断）
  e.preventDefault()
  fn()
}

// 只在显示时才挂 document 监听：这个组件会被每张工具卡实例化，
// 常驻监听会让长对话里每次按键跑几十个空回调
watch(
  visible,
  (on) => {
    if (on) document.addEventListener('keydown', onKeydown)
    else document.removeEventListener('keydown', onKeydown)
  },
  { immediate: true }
)

// 换了图就重置：否则上一张的缩放/旋转会带到下一张上，看着像坏了
watch(
  () => props.url,
  () => reset()
)

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onKeydown)
  if (stageObserver) {
    stageObserver.disconnect()
    stageObserver = null
  }
  // 取消还没跑完的「恢复过渡」回调：组件没了就不必再动它的状态
  cancelAnimationFrame(instantResetRaf)
})
</script>

<template>
  <Teleport to="body">
    <Transition name="img-viewer-fade">
      <div v-if="visible" class="img-viewer-mask" @click.self="close">
        <!-- 工具栏：缩放 / 旋转 / 重置。点它自己不关（事件冒泡到 mask 会触发关闭） -->
        <div class="img-viewer-bar" @click.stop>
          <button class="img-viewer-btn" type="button" title="缩小（-）" @click="zoomOut">
            <AppIcon name="zoomOut" :size="16" />
          </button>
          <span class="img-viewer-scale">{{ scalePercent }}</span>
          <button class="img-viewer-btn" type="button" title="放大（+）" @click="zoomIn">
            <AppIcon name="zoomIn" :size="16" />
          </button>
          <span class="img-viewer-sep"></span>
          <button class="img-viewer-btn" type="button" title="旋转 90°（R）" @click="rotate">
            <AppIcon name="rotate" :size="16" />
          </button>
          <button class="img-viewer-btn" type="button" title="重置（0）" @click="reset">
            <AppIcon name="refresh" :size="16" />
          </button>
        </div>

        <button class="img-viewer-close" type="button" title="关闭（Esc）" @click="close">
          <AppIcon name="x" :size="18" />
        </button>

        <!-- 舞台：接管滚轮/拖动/双击/捏合。点空白关闭 -->
        <div
          ref="stageEl"
          class="img-viewer-stage"
          :class="{ dragging, zoomed: scale > 1 }"
          @wheel="onWheel"
          @dblclick="onDoubleClick"
          @pointerdown="onPointerDown"
          @pointermove="onPointerMove"
          @pointerup="onPointerUp"
          @pointercancel="onPointerUp"
          @touchstart="onTouchStart"
          @touchmove="onTouchMove"
          @touchend="onTouchEnd"
        >
          <img
            class="img-viewer-img"
            :class="{ 'no-transition': instantReset }"
            :src="url"
            :alt="name"
            :style="{ transform: imageTransform, ...fitBox }"
            draggable="false"
          />
        </div>

        <p class="img-viewer-name">{{ name }}</p>
        <p class="img-viewer-hint">滚轮缩放 · 双击切换大小 · 放大后可拖动 · R 旋转 · Esc 关闭</p>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.img-viewer-mask {
  position: fixed;
  inset: 0;
  /* 高于图片列表弹窗（.cmd-mask 是 300）：查看器要盖在它上面 */
  z-index: 400;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.86);
  backdrop-filter: blur(4px);
  user-select: none;
}

.img-viewer-stage {
  flex: 1;
  width: 100%;
  min-height: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  cursor: zoom-in;
  touch-action: none;
}

.img-viewer-stage.zoomed {
  cursor: grab;
}

.img-viewer-stage.dragging {
  cursor: grabbing;
}

.img-viewer-img {
  display: block;
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  border-radius: var(--dsw-radius-sm);
  box-shadow: 0 8px 32px rgba(0, 0, 0, 0.45);
  background: var(--dsw-bg-surface);
  /* 缩放/平移要跟手，但旋转也要有个过渡 —— 统一用一个短过渡，
     拖动时再把过渡关掉（见 .dragging 下） */
  transition: transform 0.16s ease-out;
  will-change: transform;
}

.img-viewer-stage.dragging .img-viewer-img {
  /* 拖动中不能有过渡，否则图片会「追」着鼠标走，手感发飘 */
  transition: none;
}

.img-viewer-img.no-transition {
  /* 「重置」专用：关掉过渡，让角度/缩放瞬时归位，
     而不是被 0.16s 的 transform 过渡渲染成「又转了一下」 */
  transition: none;
}

/* 顶部工具栏 */
.img-viewer-bar {
  position: absolute;
  top: 14px;
  left: 50%;
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 5px 10px;
  border-radius: var(--dsw-radius-pill);
  background: rgba(0, 0, 0, 0.55);
  backdrop-filter: blur(6px);
  box-shadow: 0 2px 12px rgba(0, 0, 0, 0.35);
}

.img-viewer-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: none;
  border-radius: var(--dsw-radius-sm);
  background: transparent;
  color: rgba(255, 255, 255, 0.9);
  cursor: pointer;
  transition:
    background 0.13s,
    color 0.13s;
}

.img-viewer-btn:hover {
  background: rgba(255, 255, 255, 0.14);
  color: #fff;
}

.img-viewer-scale {
  min-width: 46px;
  text-align: center;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  color: rgba(255, 255, 255, 0.9);
}

.img-viewer-sep {
  width: 1px;
  height: 18px;
  margin: 0 4px;
  background: rgba(255, 255, 255, 0.2);
}

.img-viewer-close {
  position: absolute;
  top: 14px;
  right: 16px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border: none;
  border-radius: 50%;
  background: rgba(0, 0, 0, 0.55);
  color: #fff;
  cursor: pointer;
  transition: background 0.15s;
}

.img-viewer-close:hover {
  background: rgba(0, 0, 0, 0.75);
}

.img-viewer-name {
  margin: 0;
  padding: 10px 24px 0;
  max-width: 100%;
  font-size: 12.5px;
  color: rgba(255, 255, 255, 0.88);
  text-align: center;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.img-viewer-hint {
  margin: 0;
  padding: 4px 24px 14px;
  font-size: 11.5px;
  color: rgba(255, 255, 255, 0.45);
  text-align: center;
}

.img-viewer-fade-enter-active,
.img-viewer-fade-leave-active {
  transition: opacity 0.15s;
}

.img-viewer-fade-enter-from,
.img-viewer-fade-leave-to {
  opacity: 0;
}

/* 触屏：没有 hover，按钮要够大好点；提示文案在触屏上没意义（没有滚轮/键盘） */
@media (hover: none) {
  .img-viewer-btn {
    width: 40px;
    height: 40px;
  }

  .img-viewer-close {
    width: 44px;
    height: 44px;
  }

  .img-viewer-hint {
    display: none;
  }
}

@media (max-width: 768px) {
  .img-viewer-bar {
    top: 10px;
    gap: 2px;
    padding: 4px 8px;
  }

  .img-viewer-name {
    padding: 8px 16px 12px;
  }
}
</style>
