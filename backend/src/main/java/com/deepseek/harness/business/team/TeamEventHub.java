package com.deepseek.harness.business.team;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
public class TeamEventHub {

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
    private final List<SseEmitter> globalClients = new ArrayList<>();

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
        Channel channel = channel(groupId);
        for (Event event : channel.log) {
            if (!sendTo(emitter, event.name(), event.data())) {
                completeQuiet(emitter);
                return;
            }
        }
        channel.clients.add(emitter);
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
     * <p>顺带做一次存活清理：发失败的连接（页面关闭/刷新）直接从列表摘掉，
     * 不必等 onCompletion 回调——它与 publish 存在时序竞争。
     */
    private void broadcastGlobal(Long groupId, String name, Object data) {
        if (globalClients.isEmpty()) {
            return;
        }
        Map<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("groupId", groupId);
        envelope.put("name", name);
        envelope.put("data", data);
        List<SseEmitter> alive = new ArrayList<>(globalClients.size());
        for (SseEmitter emitter : globalClients) {
            if (sendTo(emitter, "team-event", envelope)) {
                alive.add(emitter);
            }
        }
        globalClients.clear();
        globalClients.addAll(alive);
    }

    /**
     * 接入一个全局客户端（一次覆盖所有群）。
     *
     * <p>不复用群内回放日志：那里面装的是「某个群正在进行的这一轮过程」，
     * 全量回放给一个只想看侧栏进度的连接毫无意义。前端连上后自行重拉群列表拿当前状态，
     * 之后靠这里推的增量维持实时。
     */
    public synchronized void attachGlobal(SseEmitter emitter) {
        globalClients.add(emitter);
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
