package com.waker.sandbox.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Prevents SSRF attacks by restricting URLs to public http/https endpoints and blocking
 * loopback, private, link-local, metadata, CGNAT, ULA, IPv4-mapped/NAT64, obfuscated numeric IPs,
 * internal hostnames, and DNS-resolved private addresses.
 */
public final class UrlSafetyValidator {

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");
    private static final Set<String> BLOCKED_HOSTNAMES = Set.of(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback",
            "metadata.google.internal",
            "metadata");
    private static final Pattern STANDARD_IPV4_PATTERN =
            Pattern.compile("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern NUMERIC_OR_HEX_LABEL_PATTERN = Pattern.compile("^(\\d+|0[xX][0-9a-fA-F]+)$");

    private final Function<String, InetAddress[]> dnsResolver;

    public UrlSafetyValidator() {
        this(UrlSafetyValidator::defaultResolve);
    }

    public UrlSafetyValidator(Function<String, InetAddress[]> dnsResolver) {
        this.dnsResolver = dnsResolver;
    }

    public URI validatePublicHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid URL syntax: " + rawUrl, ex);
        }

        String scheme = uri.getScheme();
        if (scheme == null || !ALLOWED_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Only http and https URLs are allowed");
        }

        if (uri.getRawUserInfo() != null) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Userinfo in URL is not allowed");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            String rawAuthority = uri.getRawAuthority();
            if (rawAuthority != null && !rawAuthority.isBlank()) {
                if (rawAuthority.contains("@")) {
                    throw new WakerException(ErrorCode.FORBIDDEN, "Userinfo in URL is not allowed");
                }
                String cleanedAuthorityHost =
                        stripIpv6Brackets(stripPortFromAuthority(rawAuthority)).toLowerCase(Locale.ROOT);
                if (isBlockedHostname(cleanedAuthorityHost) || isObfuscatedNumericIpv4(cleanedAuthorityHost)) {
                    throw new WakerException(
                            ErrorCode.FORBIDDEN, "Non-standard or internal URL host is denied: " + rawAuthority);
                }
            }
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "URL host must not be blank");
        }
        if (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "URL port out of range: " + uri.getPort());
        }

        String cleanHost = stripIpv6Brackets(rawHost.trim());
        if (cleanHost.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "URL host must not be blank");
        }
        String normalizedHost = cleanHost.toLowerCase(Locale.ROOT);
        while (normalizedHost.endsWith(".")) {
            normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        }
        if (normalizedHost.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "URL host must not be blank");
        }

        if (isBlockedHostname(normalizedHost)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Access to internal host is denied: " + rawHost);
        }

        if (isObfuscatedNumericIpv4(normalizedHost)) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Non-standard numeric IP host is denied: " + rawHost);
        }

        InetAddress[] addresses = dnsResolver.apply(cleanHost);
        if (addresses == null || addresses.length == 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unable to resolve host: " + rawHost);
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new WakerException(
                        ErrorCode.FORBIDDEN, "Access to private or internal network address is denied");
            }
        }
        return uri;
    }

    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isBlockedIpv4Bytes(bytes, 0);
        }
        if (address instanceof Inet6Address || bytes.length == 16) {
            return isBlockedIpv6Bytes(bytes);
        }
        return true;
    }

    private static boolean isBlockedIpv4Bytes(byte[] bytes, int offset) {
        int b0 = bytes[offset] & 0xFF;
        int b1 = bytes[offset + 1] & 0xFF;
        int b2 = bytes[offset + 2] & 0xFF;
        // 0.0.0.0/8 (this network), 10.0.0.0/8 (RFC1918), 100.64.0.0/10 (CGNAT),
        // 127.0.0.0/8 (loopback), 169.254.0.0/16 (link-local & cloud metadata),
        // 172.16.0.0/12 (RFC1918), 192.0.0.0/24 (IETF protocol assignments),
        // 192.168.0.0/16 (RFC1918), 198.18.0.0/15 (benchmarking),
        // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved/broadcast)
        if (b0 == 0 || b0 == 10 || b0 == 127) {
            return true;
        }
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return true;
        }
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        if (b0 == 192 && ((b1 == 0 && b2 == 0) || b1 == 168)) {
            return true;
        }
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return true;
        }
        return b0 >= 224;
    }

    private static boolean isBlockedIpv6Bytes(byte[] bytes) {
        if (bytes.length != 16) {
            return true;
        }
        boolean allZero = true;
        for (int i = 0; i < 15; i++) {
            if (bytes[i] != 0) {
                allZero = false;
                break;
            }
        }
        // ::/128 (unspecified) and ::1/128 (loopback)
        if (allZero && (bytes[15] == 0 || bytes[15] == 1)) {
            return true;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // fc00::/7 Unique Local Address (ULA)
        if ((b0 & 0xFE) == 0xFC) {
            return true;
        }
        // fe80::/10 Link-Local & fec0::/10 deprecated Site-Local
        if (b0 == 0xFE && ((b1 & 0xC0) == 0x80 || (b1 & 0xC0) == 0xC0)) {
            return true;
        }
        // ff00::/8 Multicast
        if (b0 == 0xFF) {
            return true;
        }
        // ::ffff:0:0/96 IPv4-mapped IPv6 & ::/96 IPv4-compatible IPv6
        if (isZeroPrefix(bytes, 10)
                && ((bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) || (bytes[10] == 0 && bytes[11] == 0))) {
            return isBlockedIpv4Bytes(bytes, 12);
        }
        // 64:ff9b::/96 NAT64 well-known prefix
        if (b0 == 0x00
                && b1 == 0x64
                && bytes[2] == (byte) 0xFF
                && bytes[3] == (byte) 0x9B
                && isZeroRange(bytes, 4, 12)) {
            return isBlockedIpv4Bytes(bytes, 12);
        }
        // 100::/64 Discard-Only Address Block
        if (b0 == 0x01 && b1 == 0x00 && isZeroRange(bytes, 2, 8)) {
            return true;
        }
        return false;
    }

    private static boolean isZeroPrefix(byte[] bytes, int endExclusive) {
        return isZeroRange(bytes, 0, endExclusive);
    }

    private static boolean isZeroRange(byte[] bytes, int startInclusive, int endExclusive) {
        for (int i = startInclusive; i < endExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlockedHostname(String normalizedHost) {
        return BLOCKED_HOSTNAMES.contains(normalizedHost)
                || normalizedHost.endsWith(".local")
                || normalizedHost.endsWith(".internal")
                || normalizedHost.endsWith(".localhost")
                || normalizedHost.endsWith(".localdomain");
    }

    private static boolean isObfuscatedNumericIpv4(String normalizedHost) {
        if (normalizedHost.contains(":")
                || STANDARD_IPV4_PATTERN.matcher(normalizedHost).matches()) {
            return false;
        }
        String[] labels = normalizedHost.split("\\.", -1);
        if (labels.length == 0 || labels.length > 4) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty() || !NUMERIC_OR_HEX_LABEL_PATTERN.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    private static String stripPortFromAuthority(String authority) {
        if (authority.startsWith("[")) {
            int closingBracket = authority.indexOf(']');
            return closingBracket >= 0 ? authority.substring(0, closingBracket + 1) : authority;
        }
        int colon = authority.lastIndexOf(':');
        return colon >= 0 ? authority.substring(0, colon) : authority;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static InetAddress[] defaultResolve(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Failed to resolve host: " + host, ex);
        }
    }
}
