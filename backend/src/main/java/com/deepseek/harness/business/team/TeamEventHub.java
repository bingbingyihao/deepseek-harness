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
