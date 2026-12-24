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
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import AppIcon from './AppIcon.vue'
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
// 点阵所在的槽（只包住 trackEl）：可用高度按它来量，不含「全部提问」按钮与溢出提示条
const railSlot = ref(null)
// hover / 焦点 共用一个「当前浮出的条目」状态：离开即收起
const hovered = ref(null)
// 详情卡垂直位置（相对导航容器，px）：与浮出的圆点对齐
const tipTop = ref(0)
// 空间不足时改为向下展开（贴顶时向上会溢出）
const flipDown = ref(false)

const TIP_HALF = 46 // 详情卡半高的经验值：只用于判断「上方放得下吗」

// ---------- 让「当前阅读位置」始终在视野内 ----------
//
// 轨道在提问极多时会内部滚动（滚动条隐藏）。此时当前点很可能落在可视区之外，
// 用户往下读正文的过程里，右侧那一列刻度看着完全没反应——像是没跟上。
// 这里在 activeIndex 变化时把它滚进可视区，且只滚到「刚好露出来」，
// 不做居中：居中的话每次切换都会大幅跳一下，反而更晃眼。
const trackEl = ref(null)

function keepActiveVisible() {
  const track = trackEl.value
  if (!track) return
  const idx = props.activeIndex
  if (!idx) return
  // 用 index 定位按钮：items 与 DOM 一一对应（v-for 未做过滤）
  const dot = track.querySelector(`[data-rail-index="${idx}"]`)
  if (!dot) return
  const tRect = track.getBoundingClientRect()
  const dRect = dot.getBoundingClientRect()
  // 留一点余量，避免点正好贴在边缘、看着像被切了一半
  const margin = 12
  if (dRect.top < tRect.top + margin) {
    track.scrollTop += dRect.top - tRect.top - margin
  } else if (dRect.bottom > tRect.bottom - margin) {
    track.scrollTop += dRect.bottom - tRect.bottom + margin
  }
}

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

// ---------- 点阵密度：一屏排满，不出现可见滚动条 ----------
//
// 原实现把轨道做成「带边框 + 内部滚动」的方框，提问一多就变成一个小滚动容器，
// 既显眼又不美观。这里的思路是把密度交给数据：
//   · 提问少 → 步进舒展（最多 14px），点稀疏好点；
//   · 提问多 → 步进自动压缩，点随之变小，收成一列细密刻度；
//   · 提问极多 → 步进保持一个「还能点中」的下限，超出部分允许溢出但**绝不出滚动条**。
//
// 为什么不把步进无限压到 0：那样提问上几百条时点会连成一条实线，
// 既看不出个数、也点不中任何一条。宁可让它内部可滚动（滚动条完全隐藏，
// 视觉上仍是一列刻度），也要保住「能点中」这个基本能力。
const railHeight = ref(0)
let railObserver = null

/** 步进上下限：上限避免少量提问时散得太开，下限保证仍可点中。 */
const PITCH_MAX = 14
const PITCH_MIN_MOUSE = 4
/** 触屏没有 hover，点击目标不能太细，否则根本点不准。 */
const PITCH_MIN_TOUCH = 11

/**
 * 单点步进（点高与间距同值）→ 样式变量。
 *
 * 分母是 (2n-1) 而不是 n：`.rail-track` 的 `gap` 也取 `--dot-pitch`，
 * 所以 n 个点实际占用 (2n-1) 个 pitch。此前按 h/n 估算会低估总高度，
 * 结果是「还没压到下限就已经溢出」。
 */
const railStyle = computed(() => {
  const n = props.items.length
  const h = railHeight.value
  if (!n || !h) return {}
  const pitch = pitchFor(n, h)
  // 点径跟着步进走：密集时收到 3px，避免连成一条实线而分不清个数
  const dot = Math.max(3, Math.min(pitch * 0.5, 6))
  return {
    '--dot-pitch': `${pitch.toFixed(2)}px`,
    '--dot-size': `${dot.toFixed(2)}px`,
  }
})

/** 单个圆点的步进（点高与间距同值，见 railStyle 的说明）。样式与溢出判断共用同一份。 */
function pitchFor(n, h) {
  if (!n || !h) return 0
  const raw = h / (2 * n - 1)
  const min = props.compact ? PITCH_MIN_TOUCH : PITCH_MIN_MOUSE
  return Math.max(min, Math.min(raw, PITCH_MAX))
}

/** 当前步进（样式与溢出判断必须用同一个值，否则「以为没溢出」与「实际装不下」会打架）。 */
const railPitch = computed(() => pitchFor(props.items.length, railHeight.value))

/**
 * 每个圆点实际占用的纵向步进。
 *
 * <p><b>不等于 railPitch</b>：`.rail-track` 的 `gap` 也用 `--dot-pitch`，
 * 所以「点高 + 间距」= 2 × pitch。（原实现按 h/n 估算时没算这一项，
 * 于是溢出比它以为的更早发生 —— 这也是「提问到某个数量之后早期那批看不见」的诱因之一。）
 */
const railStep = computed(() => railPitch.value * 2)

/** 点阵内容的总高度（n 个点 + n-1 个间距）。 */
const contentHeight = computed(() => {
  const n = props.items.length
  if (!n || railStep.value <= 0) return 0
  return n * railStep.value - railPitch.value
})

/**
 * 轨道是否装不下全部圆点（步进已压到下限、内容溢出）。
 *
 * <p><b>这是「早期提问看不见」的根因</b>：提问一多，步进被夹到 4px 下限，
 * 轨道内容溢出到可视区之外，而滚动条被 CSS 刻意隐藏 ——
 * 用户既看不到早期那批点、也拿不到「上面还有内容」的任何暗示。
 *
 * <p>更关键的一层：溢出时若仍保持 `justify-content: center`，开头那部分会被推到
 * <b>滚动不到的负偏移区</b>（见 .rail-track.overflowing 的注释）——
 * 那才是「最开始的那些提问永远看不到」的直接机制。
 *
 * <p>解决分三层：溢出时改为从顶部排（点回到可滚动范围）、
 * 把溢出这件事显式说出来（上/下提示条）、
 * 并提供「全部提问」列表作为真正可查的入口（见 {@link openList}）。
 */
const overflowing = computed(() => contentHeight.value > railHeight.value + 1)

/**
 * 当前可视区之外还有多少条（上/下）。
 *
 * <p>用滚动位置换算而不是「第几个可见」：轨道内部滚动是像素级的，
 * 换算成「第几条」只对提示文案有意义。
 */
const scrollTop = ref(0)
const hiddenAbove = computed(() => {
  if (!overflowing.value || railStep.value <= 0) return 0
  return Math.min(props.items.length, Math.floor(scrollTop.value / railStep.value))
})
const hiddenBelow = computed(() => {
  if (!overflowing.value || railStep.value <= 0) return 0
  const visible = Math.max(1, Math.floor(railHeight.value / railStep.value))
  return Math.max(0, props.items.length - visible - hiddenAbove.value)
})

/** 轨道滚动时同步提示数字（节流到每帧最多一次）。 */
let scrollSyncRaf = 0
function onTrackScroll() {
  if (scrollSyncRaf) return
  scrollSyncRaf = requestAnimationFrame(() => {
    scrollSyncRaf = 0
    const track = trackEl.value
    if (track) scrollTop.value = track.scrollTop
  })
}

/** 滚到最前 / 最后一条（顶部/底部提示条点击）。 */
function scrollToEdge(edge) {
  const track = trackEl.value
  if (!track) return
  track.scrollTo({ top: edge === 'end' ? track.scrollHeight : 0, behavior: 'smooth' })
}

// ---------- 「全部提问」列表（早期提问的可查入口） ----------
//
// 点阵本身只适合「看一眼当前进度」，它不可能承载几十上百条提问的文字。
// 这个面板把 railItems 原样铺开（序号 + 时间 + 摘要），支持搜索与点击跳转 ——
// 数据源就是已有的 railItems，不需要新增后端接口。
const listOpen = ref(false)
const listKeyword = ref('')
const listItems = computed(() => {
  const kw = listKeyword.value.trim().toLowerCase()
  if (!kw) return props.items
  return props.items.filter((i) => {
    const text = `${i.index} ${i.label || ''} ${i.excerpt || ''} ${i.time || ''}`.toLowerCase()
    return text.includes(kw)
  })
})

function openList() {
  listOpen.value = true
  listKeyword.value = ''
  hovered.value = null
}

function closeList() {
  listOpen.value = false
}

/** 从列表里点一条：关面板 + 交给父组件跳转（复用同一条跳转链路）。 */
function jumpFromList(item) {
  listOpen.value = false
  emit('jump', item)
}

onMounted(() => {
  // 量的是「容纳点阵的那个槽」而不是整个 rail 容器：
  // 容器里还有「全部提问」按钮与溢出提示条，它们占掉的高度不能算进点阵可用高度，
  // 否则点阵会以为自己还有空间、实际被这两条压住。
  const el = railSlot.value
  if (!el) return
  const measure = () => {
    // clientHeight 不含滚动条（轨道也不该有滚动条），正好是要分配的高度
    railHeight.value = el.clientHeight
  }
  measure()
  if (typeof ResizeObserver !== 'undefined') {
    // 窗口缩放、抽屉开合、移动端键盘弹出都会改变可用高度，这里统一跟随
    railObserver = new ResizeObserver(measure)
    railObserver.observe(el)
  }
})

onBeforeUnmount(() => {
  if (railObserver) {
    railObserver.disconnect()
    railObserver = null
  }
})

// ---------- 让「当前阅读位置」始终在视野内 ----------
//
// 轨道在提问极多时会内部滚动（滚动条已隐藏）。此时当前点很可能落在可视区之外，
// 用户往下读正文的过程中，右侧那一列刻度看着完全没反应——像是没跟上滚动。
// 这里在 activeIndex 变化时把它滚进可视区，且只滚到「刚好露出来」、
// 不做居中：居中会让每次切换都大幅跳一下，反而更晃眼。
watch(() => props.activeIndex, keepActiveVisible)
// 条目集合变化（切会话、AI 又输出一轮）后重算：此时 activeIndex 可能没变，
// 但轨道内容变了，原本可见的位置可能已经跑出视野。
watch(
  () => props.items.length,
  () => nextTick(keepActiveVisible)
)
// 初次挂载时轨道高度还是 0（railStyle 尚未下发），等测到高度再定位一次
watch(railHeight, () => nextTick(keepActiveVisible))
</script>

<template>
  <div
    v-if="items.length"
    ref="railEl"
    class="conv-rail"
    :class="{ compact }"
    aria-label="提问导航"
  >
    <!-- 「全部提问」列表入口：早期提问在这些点里看不全，这里给出可查的入口 -->
    <button
      class="rail-more"
      type="button"
      :title="`查看全部 ${items.length} 条提问`"
      :aria-label="`查看全部 ${items.length} 条提问`"
      @click="openList"
    >
      <AppIcon name="list" :size="13" />
    </button>

    <!-- 溢出提示（上方还有多少条被挡住）：把「早期提问看不见」这件事显式说出来 -->
    <button
      v-if="hiddenAbove > 0"
      class="rail-overflow edge-top"
      type="button"
      :title="`上面还有 ${hiddenAbove} 条提问`"
      @click="scrollToEdge('start')"
    >
      ↑ {{ hiddenAbove }}
    </button>

    <div ref="railSlot" class="rail-slot">
      <div
        ref="trackEl"
        class="rail-track"
        :class="{ overflowing }"
        :style="railStyle"
        @scroll="onTrackScroll"
      >
        <button
          v-for="item in items"
          :key="item.id"
          class="rail-dot"
          :class="{ active: item.index === activeIndex, hovered: item.id === hovered }"
          :data-rail-index="item.index"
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
    </div>

    <!-- 溢出提示（下方还有多少条） -->
    <button
      v-if="hiddenBelow > 0"
      class="rail-overflow edge-bottom"
      type="button"
      :title="`下面还有 ${hiddenBelow} 条提问`"
      @click="scrollToEdge('end')"
    >
      ↓ {{ hiddenBelow }}
    </button>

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

  <!-- 全部提问面板：可搜索、可滚动，解决「早期提问在点阵里看不到」的问题 -->
  <Teleport to="body">
    <Transition name="rail-list-fade">
      <div v-if="listOpen" class="rail-list-mask" @click.self="closeList">
        <div class="rail-list-card" role="dialog" aria-label="全部提问">
          <div class="rail-list-head">
            <span class="rail-list-title">
              <AppIcon name="list" :size="15" />
              全部提问（{{ items.length }}）
            </span>
            <button class="rail-list-close" title="关闭" @click="closeList">
              <AppIcon name="x" :size="15" />
            </button>
          </div>
          <div class="rail-list-search">
            <input
              v-model="listKeyword"
              type="text"
              placeholder="搜索提问内容…"
              aria-label="搜索提问内容"
            />
          </div>
          <div class="rail-list-body">
            <button
              v-for="item in listItems"
              :key="item.id"
              class="rail-list-item"
              :class="{ active: item.index === activeIndex }"
              type="button"
              @click="jumpFromList(item)"
            >
              <span class="rail-list-index">#{{ item.index }}</span>
              <span class="rail-list-text">{{ item.label || item.excerpt || '（空提问）' }}</span>
              <span v-if="item.time" class="rail-list-time">{{ item.time }}</span>
            </button>
            <p v-if="!listItems.length" class="rail-list-empty">
              {{ listKeyword.trim() ? '没有匹配的提问' : '还没有提问' }}
            </p>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
/* 贴在消息区右缘的一列刻度点：不抢正文宽度，只占一条窄窄的边。
   上下留白避开顶部搜索条与底部「回到底部」按钮，避免互相遮挡。 */
.conv-rail {
  position: absolute;
  top: 56px;
  bottom: 68px;
  right: 6px;
  z-index: 9;
  display: flex;
  /* 纵向：全部提问按钮 → 上溢出提示 → 点阵槽 → 下溢出提示 */
  flex-direction: column;
  align-items: center;
  gap: 6px;
  /* 容器本身不吃鼠标事件，只有小点响应，正文仍可正常选中复制 */
  pointer-events: none;
}

/* 点阵槽：占满中间剩下的高度，点阵在槽内垂直居中（保持原有的观感） */
.rail-slot {
  display: flex;
  align-items: center;
  justify-content: center;
  flex: 1 1 auto;
  min-height: 0;
  width: 100%;
  pointer-events: none;
}

/* 「全部提问」列表入口：轨道顶端一颗小按钮（早期提问在点阵里看不全时的出口） */
.rail-more,
.rail-overflow {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 3px;
  flex-shrink: 0;
  padding: 2px 5px;
  border: none;
  border-radius: var(--dsw-radius-pill);
  background: var(--dsw-bg-surface-2);
  box-shadow: 0 0 0 1px color-mix(in srgb, var(--dsw-border) 60%, transparent);
  color: var(--dsw-text-2);
  font-size: 10.5px;
  font-variant-numeric: tabular-nums;
  cursor: pointer;
  pointer-events: auto;
  transition:
    background 0.13s,
    color 0.13s;
}

.rail-more:hover,
.rail-overflow:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.rail-more {
  width: 20px;
  height: 20px;
  padding: 0;
}

/* 溢出提示条：数字是「被挡住的提问条数」，点一下滚到那一端 */
.rail-overflow {
  min-width: 20px;
  white-space: nowrap;
  color: var(--dsw-accent-hover);
}

/* 轨道：无边框、无底色。
   点的间距与大小由 railStyle 下发的两个变量控制（按可用高度与提问数自动压缩）。
   提问极多时步进已到下限，轨道内容会溢出——此时允许内部滚动，
   但滚动条**完全隐藏**，视觉上仍是一列干净刻度，不会再出现那个显眼的小滚动容器。 */
.rail-track {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--dot-pitch, 10px);
  max-height: 100%;
  pointer-events: auto;

  overflow-y: auto;
  /* 三种写法都写：Firefox / IE 系 / WebKit，避免任一种漏掉又冒出滚动条 */
  scrollbar-width: none;
  -ms-overflow-style: none;
}

/* 溢出时必须改掉「垂直居中」：
   flex 容器在内容超出时，`justify-content: center` 会把**开头那部分内容**推到
   滚动区之外——而且滚动不到（scrollTop 的下限是 0，被推到负偏移的内容永远取不回来）。
   这正是「提问一多，最开始的那些提问在右侧完全看不到」的直接原因：
   数据一直在，只是被居中布局挤出了可视范围。
   溢出时改为从顶部开始排（flex-start），首条提问就回到可滚动范围内了。 */
.rail-track.overflowing {
  justify-content: flex-start;
}

.rail-track::-webkit-scrollbar {
  width: 0;
  height: 0;
  display: none;
}

.rail-dot {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  /* 点击区随步进放大到 20px，但视觉点只有 --dot-size 那么小：
     密集时点很细，仍能点中——两者解耦是「看着精致、点着不难受」的关键。 */
  width: 20px;
  height: var(--dot-pitch, 10px);
  border-radius: 50%;
  padding: 0;
  cursor: pointer;
}

.rail-dot-inner {
  width: var(--dot-size, 5px);
  height: var(--dot-size, 5px);
  border-radius: 50%;
  background: var(--dsw-text-3);
  /* 默认更淡：它是辅助刻度，不该和正文抢注意力 */
  opacity: 0.5;
  transition:
    transform 0.15s,
    background 0.15s,
    opacity 0.15s,
    width 0.15s;
}

.rail-dot:hover .rail-dot-inner,
.rail-dot.hovered .rail-dot-inner {
  background: var(--dsw-accent-hover);
  opacity: 1;
  transform: scale(1.4);
}

/* 当前阅读位置：加长成小胶囊，比只变色更好认 */
.rail-dot.active .rail-dot-inner {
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
/* 去掉实边框，改用「浮起」的观感：一层柔和阴影 + 半透明底，和点阵的轻量气质一致 */
.rail-tip {
  position: absolute;
  right: 22px;
  /* 垂直位置由行内 style 给出（对齐浮出的圆点），这里只做水平居中偏移 */
  transform: translateY(-50%);
  width: 254px;
  max-width: 46vw;
  padding: 9px 12px 8px;
  border-radius: var(--dsw-radius-md);
  background: var(--dsw-bg-surface-2);
  /* 不用 border：现代浮层靠阴影分层，多一条描边反而更「框」 */
  box-shadow:
    var(--dsw-shadow-pop),
    0 0 0 1px color-mix(in srgb, var(--dsw-border) 60%, transparent);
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

/* 触屏没有 hover：点击目标保持足够大。
   注意点径与步进由 JS 按 compact 下发了更宽松的下限（PITCH_MIN_TOUCH），
   这里只补点击区的宽度。 */
@media (hover: none) {
  .conv-rail.compact .rail-dot {
    width: 18px;
  }

  .rail-tip {
    pointer-events: auto;
    max-width: 60vw;
  }
}

/* ============================================================
   全部提问面板
   ------------------------------------------------------------
   点阵只适合「看一眼当前进度」，承载不了几十上百条提问的文字。
   这个面板把 railItems 原样铺开（序号 + 摘要 + 时间），支持搜索与点击跳转。
   ============================================================ */
.rail-list-mask {
  position: fixed;
  inset: 0;
  z-index: 300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(0, 0, 0, 0.5);
  backdrop-filter: blur(3px);
}

.rail-list-card {
  width: 560px;
  max-width: 100%;
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border-radius: var(--dsw-radius-lg);
  background: var(--dsw-bg-surface-2);
  border: 1px solid var(--dsw-border-strong);
  box-shadow: var(--dsw-shadow-pop);
  overflow: hidden;
}

.rail-list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.rail-list-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--dsw-text-1);
}

.rail-list-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--dsw-radius-sm);
  color: var(--dsw-text-3);
  transition:
    background 0.15s,
    color 0.15s;
}

.rail-list-close:hover {
  background: var(--dsw-bg-hover);
  color: var(--dsw-text-1);
}

.rail-list-search {
  padding: 10px 16px;
  border-bottom: 1px solid var(--dsw-border);
  flex-shrink: 0;
}

.rail-list-search input {
  width: 100%;
  box-sizing: border-box;
  padding: 7px 10px;
  border: 1px solid var(--dsw-border);
  border-radius: var(--dsw-radius-sm);
  background: var(--dsw-bg-base, transparent);
  color: var(--dsw-text-1);
  font-size: 13px;
  outline: none;
}

.rail-list-search input:focus {
  border-color: var(--dsw-border-accent);
  box-shadow: 0 0 0 3px var(--dsw-accent-softer);
}

.rail-list-body {
  flex: 1;
  overflow-y: auto;
  padding: 6px 8px 10px;
}

.rail-list-item {
  display: flex;
  align-items: baseline;
  gap: 8px;
  width: 100%;
  padding: 8px 10px;
  border: none;
  border-radius: var(--dsw-radius-sm);
  background: transparent;
  color: var(--dsw-text-1);
  text-align: left;
  cursor: pointer;
  transition: background 0.13s;
}

.rail-list-item:hover {
  background: var(--dsw-bg-hover);
}

.rail-list-item.active {
  background: var(--dsw-accent-soft);
}

.rail-list-index {
  flex-shrink: 0;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--dsw-accent-hover);
  font-variant-numeric: tabular-nums;
}

.rail-list-text {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rail-list-time {
  flex-shrink: 0;
  font-size: 11.5px;
  color: var(--dsw-text-3);
  font-variant-numeric: tabular-nums;
}

.rail-list-empty {
  margin: 0;
  padding: 18px 10px;
  text-align: center;
  font-size: 13px;
  color: var(--dsw-text-3);
}

.rail-list-fade-enter-active,
.rail-list-fade-leave-active {
  transition: opacity 0.15s;
}

.rail-list-fade-enter-from,
.rail-list-fade-leave-to {
  opacity: 0;
}

@media (max-width: 768px) {
  .rail-list-mask {
    padding: 0;
    align-items: flex-end;
  }

  .rail-list-card {
    width: 100%;
    max-height: 82dvh;
    border-radius: 16px 16px 0 0;
    border-bottom: none;
  }

  .rail-list-close {
    width: 36px;
    height: 36px;
  }

  .rail-list-item {
    min-height: 44px;
    padding: 10px;
  }

  .rail-list-text {
    white-space: normal;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    -webkit-box-orient: vertical;
  }
}
</style>
