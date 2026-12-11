package io.github.duduri97.spatial.security;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Clean-room OWASP / Secure Coding guardrail kit covering:
 * - SSRF (private/loopback/link-local/cloud-metadata IP & scheme blocking)
 * - XXE (DOCTYPE & external entity disabled XML parser)
 * - IDOR & Path Traversal ownership verification
 * - CWE-190 integer overflow safe pagination
 * - CWE-113 HTTP response splitting (CRLF stripping)
 * - CSV Formula Injection neutralization
 * - File upload magic-byte verification (blocking SVG/HTML XSS masquerading)
 * - Process-scoped random-key HMAC-SHA256 IP pseudonymization
 */
public final class SecurityGuardrails {

    private static final byte[] EPHEMERAL_IP_HMAC_KEY = initRandomKey();

    private SecurityGuardrails() {
    }

    private static byte[] initRandomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public static URI assertSafeExternalUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "SSRF_BLOCKED: only http/https schemes allowed");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "URL host is missing");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "SSRF_BLOCKED: local/internal host rejected");
        }
        try {
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (isBlockedAddress(addr)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "SSRF_BLOCKED: private/link-local address rejected");
                }
            }
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            // Unresolvable hostnames cannot be validated safely
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "SSRF_BLOCKED: unresolvable target host");
        }
        return uri;
    }

    private static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        // Carrier-grade NAT 100.64.0.0/10
        return raw.length == 4 && (raw[0] & 0xFF) == 100 && (raw[1] & 0xC0) == 64;
    }

    public static Document parseXmlSafely(String xmlContent) {
        if (xmlContent == null || xmlContent.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "XML payload is empty");
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(new InputSource(new StringReader(xmlContent)));
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "XXE_BLOCKED: unsafe or malformed XML");
        }
    }

    public static void assertResourceOwnership(String actorId, String ownerId, String resourceName) {
        if (actorId == null || actorId.isBlank() || !actorId.equals(ownerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "IDOR_BLOCKED: resource ownership mismatch");
        }
        if (resourceName == null || resourceName.isBlank()
                || resourceName.contains("..")
                || resourceName.contains("/")
                || resourceName.contains("\\")
                || resourceName.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PATH_TRAVERSAL_BLOCKED: invalid resource name");
        }
    }

    public static long safePageOffset(int page, int size, int maxSize) {
        if (page < 0 || size <= 0 || size > maxSize) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid pagination bounds");
        }
        try {
            return Math.multiplyExact((long) page, (long) size);
        } catch (ArithmeticException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CWE190_BLOCKED: pagination offset overflow");
        }
    }

    public static String stripCrlf(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r", "").replace("\n", "").trim();
    }

    public static String neutralizeCsvFormula(String cell) {
        if (cell == null || cell.isEmpty()) {
            return "";
        }
        char first = cell.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + cell;
        }
        return cell;
    }

    public static String detectSafeUploadType(String fileName, byte[] headerBytes) {
        if (fileName == null || headerBytes == null || headerBytes.length < 4) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid upload payload");
        }
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".svg") || lowerName.endsWith(".html") || lowerName.endsWith(".htm")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "XSS_UPLOAD_BLOCKED: active markup file rejected");
        }
        String prefixText = new String(headerBytes, 0, Math.min(headerBytes.length, 64), StandardCharsets.UTF_8)
                .trim().toLowerCase(Locale.ROOT);
        if (prefixText.startsWith("<svg") || prefixText.startsWith("<html") || prefixText.startsWith("<script") || prefixText.startsWith("<!doctype")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "XSS_UPLOAD_BLOCKED: markup signature detected in payload");
        }
        // PNG magic bytes: 89 50 4E 47
        if ((headerBytes[0] & 0xFF) == 0x89 && headerBytes[1] == 0x50 && headerBytes[2] == 0x4E && headerBytes[3] == 0x47) {
            return "image/png";
        }
        // JPEG magic bytes: FF D8 FF
        if ((headerBytes[0] & 0xFF) == 0xFF && (headerBytes[1] & 0xFF) == 0xD8 && (headerBytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // ZIP magic bytes: 50 4B 03 04
        if (headerBytes[0] == 0x50 && headerBytes[1] == 0x4B && headerBytes[2] == 0x03 && headerBytes[3] == 0x04) {
            return "application/zip";
        }
        // GeoJSON / JSON
        if (prefixText.startsWith("{") || prefixText.startsWith("[")) {
            return "application/geo+json";
        }
        throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "MAGIC_BYTE_MISMATCH: unsupported file signature");
    }

    public static String pseudonymizeIp(String clientIp) {
        String normalized = stripCrlf(clientIp);
        if (normalized.isEmpty()) {
            normalized = "unknown";
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(EPHEMERAL_IP_HMAC_KEY, "HmacSHA256"));
            byte[] digest = mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8));
            return "ip_" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC IP pseudonymization failed", ex);
        }
    }
}
