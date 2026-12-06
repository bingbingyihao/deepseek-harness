package com.deepseek.harness.business.team;

import com.deepseek.harness.business.dao.TeamGroupMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 项目群的事件广播中心：群维度的 SSE 多客户端广播 + 断线回放。
 *
 * <p>与单会话的 {@code ChatStreamService.Run} 是两个不同的东西：那个是「一次生成运行的上下文」，
 * 这个是「一个项目的长期直播间」——用户可能开着页面看，也可能关掉半天再回来，
 * 回来后要把群消息完整拉一遍（走 REST），但正在进行的调度过程要能接上（走本类的回放）。
 *
 * <p>回放日志设为环形上限：一个项目跑几十轮，事件量级是几千条，全留着会让每个新连接
 * 都把整段历史重放一遍。真正需要完整历史时前端走消息列表接口，而不是 SSE 回放。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TeamEventHub {

    /**
     * 群归属查询（仅用于全局推送过滤）。
     *
     * <p>用 mapper 而不是 TeamGroupService：后者依赖本类（Service 回调 EventHub 广播），
     * 反向注入会形成循环依赖。
     */
    private final TeamGroupMapper teamGroupMapper;

    /** 环形日志上限：超过后丢弃最早事件（完整历史由消息列表接口承担）。 */
    private static final int MAX_LOG_EVENTS = 500;

    /** 单条事件的记录。 */
    private record Event(String name, Object data) {}

    /** 单个群的广播状态。 */
    private static final class Channel {
        private final List<SseEmitter> clients = new ArrayList<>();
        private final List<Event> log = new ArrayList<>();
    }

    private final Map<Long, Channel> channels = new ConcurrentHashMap<>();

    /**
     * 全局订阅者：一次能收到<b>所有群</b>的事件。
     *
     * <p>为什么需要它：群内订阅（{@link #attach}）只服务「用户正打开着的那一个群」。
     * 侧栏要在同一屏里展示所有群的进度，而用户同一时刻只可能打开一个群——
     * 切走后原群页面的连接就断了，其余群的进度便无人接收（表现为「只有当前展示的群才更新」）。
     * 全局订阅让一份连接覆盖全部群，侧栏不再依赖「用户正看着谁」。
     *
     * <p>不做环形回放：全局事件的价值是「此刻谁在跑」，重连后前端会重拉群列表；
     * 把每个群的过程事件都在全量连接上重放一遍，只会制造噪声。
     */
    /**
     * 全局客户端 → 归属用户 id。
     *
     * <p><b>必须记住是谁连的</b>：侧栏的全局事件流会收到「所有群」的进度，
     * 若不按用户过滤，A 就能看到 B 的群在跑什么、跑到哪一步、甚至群标题与产物名。
     * 这是「列表过滤了但推送没过滤」的典型陷阱 —— 界面上看不出来，
     * 但打开浏览器开发者工具就能读到别人的群事件。
     *
     * <p>userId 为 null 表示未登录/内部连接（只用于健康探测），这类连接不接收业务事件。
     */
    private final Map<SseEmitter, Long> globalClients = new java.util.LinkedHashMap<>();

    /**
     * SSE 心跳间隔（秒）。
     *
     * <p>群是「长期直播间」：一轮调度结束后可能几十分钟没有事件。而中间的网关 / Nginx /
     * 企业代理普遍有空闲回收阈值（常见 60s，本项目 nginx 对普通 API 是 600s），
     * 连接被上游掐断后前端只能反复重连，表现为「侧栏群进度隔一会儿跳一下」。
     *
     * <p>取 15s 与单会话的 {@code ChatStreamService.SSE_HEARTBEAT_SECONDS} 保持一致：
     * 两处口径不同会让排查时误以为某一路没心跳。
     */
    private static final int HEARTBEAT_SECONDS = 15;

    /** 心跳调度器：守护线程，应用关闭时随进程一起结束。 */
    private static final java.util.concurrent.ScheduledExecutorService heartbeat =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "team-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    private static final java.util.concurrent.atomic.AtomicBoolean heartbeatStarted =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 首次接入时启动心跳（只启动一次）。 */
    private void ensureHeartbeat() {
        if (!heartbeatStarted.compareAndSet(false, true)) {
            return;
        }
        heartbeat.scheduleWithFixedDelay(
                this::beatOnce, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 给所有连接发一次心跳，顺带摘掉已经断掉的连接。
     *
     * <p>心跳事件名与单会话一致（{@code heartbeat}），前端都是「收到即忽略」，
     * 但它能让中间层认为连接仍活跃，从而不会因空闲被回收。
     */
    private synchronized void beatOnce() {
        try {
            for (Channel channel : channels.values()) {
                beatClients(channel.clients);
            }
            beatClients(new ArrayList<>(globalClients.keySet()));
        } catch (Exception e) {
            // 心跳是保活手段：失败不应影响任何业务逻辑，更不该让线程死掉
            log.debug("群事件流心跳发送异常: {}", e.getMessage());
        }
    }

    /** 给一组客户端发心跳，并把发失败的（页面已关闭）从列表里摘掉。 */
    private void beatClients(List<SseEmitter> clients) {
        if (clients.isEmpty()) {
            return;
        }
        List<SseEmitter> alive = new ArrayList<>(clients.size());
        for (SseEmitter emitter : clients) {
            if (sendTo(emitter, "heartbeat", java.util.Map.of("ts", System.currentTimeMillis()))) {
                alive.add(emitter);
            } else {
                // 发不出去 = 对端已断开（关页面/刷新）。
                // 必须 complete 一次：SseEmitter 只有走完 complete / completeWithError / 超时
                // 三种终点之一，才会触发 onCompletion / onError，而连接名额的释放正是挂在
                // 那些回调上的。只从列表摘掉而不 complete，Redis 里的 sse:conn 计数就永远不减，
                // 累计到上限（20）后所有新连接一律 429 —— 症状是「同时打开的事件流过多」，
                // 而用户其实一个都没开。emitter 的 timeout 传的是 0（永不超时），
                // 因此也不存在「靠超时兜底」这条路。
                completeQuiet(emitter);
            }
        }
        clients.clear();
        clients.addAll(alive);
    }

    private Channel channel(Long groupId) {
        return channels.computeIfAbsent(groupId, k -> new Channel());
    }

    /**
     * 接入一个新客户端：先把当前正在进行的调度过程回放给它，再继续实时推送。
     *
     * <p>回放的是「本次调度已发生的事情」而不是全部历史：用户刷新页面后，
     * 历史消息会由前端重新拉取，这里只需要把「正在干什么」接上，避免出现「刷新后一片空白」。
     */
    public synchronized void attach(Long groupId, SseEmitter emitter) {
        ensureHeartbeat();
        Channel channel = channel(groupId);
        for (Event event : channel.log) {
            if (!sendTo(emitter, event.name(), event.data())) {
                completeQuiet(emitter);
                return;
            }
        }
        channel.clients.add(emitter);
    }

    /**
     * 摘掉该群下的一个客户端（连接关闭 / 超时 / 出错时调用）。
     *
     * <p>必须先摘下再 {@code complete()}：{@code onCompletion} 回调自身也会调到这里，
     * 若先 complete 再摘，回调里那次 detach 会与本次并发改 {@code clients} 列表。
     * 用 {@link java.util.List#remove}（按身份比较）而不是按下标删——
     * 列表长度随时在变，下标是错的锚点。
     */
    public synchronized void detach(Long groupId, SseEmitter emitter) {
        Channel channel = channels.get(groupId);
        if (channel == null) {
            return;
        }
        channel.clients.remove(emitter);
    }

    /** 记录事件并广播给该群所有存活客户端。 */
    public synchronized void publish(Long groupId, String name, Object data) {
        Channel channel = channel(groupId);
        channel.log.add(new Event(name, data));
        if (channel.log.size() > MAX_LOG_EVENTS) {
            channel.log.subList(0, channel.log.size() - MAX_LOG_EVENTS).clear();
        }
        List<SseEmitter> alive = new ArrayList<>(channel.clients.size());
        for (SseEmitter emitter : channel.clients) {
            if (sendTo(emitter, name, data)) {
                alive.add(emitter);
            } else {
                // 同 beatClients：摘掉之前必须 complete，否则名额释放回调不会触发
                completeQuiet(emitter);
            }
        }
        channel.clients.clear();
        channel.clients.addAll(alive);
        // 再广播一份给全局订阅者（携带群 id，前端据此把状态落到侧栏对应那一行）
        broadcastGlobal(groupId, name, data);
    }

    /**
     * 把事件包一层「哪个群 + 事件名 + 数据」推给所有全局订阅者。
     *
     * <p>为什么包一层而不是原样转发：全局连接上同时流着多个群的事件，
     * 不标明来源的话前端无从判断这条状态该落到侧栏哪一行。
     *
     * <p>顺带做一次存活清理：发失败的连接（页面关闭/刷新）会被摘掉。
     * <b>但摘掉时必须同时 {@code complete()} 一次</b>——这里的清理与
     * {@code onCompletion} 回调是<b>互补</b>而非「不必等它」的关系：
     * 回调负责归还连接名额，不发 complete 就等于把名额永久漏掉。
     */
    private void broadcastGlobal(Long groupId, String name, Object data) {
        if (globalClients.isEmpty()) {
            return;
        }
        // 只推给「这个群属于他」的连接。群归属查不到时按「不推送」处理（fail-closed）：
        // 宁可少推一条进度，也不要把别人的群标题/产物名泄露出去。
        Long ownerId = ownerOfGroup(groupId);
        Map<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("groupId", groupId);
        envelope.put("name", name);
        envelope.put("data", data);
        List<SseEmitter> alive = new ArrayList<>(globalClients.size());
        globalClients.forEach((emitter, userId) -> {
            if (ownerId != null && ownerId.equals(userId)) {
                if (sendTo(emitter, "team-event", envelope)) {
                    alive.add(emitter);
                } else {
                    // 与 beatClients 同理：发送失败说明对端已断开，必须 complete 一次
                    // 才会触发 onCompletion / onError，进而归还连接名额。
                    completeQuiet(emitter);
                }
            } else {
                // 不是他的群：连接依然保留（其它群的事件还要推给他）
                alive.add(emitter);
            }
        });
        globalClients.keySet().retainAll(alive);
    }

    /**
     * 查群归属人（供全局推送过滤）。
     *
     * <p>直接查库而不是缓存：群数量少、事件频率也不高，而缓存会带来
     * 「群转让/删除后权限不生效」的一致性问题。查不到返回 null（按不推送处理）。
     */
    private Long ownerOfGroup(Long groupId) {
        try {
            var group = teamGroupMapper.selectById(groupId);
            return group == null ? null : group.getUserId();
        } catch (Exception e) {
            log.debug("查询群 {} 归属人失败，本条全局事件不推送: {}", groupId, e.getMessage());
            return null;
        }
    }

    /**
     * 接入一个全局客户端（一次覆盖所有群）。
     *
     * <p>不复用群内回放日志：那里面装的是「某个群正在进行的这一轮过程」，
     * 全量回放给一个只想看侧栏进度的连接毫无意义。前端连上后自行重拉群列表拿当前状态，
     * 之后靠这里推的增量维持实时。
     */
    public synchronized void attachGlobal(SseEmitter emitter, Long userId) {
        ensureHeartbeat();
        globalClients.put(emitter, userId);
    }

    /** 摘掉一个全局客户端（连接关闭/出错时调用；publish 兜底时也会顺带清理）。 */
    public synchronized void detachGlobal(SseEmitter emitter) {
        globalClients.remove(emitter);
    }

    /**
     * 一轮调度结束时清空回放日志（下一轮用户消息重新开始记录）。
     *
     * <p>「是否正在跑」由 {@code TeamCoordinator} 统一持有，这里不重复维护：
     * 两处各存一份状态，迟早会出现「hub 说在跑、coordinator 说没跑」的不一致。
     * hub 只负责「事件怎么送到客户端」这一件事。
     */
    public synchronized void clearBacklog(Long groupId) {
        Channel channel = channels.get(groupId);
        if (channel != null) {
            channel.log.clear();
        }
    }

    /**
     * 结束该群全部客户端连接。
     *
     * <p>只在服务关闭或群被删除时调用，正常调度结束**不**关连接：
     * 用户可能一直开着页面，等着下一条消息的推送。
     */
    public synchronized void closeAll(Long groupId) {
        Channel channel = channels.remove(groupId);
        if (channel == null) {
            return;
        }
        for (SseEmitter emitter : channel.clients) {
            completeQuiet(emitter);
        }
        channel.clients.clear();
        channel.log.clear();
    }

    private static boolean sendTo(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
            return true;
        } catch (Exception e) {
            // 客户端已断开（页面关闭/刷新）：移除即可，后台调度不受影响
            return false;
        }
    }

    private static void completeQuiet(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 已完成/已断开：无需处理
        }
    }
}
