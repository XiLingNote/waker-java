package com.waker.runtime.signal;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.storage.signal.SignalSourceRecord;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * SSRF-hardened virtual-thread-safe HTTP {@link SignalFetcher} supporting {@code rss}, {@code git},
 * and {@code web_diff} signal sources. All initial URLs and HTTP redirects are verified against
 * {@link UrlSafetyValidator}.
 */
public class SafeHttpSignalFetcher implements SignalFetcher {

    private static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final int DEFAULT_MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private static final Pattern SCRIPT_BLOCK = Pattern.compile("(?is)<script\\b[^>]*>.*?</script>");
    private static final Pattern STYLE_BLOCK = Pattern.compile("(?is)<style\\b[^>]*>.*?</style>");
    private static final Pattern NOSCRIPT_BLOCK = Pattern.compile("(?is)<noscript\\b[^>]*>.*?</noscript>");
    private static final Pattern HTML_COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final UrlSafetyValidator urlSafetyValidator;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final int maxBodyBytes;
    private final int maxRedirects;

    public SafeHttpSignalFetcher(UrlSafetyValidator urlSafetyValidator) {
        this(
                urlSafetyValidator,
                HttpClient.newBuilder()
                        .connectTimeout(DEFAULT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                DEFAULT_TIMEOUT,
                DEFAULT_MAX_BODY_BYTES,
                DEFAULT_MAX_REDIRECTS);
    }

    public SafeHttpSignalFetcher(
            UrlSafetyValidator urlSafetyValidator,
            HttpClient httpClient,
            Duration requestTimeout,
            int maxBodyBytes,
            int maxRedirects) {
        this.urlSafetyValidator = Objects.requireNonNull(urlSafetyValidator, "urlSafetyValidator must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        this.maxBodyBytes = Math.max(1024, maxBodyBytes);
        this.maxRedirects = Math.max(0, maxRedirects);
    }

    @Override
    public SignalFetchResult fetch(SignalSourceRecord source) {
        Objects.requireNonNull(source, "source must not be null");
        String type =
                source.sourceType() == null ? "" : source.sourceType().trim().toLowerCase(Locale.ROOT);
        if ("webhook".equals(type)) {
            return SignalFetchResult.empty(source.lastFingerprint());
        }

        String body = fetchUrlText(source.endpointUrl());
        return switch (type) {
            case "rss" -> new SignalFetchResult(parseRssOrAtom(body), source.lastFingerprint());
            case "git" -> new SignalFetchResult(parseGitFeedOrJson(body), source.lastFingerprint());
            case "web_diff" -> evaluateWebDiff(source, body);
            default -> throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported source_type: " + type);
        };
    }

    private String fetchUrlText(String initialUrl) {
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= maxRedirects; hop++) {
            URI safeUri = urlSafetyValidator.validatePublicHttpUrl(currentUrl);
            HttpRequest request = HttpRequest.newBuilder(safeUri)
                    .GET()
                    .timeout(requestTimeout)
                    .header("User-Agent", "WakerSignalWatcher/1.0")
                    .header(
                            "Accept",
                            "application/rss+xml, application/atom+xml, application/xml, application/json, text/html, text/plain, */*")
                    .build();
            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new WakerException(
                        ErrorCode.UPSTREAM_TIMEOUT, "Signal fetch interrupted for URL: " + safeUri, ex);
            } catch (IOException ex) {
                throw new WakerException(
                        ErrorCode.UPSTREAM_ERROR, "Failed to fetch signal source: " + ex.getMessage(), ex);
            }

            int status = response.statusCode();
            if (isRedirect(status)) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR, "Redirect response missing Location header: " + status);
                }
                if (hop == maxRedirects) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR, "Exceeded maximum HTTP redirects (" + maxRedirects + ")");
                }
                currentUrl = safeUri.resolve(location.trim()).toString();
                continue;
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Upstream signal source returned HTTP " + status);
            }

            return readLimitedUtf8(response.body(), maxBodyBytes);
        }
        throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Exceeded maximum HTTP redirects");
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String readLimitedUtf8(InputStream in, int maxBytes) {
        if (in == null) {
            return "";
        }
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR,
                            "Signal response body exceeds max limit of " + maxBytes + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to read signal response body", ex);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    public static List<SignalItem> parseRssOrAtom(String xml) {
        if (xml == null || xml.isBlank()) {
            return List.of();
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setNamespaceAware(true);

            DocumentBuilder builder = dbf.newDocumentBuilder();
            Document doc = builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            List<SignalItem> items = new ArrayList<>();

            // RSS 2.0 <item>
            NodeList rssItems = doc.getElementsByTagName("item");
            for (int i = 0; i < rssItems.getLength(); i++) {
                if (rssItems.item(i) instanceof Element el) {
                    String title = childText(el, "title");
                    String link = childText(el, "link");
                    String content = firstNonBlank(childText(el, "encoded"), childText(el, "description"));
                    String guid = firstNonBlank(childText(el, "guid"), link, title);
                    Instant publishedAt = parseInstantFlexible(childText(el, "pubDate"));
                    items.add(new SignalItem(
                            title, link, stripHtmlLightweight(content), guid, publishedAt, Map.of("format", "rss")));
                }
            }

            // Atom 1.0 <entry>
            if (items.isEmpty()) {
                NodeList atomEntries = doc.getElementsByTagNameNS("*", "entry");
                if (atomEntries.getLength() == 0) {
                    atomEntries = doc.getElementsByTagName("entry");
                }
                for (int i = 0; i < atomEntries.getLength(); i++) {
                    if (atomEntries.item(i) instanceof Element el) {
                        String title = childText(el, "title");
                        String link = extractAtomLink(el);
                        String content = firstNonBlank(childText(el, "content"), childText(el, "summary"));
                        String id = firstNonBlank(childText(el, "id"), link, title);
                        Instant publishedAt = parseInstantFlexible(
                                firstNonBlank(childText(el, "updated"), childText(el, "published")));
                        items.add(new SignalItem(
                                title, link, stripHtmlLightweight(content), id, publishedAt, Map.of("format", "atom")));
                    }
                }
            }
            return List.copyOf(items);
        } catch (WakerException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to parse RSS/Atom feed: " + ex.getMessage(), ex);
        }
    }

    public static List<SignalItem> parseGitFeedOrJson(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("<")) {
            return parseRssOrAtom(trimmed);
        }
        try {
            JsonNode root = JsonUtils.readTree(trimmed);
            JsonNode arrayNode = resolveGitArrayNode(root);
            if (arrayNode == null || !arrayNode.isArray()) {
                return List.of();
            }
            List<SignalItem> items = new ArrayList<>();
            for (JsonNode entry : arrayNode) {
                if (!entry.isObject()) {
                    continue;
                }
                SignalItem parsed = parseGitEntryObject(entry);
                if (parsed != null) {
                    items.add(parsed);
                }
            }
            return List.copyOf(items);
        } catch (WakerException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to parse Git payload: " + ex.getMessage(), ex);
        }
    }

    private static JsonNode resolveGitArrayNode(JsonNode root) {
        if (root.isArray()) {
            return root;
        }
        if (root.isObject()) {
            for (String field : List.of("items", "commits", "releases", "data")) {
                JsonNode candidate = root.get(field);
                if (candidate != null && candidate.isArray()) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static SignalItem parseGitEntryObject(JsonNode entry) {
        // GitHub Commit object: { sha, html_url, commit: { message, author: { date } } }
        if (entry.has("commit") && entry.get("commit").isObject()) {
            JsonNode commit = entry.get("commit");
            String message = textField(commit, "message");
            String sha = textField(entry, "sha");
            String url = firstNonBlank(textField(entry, "html_url"), textField(entry, "url"));
            String title = firstLine(message);
            if (title.isBlank() && sha != null) {
                title = "Commit " + sha.substring(0, Math.min(8, sha.length()));
            }
            String dateStr = null;
            if (commit.has("author") && commit.get("author").isObject()) {
                dateStr = textField(commit.get("author"), "date");
            }
            if (dateStr == null
                    && commit.has("committer")
                    && commit.get("committer").isObject()) {
                dateStr = textField(commit.get("committer"), "date");
            }
            return new SignalItem(
                    title, url, message, sha, parseInstantFlexible(dateStr), Map.of("format", "git_commit"));
        }

        // GitHub Releases / GitLab Commits & Releases
        String externalId =
                firstNonBlank(textField(entry, "id"), textField(entry, "sha"), textField(entry, "tag_name"));
        String message = textField(entry, "message");
        String title = firstNonBlank(
                textField(entry, "name"), textField(entry, "title"), textField(entry, "tag_name"), firstLine(message));
        String url = firstNonBlank(textField(entry, "html_url"), textField(entry, "web_url"), textField(entry, "url"));
        String content = firstNonBlank(textField(entry, "body"), textField(entry, "description"), message, title);
        Instant publishedAt = parseInstantFlexible(firstNonBlank(
                textField(entry, "published_at"),
                textField(entry, "released_at"),
                textField(entry, "committed_date"),
                textField(entry, "created_at")));
        if (title == null && content == null && externalId == null) {
            return null;
        }
        return new SignalItem(title, url, content, externalId, publishedAt, Map.of("format", "git_json"));
    }

    public static SignalFetchResult evaluateWebDiff(SignalSourceRecord source, String rawHtmlOrText) {
        String normalizedText = normalizeWebText(rawHtmlOrText);
        String fingerprint = SignalItem.sha256Hex(normalizedText);
        if (source.lastFingerprint() != null && source.lastFingerprint().equals(fingerprint)) {
            return SignalFetchResult.empty(fingerprint);
        }
        String snippet = normalizedText.length() > 4000 ? normalizedText.substring(0, 4000) : normalizedText;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("format", "web_diff");
        meta.put("fingerprint", fingerprint);
        if (source.lastFingerprint() != null) {
            meta.put("previous_fingerprint", source.lastFingerprint());
        }
        SignalItem changeItem = new SignalItem(
                "[Web Changed] " + source.name(), source.endpointUrl(), snippet, fingerprint, Instant.now(), meta);
        return new SignalFetchResult(List.of(changeItem), fingerprint);
    }

    public static SignalItem parseWebhookPayload(byte[] rawBody, SignalSourceRecord source) {
        String text = rawBody == null ? "{}" : new String(rawBody, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            text = "{}";
        }
        JsonNode root;
        try {
            root = JsonUtils.readTree(text);
        } catch (WakerException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Webhook payload must be valid JSON", ex);
        }
        JsonNode target = (root.isArray() && !root.isEmpty()) ? root.get(0) : root;
        String title = firstNonBlank(
                textField(target, "title"),
                textField(target, "subject"),
                textField(target, "event"),
                textField(target, "type"),
                "Webhook event from " + source.name());
        String url = firstNonBlank(textField(target, "url"), textField(target, "html_url"), textField(target, "link"));
        String content = firstNonBlank(
                textField(target, "content"),
                textField(target, "message"),
                textField(target, "summary"),
                textField(target, "description"),
                textField(target, "text"),
                JsonUtils.toJson(target));
        String externalId =
                firstNonBlank(textField(target, "delivery_id"), textField(target, "event_id"), textField(target, "id"));
        Instant publishedAt = parseInstantFlexible(firstNonBlank(
                textField(target, "timestamp"), textField(target, "created_at"), textField(target, "occurred_at")));
        return new SignalItem(
                title, url, content, externalId, publishedAt, Map.of("format", "webhook", "raw_payload", text));
    }

    static String normalizeWebText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String withoutScripts = SCRIPT_BLOCK.matcher(raw).replaceAll(" ");
        String withoutStyles = STYLE_BLOCK.matcher(withoutScripts).replaceAll(" ");
        String withoutNoScript = NOSCRIPT_BLOCK.matcher(withoutStyles).replaceAll(" ");
        String withoutComments = HTML_COMMENT.matcher(withoutNoScript).replaceAll(" ");
        String stripped = HTML_TAG.matcher(withoutComments).replaceAll(" ");
        String decoded = decodeBasicHtmlEntities(stripped);
        return WHITESPACE.matcher(decoded).replaceAll(" ").trim();
    }

    private static String stripHtmlLightweight(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String stripped = HTML_TAG.matcher(raw).replaceAll(" ");
        return WHITESPACE
                .matcher(decodeBasicHtmlEntities(stripped))
                .replaceAll(" ")
                .trim();
    }

    private static String decodeBasicHtmlEntities(String input) {
        return input.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'");
    }

    private static String childText(Element parent, String localName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element childEl) {
                String name = childEl.getLocalName() != null ? childEl.getLocalName() : childEl.getNodeName();
                if (localName.equalsIgnoreCase(name)) {
                    String content = childEl.getTextContent();
                    if (content != null && !content.isBlank()) {
                        return content.trim();
                    }
                }
            }
        }
        return null;
    }

    private static String extractAtomLink(Element entry) {
        NodeList children = entry.getChildNodes();
        String fallbackHref = null;
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element childEl) {
                String name = childEl.getLocalName() != null ? childEl.getLocalName() : childEl.getNodeName();
                if ("link".equalsIgnoreCase(name)) {
                    String href = childEl.getAttribute("href");
                    if (href != null && !href.isBlank()) {
                        String rel = childEl.getAttribute("rel");
                        if (rel == null || rel.isBlank() || "alternate".equalsIgnoreCase(rel)) {
                            return href.trim();
                        }
                        if (fallbackHref == null) {
                            fallbackHref = href.trim();
                        }
                    } else if (childEl.getTextContent() != null
                            && !childEl.getTextContent().isBlank()) {
                        fallbackHref = childEl.getTextContent().trim();
                    }
                }
            }
        }
        return fallbackHref;
    }

    private static String textField(JsonNode obj, String field) {
        if (obj == null || !obj.has(field)) {
            return null;
        }
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        String text = node.isTextual() ? node.asText() : node.toString();
        return text.isBlank() ? null : text.trim();
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        int idx = text.indexOf('\n');
        return (idx >= 0 ? text.substring(0, idx) : text).trim();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private static Instant parseInstantFlexible(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (Exception ignored) {
            // fallback
        }
        try {
            return OffsetDateTime.parse(trimmed).toInstant();
        } catch (Exception ignored) {
            // fallback
        }
        try {
            return ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
        } catch (Exception ignored) {
            return null;
        }
    }
}
