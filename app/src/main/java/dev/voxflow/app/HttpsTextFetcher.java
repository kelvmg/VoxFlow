package dev.voxflow.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Bounded, HTTPS-only text fetcher for user-initiated glossary / profile URL imports.
 * Refuses plain HTTP, non-HTTPS redirects and bodies larger than 256 KiB.
 */
final class HttpsTextFetcher {

    static final int MAX_BYTES = 256 * 1024;
    private static final int TIMEOUT_MS = 10_000;
    private static final int MAX_REDIRECTS = 3;

    static final class Result {
        final String text;
        final String errorCode;

        private Result(String text, String errorCode) {
            this.text = text;
            this.errorCode = errorCode;
        }

        static Result ok(String text) {
            return new Result(text, null);
        }

        static Result error(String code) {
            return new Result(null, code);
        }
    }

    private HttpsTextFetcher() {
    }

    static boolean isValidHttpsUrl(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        if (!trimmed.regionMatches(true, 0, "https://", 0, 8)) return false;
        try {
            URI uri = URI.create(trimmed);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && !uri.getHost().trim().isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static Result readUtf8Stream(InputStream in) throws IOException {
        if (in == null) {
            return Result.error("io");
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        int total = 0;
        while ((read = in.read(chunk)) != -1) {
            total += read;
            if (total > MAX_BYTES) {
                return Result.error("too_large");
            }
            buf.write(chunk, 0, read);
        }
        return Result.ok(new String(buf.toByteArray(), StandardCharsets.UTF_8));
    }

    static Result fetch(String rawUrl) {
        if (!isValidHttpsUrl(rawUrl)) {
            return Result.error("invalid_url");
        }
        String current = rawUrl.trim();
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "text/plain, application/json;q=0.9, */*;q=0.1");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        return Result.error("http");
                    }
                    String next = URI.create(current).resolve(location.trim()).toString();
                    if (!isValidHttpsUrl(next)) {
                        return Result.error("insecure_redirect");
                    }
                    current = next;
                    continue;
                }
                if (code < 200 || code >= 300) {
                    return Result.error("http");
                }
                try (InputStream in = conn.getInputStream()) {
                    return readUtf8Stream(in);
                }
            } catch (IOException e) {
                return Result.error("network");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return Result.error("network");
    }
}
