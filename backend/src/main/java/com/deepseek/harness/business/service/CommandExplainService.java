package com.deepseek.harness.business.service;

import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 命令解释服务：让当前生效模型解释一条 Shell 命令的功能与风险。
 *
 * <p>供工具卡「查看完整命令」弹窗中的「AI 解释该命令」使用，独立于对话流，
 * 不落库、不参与会话上下文，仅做一次性说明（不开工具、不执行命令）。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CommandExplainService {

    /** 解释风格提示：简洁中文、说明作用/关键部分/风险/场景，危险命令必须明确警告。 */
    private static final String SYSTEM_PROMPT = "你是终端命令解释助手。用户会发来一条将在其工作区中执行的 Shell 命令，请用中文解释这条命令：\n"
            + "1. 它的作用与目的；\n"
            + "2. 关键部分（命令名、参数、管道、重定向、通配符等）分别做什么；\n"
            + "3. 可能的影响或风险（尤其是删除、覆盖、格式化、下载并执行等危险操作，必须给出明确警告）；\n"
            + "4. 典型使用场景。\n"
            + "回答简洁清晰，可少量使用 markdown（列表、代码片段）辅助阅读；只做解释，不要执行该命令。";

    private final ProviderService providerService;
    private final DeepSeekClient deepSeekClient;

    /** 调用模型解释命令，返回解释文本。 */
    public String explain(String command) {
        if (command == null || command.isBlank()) {
            throw new BizException(400, "待解释的命令不能为空");
        }
        String commandText = command.trim();
        // 解释属于轻量辅助功能：强制关闭深度思考以降低首字延迟与开销（reasoner 类模型不受此参数影响）
        DeepSeekClient.Endpoint base = providerService.resolveEndpoint();
        DeepSeekClient.Endpoint endpoint = new DeepSeekClient.Endpoint(
                base.baseUrl(), base.apiKey(), base.model(), false, base.timeoutSeconds(), base.idleTimeoutSeconds());

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        messages.add(Map.of("role", "user", "content", "请解释以下命令：\n```\n" + commandText + "\n```"));

        StringBuilder out = new StringBuilder();
        deepSeekClient.streamChat(
                endpoint,
                messages,
                null,
                delta -> {
                    if (delta.content() != null) {
                        out.append(delta.content());
                    }
                },
                ignored -> {},
                ignored -> {},
                null);
        String result = out.toString().trim();
        return result.isEmpty() ? "（模型未返回解释内容）" : result;
    }
}
