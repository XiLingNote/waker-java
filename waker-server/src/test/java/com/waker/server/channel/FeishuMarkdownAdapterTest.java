package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.json.JsonUtils;
import com.waker.server.channel.feishu.FeishuMarkdownAdapter;
import java.util.List;
import org.junit.jupiter.api.Test;

class FeishuMarkdownAdapterTest {

    @Test
    void extractsLeadingHeadingAsCardTitleAndBuildsInteractiveCardJson() throws Exception {
        String markdown = "# SRE Incident Brief\n\n- Service: **billing-api**\n- Status: `degraded`";
        List<String> cards = FeishuMarkdownAdapter.toInteractiveCardChunks(markdown, null);

        assertEquals(1, cards.size());
        JsonNode card = JsonUtils.readTree(cards.getFirst());
        assertTrue(card.path("config").path("wide_screen_mode").asBoolean());
        assertEquals(
                "SRE Incident Brief",
                card.path("header").path("title").path("content").asText());
        assertEquals("markdown", card.path("elements").get(0).path("tag").asText());
        String body = card.path("elements").get(0).path("content").asText();
        assertFalse(body.contains("# SRE Incident Brief"));
        assertTrue(body.contains("billing-api"));
    }

    @Test
    void explicitTitleOverridesHeadingAndDefaultsToWaker() {
        FeishuMarkdownAdapter.TitleAndBody explicit =
                FeishuMarkdownAdapter.extractTitleAndBody("# Heading\nBody", "Custom Title");
        assertEquals("Custom Title", explicit.title());
        assertEquals("# Heading\nBody", explicit.body());

        FeishuMarkdownAdapter.TitleAndBody fallback = FeishuMarkdownAdapter.extractTitleAndBody("Plain body text", "");
        assertEquals("Waker", fallback.title());
        assertEquals("Plain body text", fallback.body());
    }

    @Test
    void splitsLongMarkdownIntoNumberedCardChunks() throws Exception {
        StringBuilder longText = new StringBuilder("# Weekly Report\n");
        for (int i = 0; i < 20; i++) {
            longText.append("Line ")
                    .append(i)
                    .append(": ")
                    .append("a".repeat(30))
                    .append('\n');
        }

        List<String> cards = FeishuMarkdownAdapter.toInteractiveCardChunks(longText.toString(), null, 250);
        assertTrue(cards.size() >= 3);

        JsonNode first = JsonUtils.readTree(cards.getFirst());
        assertEquals(
                "Weekly Report (1/" + cards.size() + ")",
                first.path("header").path("title").path("content").asText());

        JsonNode last = JsonUtils.readTree(cards.getLast());
        assertEquals(
                "Weekly Report (" + cards.size() + "/" + cards.size() + ")",
                last.path("header").path("title").path("content").asText());
    }

    @Test
    void convertsMarkdownToPlainTextAndValidTextPayloadJson() throws Exception {
        String plain = FeishuMarkdownAdapter.toPlainText("## Summary\nSee [Runbook](https://example.com) and **ok**.");
        assertEquals("Summary\nSee Runbook (https://example.com) and ok.", plain);

        String json = FeishuMarkdownAdapter.toPlainTextContentJson(plain);
        JsonNode node = JsonUtils.readTree(json);
        assertEquals(plain, node.path("text").asText());
    }
}
