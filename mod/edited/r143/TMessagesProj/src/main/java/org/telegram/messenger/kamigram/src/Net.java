package org.telegram.messenger.kamigram.src;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Сетевой слой подбора источников: заголовки, таймауты, память-кэш GET-ответов.
 * Тот же Net из приложения-источника: имена, заголовки, параметры и поведение
 * те же — транспорт переписан с OkHttp на HttpURLConnection (в сборке Telegram
 * нет OkHttp) и с Gson на org.json. Пиннинг сертификата не переносим: ходим
 * обычным HTTPS; адреса источников так же скрыты в Cfg.
 */
public final class Net {

    public static final String CHROME =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36";
    public static final String ANIX_UA = "Anixart/8.5.2 (Android 13; Pixel 7)";

    private static final String FORM = "application/x-www-form-urlencoded; charset=UTF-8";
    private static final String JSON_TYPE = "application/json; charset=UTF-8";

    private static final int MEM_LIMIT = 600;
    private static final LinkedHashMap<String, Row> MEMORY = new LinkedHashMap<>();

    private Net() {
    }

    private static class Row {
        final String text;
        final long at;

        Row(String text, long at) {
            this.text = text;
            this.at = at;
        }
    }

    public static Map<String, String> baseHeaders(String origin, String referer) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", CHROME);
        h.put("Accept", "*/*");
        h.put("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.6");
        if (origin != null && !origin.isEmpty()) h.put("Origin", origin);
        if (referer != null && !referer.isEmpty()) h.put("Referer", referer);
        return h;
    }

    /** GET с память-кэшем. */
    public static String get(String url, Map<String, String> headers) throws IOException {
        return get(url, headers, 15_000);
    }

    public static String get(String url, Map<String, String> headers, int timeoutMs) throws IOException {
        String key = "GET " + url + " " + (headers == null ? "" : headers.toString());
        long now = System.currentTimeMillis();
        synchronized (MEMORY) {
            Row hit = MEMORY.get(key);
            if (hit != null && now - hit.at < ttlFor(url)) return hit.text;
        }
        String text = execute("GET", url, headers, null, null, timeoutMs);
        synchronized (MEMORY) {
            MEMORY.put(key, new Row(text, System.currentTimeMillis()));
            trim();
        }
        return text;
    }

    public static String postForm(String url, String body, Map<String, String> headers) throws IOException {
        return execute("POST", url, headers, body == null ? "" : body, FORM, 20_000);
    }

    public static String postJson(String url, String body, Map<String, String> headers) throws IOException {
        return execute("POST", url, headers, body == null ? "" : body, JSON_TYPE, 20_000);
    }

    private static String execute(String method, String url, Map<String, String> headers,
                                  String body, String contentType, int timeoutMs) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(Math.min(8000, timeoutMs));
            c.setReadTimeout(timeoutMs);
            c.setInstanceFollowRedirects(true);
            c.setUseCaches(false);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            if (body != null) {
                byte[] bytes = body.getBytes("UTF-8");
                if (contentType != null) {
                    c.setRequestProperty("Content-Type", contentType);
                }
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream out = c.getOutputStream();
                out.write(bytes);
                out.flush();
                out.close();
            }
            c.connect();
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " " + url);
            }
            String text = readFully(c.getInputStream(), -1);
            if (text.isEmpty()) {
                throw new IOException("Пустой ответ " + url);
            }
            return text;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** Ответ проверки потока: код, тип и начало тела (для verify). */
    public static final class Head {
        public int code;
        public String contentType = "";
        public byte[] bytes = new byte[0];
    }

    /**
     * GET шапки потока: код + Content-Type + первые байты.
     * Приложение-источник читает тело целиком, но для вердикта смотрит только
     * начало (m3u8 — первые строки, mp4 — первые 64 байта): вердикты те же,
     * трафика в разы меньше.
     */
    public static Head getHead(String url, Map<String, String> headers, int maxBytes) throws IOException {
        Head head = new Head();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            c.setUseCaches(false);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            c.connect();
            head.code = c.getResponseCode();
            String type = c.getContentType();
            head.contentType = type == null ? "" : type;
            InputStream in = head.code < 200 || head.code >= 300 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                return head;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(8192, maxBytes));
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                bos.write(buf, 0, n);
                total += n;
            }
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            head.bytes = bos.toByteArray();
            return head;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String readFully(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            if (maxBytes > 0 && total + n > maxBytes) {
                bos.write(buf, 0, maxBytes - total);
                break;
            }
            bos.write(buf, 0, n);
            total += n;
        }
        try {
            in.close();
        } catch (Throwable ignored) {
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static long ttlFor(String url) {
        String v = url.toLowerCase();
        if (v.contains("playlist") || v.contains("ftor") || v.contains("get-player")) return 3 * 60_000L;
        if (v.contains("/episode") || v.contains("videos")) return 5 * 60_000L;
        return 10 * 60_000L;
    }

    private static void trim() {
        if (MEMORY.size() <= MEM_LIMIT) return;
        int excess = MEMORY.size() - MEM_LIMIT;
        java.util.Iterator<String> it = MEMORY.keySet().iterator();
        while (excess-- > 0 && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    public static JSONObject getJson(String url, Map<String, String> headers) throws IOException {
        Map<String, String> h = new LinkedHashMap<>(headers == null ? baseHeaders(null, null) : headers);
        h.put("Accept", "application/json, text/plain, */*");
        return parse(get(url, h));
    }

    public static JSONObject postFormJson(String url, Map<String, String> fields, Map<String, String> headers)
            throws IOException {
        Map<String, String> h = new LinkedHashMap<>(headers == null ? baseHeaders(null, null) : headers);
        h.put("Accept", "application/json, text/plain, */*");
        return parse(postForm(url, formBody(fields), h));
    }

    public static JSONObject parse(String text) throws IOException {
        try {
            return new JSONObject(text == null ? "" : text);
        } catch (JSONException e) {
            throw new IOException("Не JSON: " + safe(e.getMessage()), e);
        }
    }

    public static String formBody(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (sb.length() > 0) sb.append("&");
            sb.append(enc(e.getKey())).append("=").append(enc(e.getValue() == null ? "" : e.getValue()));
        }
        return sb.toString();
    }

    /** Kodik часть полей требует уже в url-encoded виде — повторно кодировать нельзя. */
    public static String formBodyRaw(String... pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (sb.length() > 0) sb.append("&");
            String v = pairs[i + 1] == null ? "" : pairs[i + 1];
            sb.append(pairs[i]).append("=").append(looksEncoded(v) ? v : enc(v));
        }
        return sb.toString();
    }

    public static boolean looksEncoded(String value) {
        return value != null && java.util.regex.Pattern.compile("%[0-9a-fA-F]{2}").matcher(value).find();
    }

    public static String enc(String v) {
        try {
            return java.net.URLEncoder.encode(v == null ? "" : v, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return v;
        }
    }

    public static String query(String base, Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            if (sb.length() > 0) sb.append("&");
            sb.append(enc(e.getKey())).append("=").append(enc(e.getValue()));
        }
        if (sb.length() == 0) return base;
        return base + (base.contains("?") ? "&" : "?") + sb;
    }

    public static String safe(String s) {
        return s == null ? "" : s;
    }
}
