package com.waker.runtime.agent;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free accumulator attached to {@link io.agentscope.core.agent.RuntimeContext} during a single
 * agent invocation to aggregate per-LLM-call token usage across streaming and multi-step tool loops.
 */
public final class RunUsageAccumulator {

    private final AtomicLong inputTokens = new AtomicLong(0L);
    private final AtomicLong outputTokens = new AtomicLong(0L);
    private final AtomicLong cachedTokens = new AtomicLong(0L);
    private final AtomicLong totalTokens = new AtomicLong(0L);
    private final AtomicLong lastContextTokens = new AtomicLong(0L);
    private final AtomicInteger llmCalls = new AtomicInteger(0);
    private final AtomicBoolean anyEstimated = new AtomicBoolean(false);
    private final AtomicBoolean anyProviderReported = new AtomicBoolean(false);
    private final AtomicBoolean persisted = new AtomicBoolean(false);
    private final AtomicReference<String> lastModelName = new AtomicReference<>(null);

    public void recordLlmCall(
            String modelName,
            long callInputTokens,
            long callOutputTokens,
            long callCachedTokens,
            long callTotalTokens,
            boolean estimated) {
        if (modelName != null && !modelName.isBlank()) {
            lastModelName.set(modelName.trim());
        }
        long safeInput = Math.max(0L, callInputTokens);
        long safeOutput = Math.max(0L, callOutputTokens);
        long safeCached = Math.max(0L, Math.min(callCachedTokens, safeInput > 0 ? safeInput : callCachedTokens));
        long safeTotal = callTotalTokens > 0L ? callTotalTokens : (safeInput + safeOutput);

        inputTokens.addAndGet(safeInput);
        outputTokens.addAndGet(safeOutput);
        cachedTokens.addAndGet(safeCached);
        totalTokens.addAndGet(safeTotal);
        if (safeInput > 0L) {
            lastContextTokens.set(safeInput);
        }
        llmCalls.incrementAndGet();
        if (estimated) {
            anyEstimated.set(true);
        } else {
            anyProviderReported.set(true);
        }
    }

    public boolean markPersisted() {
        return persisted.compareAndSet(false, true);
    }

    public boolean isPersisted() {
        return persisted.get();
    }

    public long inputTokens() {
        return inputTokens.get();
    }

    public long outputTokens() {
        return outputTokens.get();
    }

    public long cachedTokens() {
        return cachedTokens.get();
    }

    public long totalTokens() {
        long t = totalTokens.get();
        return t > 0L ? t : inputTokens.get() + outputTokens.get();
    }

    public long lastContextTokens() {
        long ctx = lastContextTokens.get();
        return ctx > 0L ? ctx : inputTokens.get();
    }

    public int llmCalls() {
        return llmCalls.get();
    }

    /**
     * Returns {@code true} when any call used fallback estimation (or no provider-reported counts were observed).
     */
    public boolean isEstimated() {
        return anyEstimated.get() || !anyProviderReported.get();
    }

    public String lastModelName() {
        return lastModelName.get();
    }

    /**
     * Estimates token count for a list of AgentScope messages (handles CJK and ASCII text cleanly).
     */
    public static long estimateTokensForMessages(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (Msg msg : messages) {
            if (msg == null) {
                continue;
            }
            total += 4L; // per-message framing overhead
            total += estimateTokensForBlocks(msg.getContent());
        }
        return total;
    }

    public static long estimateTokensForBlocks(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock tb) {
                total += estimateTokensForText(tb.getText());
            } else if (block instanceof ThinkingBlock th) {
                total += estimateTokensForText(th.getThinking());
            } else if (block instanceof ToolUseBlock tu) {
                total += estimateTokensForText(tu.getName());
                if (tu.getContent() != null) {
                    total += estimateTokensForText(tu.getContent());
                } else if (tu.getInput() != null && !tu.getInput().isEmpty()) {
                    total += estimateTokensForText(tu.getInput().toString());
                }
            } else if (block != null) {
                total += estimateTokensForText(block.toString());
            }
        }
        return total;
    }

    /**
     * Weighted character-based estimator: ~1.5 CJK chars/token and ~4 ASCII chars/token.
     */
    public static long estimateTokensForText(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        long cjkChars = 0L;
        long otherChars = 0L;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isCjkOrWide(ch)) {
                cjkChars++;
            } else {
                otherChars++;
            }
        }
        double estimated = (cjkChars / 1.5d) + (otherChars / 4.0d);
        return Math.max(1L, (long) Math.ceil(estimated));
    }

    private static boolean isCjkOrWide(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.HIRAGANA
                || block == Character.UnicodeBlock.KATAKANA
                || block == Character.UnicodeBlock.HANGUL_SYLLABLES
                || block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
    }
}
