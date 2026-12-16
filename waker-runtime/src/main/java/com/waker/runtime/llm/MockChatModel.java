package com.waker.runtime.llm;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.Locale;
import reactor.core.publisher.Flux;

/**
 * Deterministic in-process mock {@link Model} enabling zero-credential onboarding demos of AG-UI streaming dialogue,
 * proactive signal relevance scoring, and Markdown briefing generation when {@code LLM_MOCK_ENABLED=true}.
 */
public final class MockChatModel implements Model {

    private final String modelName;

    public MockChatModel(String modelName) {
        this.modelName = (modelName == null || modelName.isBlank()) ? "mock-demo-model" : modelName.trim();
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        String systemPrompt = extractCombinedText(messages, MsgRole.SYSTEM);
        String latestUserPrompt = extractLatestUserText(messages);

        if (isRelevanceScoringPrompt(systemPrompt, latestUserPrompt)) {
            String json =
                    "{\"score\":0.88,\"decision\":\"trigger\",\"urgency\":\"normal\",\"reason\":\"[Mock LLM] Demo mode auto-triggered signal digest\"}";
            return Flux.just(singleTextChunk(json, "stop", 48, 28));
        }

        if (isDigestBriefingPrompt(latestUserPrompt)) {
            String snippet = summarizeSnippet(latestUserPrompt, 160);
            String briefing =
                    """
                    ### [Mock LLM 演示简报] 主动信号巡检摘要

                    - **信号概览**：%s
                    - **影响评估**：当前实例运行于零密钥演示模式（`LLM_MOCK_ENABLED=true`），已验证主动信号抓取、去重、相关性门控与简报入库闭环。
                    - **建议动作**：在 `.env` 中填入真实 OpenAI 兼容 `LLM_BASE_URL` 与 `LLM_API_KEY` 并将 `LLM_MOCK_ENABLED=false` 后重启，即可切换真实大模型分析。
                    """
                            .formatted(snippet)
                            .trim();
            return Flux.just(singleTextChunk(briefing, "stop", 96, 84));
        }

        String echoed = summarizeSnippet(latestUserPrompt, 200);
        String part1 = "**[Mock LLM 演示模式]** 已收到您的消息：\n> " + (echoed.isEmpty() ? "(空消息)" : echoed) + "\n\n";
        String part2 = "当前服务未连接外部大模型网关（`LLM_MOCK_ENABLED=true`），AG-UI 流式对话、会话持久化与主动简报链路均已就绪。"
                + "如需接入真实模型，请在 `.env` 中配置 `LLM_BASE_URL`、`LLM_API_KEY` 与 `LLM_DEFAULT_MODEL`，并将 `LLM_MOCK_ENABLED` 设为 `false`。";

        return Flux.just(
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(part1).build()))
                        .build(),
                singleTextChunk(part2, "stop", 64, 72));
    }

    private static ChatResponse singleTextChunk(String text, String finishReason, int inputTokens, int outputTokens) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .finishReason(finishReason)
                .usage(new ChatUsage(inputTokens, outputTokens, 0, 0.01))
                .build();
    }

    private static boolean isRelevanceScoringPrompt(String systemPrompt, String userPrompt) {
        String combined = (systemPrompt + "\n" + userPrompt).toLowerCase(Locale.ROOT);
        return combined.contains("proactive signal relevance classifier")
                || (combined.contains("\"decision\"") && combined.contains("trigger|skip"));
    }

    private static boolean isDigestBriefingPrompt(String userPrompt) {
        String lower = userPrompt.toLowerCase(Locale.ROOT);
        return lower.contains("actionable markdown briefing")
                || (lower.contains("relevance score:") && lower.contains("signal"));
    }

    private static String extractCombinedText(List<Msg> messages, MsgRole role) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Msg msg : messages) {
            if (msg != null && msg.getRole() == role && msg.getTextContent() != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(msg.getTextContent());
            }
        }
        return sb.toString();
    }

    private static String extractLatestUserText(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg != null && msg.getRole() == MsgRole.USER && msg.getTextContent() != null) {
                return msg.getTextContent().trim();
            }
        }
        Msg last = messages.get(messages.size() - 1);
        return last != null && last.getTextContent() != null
                ? last.getTextContent().trim()
                : "";
    }

    private static String summarizeSnippet(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String singleLine = raw.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= maxChars) {
            return singleLine;
        }
        return singleLine.substring(0, maxChars) + "...";
    }
}
