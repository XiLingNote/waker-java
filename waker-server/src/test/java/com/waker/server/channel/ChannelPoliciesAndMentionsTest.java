package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.server.channel.dingtalk.DingTalkMarkdownAdapter;
import com.waker.server.channel.policy.ChannelAllowedUsers;
import com.waker.server.channel.policy.ChannelCommands;
import com.waker.server.channel.policy.ChannelDedupeStore;
import com.waker.server.channel.policy.EmployeeMentionResolver;
import com.waker.server.channel.wechat.WechatCrypto;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ChannelPoliciesAndMentionsTest {

    @Test
    void extractsConnectCodesCommandsAndDigestMarkers() {
        assertEquals(
                "abc123", ChannelCommands.extractConnectCode("/connect abc123").orElseThrow());
        assertEquals(
                "xyz789",
                ChannelCommands.extractConnectCode("@WakerBot /connect xyz789").orElseThrow());
        assertEquals(
                "tok999",
                ChannelCommands.extractConnectCode("<@U123> @bot /connect tok999")
                        .orElseThrow());
        assertTrue(ChannelCommands.extractConnectCode("/connect").isEmpty());

        assertEquals("/new", ChannelCommands.stripLeadingMentions("@bot /new"));
        assertEquals(" /new", ChannelCommands.stripLeadingMentions(" /new"));
        assertTrue(ChannelCommands.isKnownCommand("/status"));
        assertTrue(ChannelCommands.isKnownCommand("/employees"));
        assertTrue(ChannelCommands.isKnownCommand("/employee ops-oncall"));
        assertEquals("ops-oncall", ChannelCommands.commandArgument("/employee ops-oncall"));
        assertFalse(ChannelCommands.isKnownCommand("hello /new"));

        assertEquals(
                "dig-42",
                ChannelCommands.extractDigestMarker("请继续处理 [digest:dig-42]").orElseThrow());
        assertEquals(
                "proactive:p1:e1",
                ChannelCommands.extractSessionMarker("[session:proactive:p1:e1] check")
                        .orElseThrow());
    }

    @Test
    void deduplicatesMessageIdsWithinTtlAndAppliesFailClosedAllowlist() {
        ChannelDedupeStore store = new ChannelDedupeStore(Duration.ofMinutes(5));
        assertTrue(store.tryClaim("dingtalk", "msg-1"));
        assertFalse(store.tryClaim("dingtalk", "msg-1"));
        assertTrue(store.tryClaim("wechat", "msg-1"));
        assertTrue(store.tryClaim("dingtalk", "msg-2"));

        ChannelAllowedUsers open = ChannelAllowedUsers.parse(null);
        assertFalse(open.isRestricted());
        assertTrue(open.isAllowed("anyone"));

        ChannelAllowedUsers configured = ChannelAllowedUsers.parse("staff-1, staff-2");
        assertTrue(configured.isRestricted());
        assertTrue(configured.isAllowed("staff-1"));
        assertTrue(configured.isAllowed("staff-2"));
        assertFalse(configured.isAllowed("staff-3"));

        ChannelAllowedUsers invalidOnly = ChannelAllowedUsers.parse(List.of(Boolean.TRUE));
        assertTrue(invalidOnly.isRestricted());
        assertFalse(invalidOnly.isAllowed("staff-1"));
    }

    @Test
    void adaptsMarkdownAndValidatesWechatCryptoAndOrigins() {
        String md =
                """
                Check `foo` here:
                ```java
                int x = 1;
                ```
                | Name | Value |
                | --- | --- |
                | A | 10 |
                ---
                """;
        String adapted = DingTalkMarkdownAdapter.adapt(md);
        assertTrue(adapted.contains("**foo**"));
        assertTrue(adapted.contains("> **java**\n> int x = 1;"));
        assertTrue(adapted.contains("> **Name**: A"));
        assertTrue(adapted.contains("> **Value**: 10"));
        assertTrue(adapted.contains("───────────"));

        byte[] key = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        byte[] plain = "hello wechat ilink media".getBytes(StandardCharsets.UTF_8);
        byte[] cipher = WechatCrypto.encryptAes128Ecb(plain, key);
        assertEquals(WechatCrypto.encryptedSize(plain.length), cipher.length);
        assertArrayEquals(plain, WechatCrypto.decryptAes128Ecb(cipher, key));

        assertEquals(
                "https://ilinkai.weixin.qq.com",
                WechatQrLoginManager.validateWechatApiOrigin("https://ilinkai.weixin.qq.com/"));
        assertThrows(
                IllegalArgumentException.class,
                () -> WechatQrLoginManager.validateWechatApiOrigin("https://evil.example.com"));
        assertThrows(
                IllegalArgumentException.class,
                () -> WechatQrLoginManager.validateWechatApiOrigin("http://ilinkai.weixin.qq.com"));
    }

    @Test
    void resolvesEmployeeMentionsByIdNamePrefixBotAliasDisabledAndUnknown() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("cn-analyst")
                .name("技术调研分析师")
                .role("Tech Analyst")
                .enabled(true)
                .build());
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("retired-bot")
                .name("Retired Bot")
                .role("Legacy")
                .enabled(false)
                .build());

        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("en-multiword")
                .name("Ops On-Call Helper")
                .role("Multi-word EN Helper")
                .enabled(true)
                .build());

        Set<String> aliases = EmployeeMentionResolver.DEFAULT_BOT_ALIASES;

        // 1. Direct @employeeId
        var r1 = EmployeeMentionResolver.resolve("@ops-oncall 排查内存", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r1.status());
        assertEquals("ops-oncall", r1.employee().employeeId());
        assertEquals("排查内存", r1.remainingText());

        // 2. Bot alias followed by @employeeId
        var r2 = EmployeeMentionResolver.resolve("@WakerBot @research-analyst 分析竞品", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r2.status());
        assertEquals("research-analyst", r2.employee().employeeId());
        assertEquals("分析竞品", r2.remainingText());

        // 3. Multi-word employee name & default localized Chinese employee name
        var r3 = EmployeeMentionResolver.resolve("@Ops On-Call Helper: 检查集群状态", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r3.status());
        assertEquals("en-multiword", r3.employee().employeeId());
        assertEquals("检查集群状态", r3.remainingText());

        var r3Zh = EmployeeMentionResolver.resolve("@运维值守专员: 检查集群状态", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r3Zh.status());
        assertEquals("ops-oncall", r3Zh.employee().employeeId());
        assertEquals("检查集群状态", r3Zh.remainingText());

        // 4. Chinese employee name
        var r4 = EmployeeMentionResolver.resolve("@技术调研分析师 总结趋势", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r4.status());
        assertEquals("cn-analyst", r4.employee().employeeId());
        assertEquals("总结趋势", r4.remainingText());

        // 5. Inline mention
        var r5 = EmployeeMentionResolver.resolve("麻烦 @ops-oncall 看下日志", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.MATCHED, r5.status());
        assertEquals("ops-oncall", r5.employee().employeeId());
        assertEquals("麻烦 看下日志", r5.remainingText());

        // 6. Email address must not be misread as @mention
        var r6 = EmployeeMentionResolver.resolve("请联系 alice@example.com 确认", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.NO_MENTION, r6.status());
        assertEquals("请联系 alice@example.com 确认", r6.remainingText());

        // 7. Pure @bot falls back cleanly to NO_MENTION
        var r7 = EmployeeMentionResolver.resolve("@bot 今天有什么异常？", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.NO_MENTION, r7.status());
        assertEquals("今天有什么异常？", r7.remainingText());

        // 8. Disabled employee
        var r8 = EmployeeMentionResolver.resolve("@retired-bot 做件事", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.DISABLED_EMPLOYEE, r8.status());
        assertEquals("retired-bot", r8.employee().employeeId());

        // 9. Unknown employee
        var r9 = EmployeeMentionResolver.resolve("@nobody-here 帮我查下", registry, aliases);
        assertEquals(EmployeeMentionResolver.Status.UNKNOWN_EMPLOYEE, r9.status());
        assertEquals("nobody-here", r9.targetMention());
        assertEquals("帮我查下", r9.remainingText());
    }
}
