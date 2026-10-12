package org.telegram.messenger.kamigram;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * KAMIGRAM_FIREBASE_RTDB_R140 — клиент Firebase Realtime Database.
 *
 * Никакого Firebase SDK и никакого google-services.json: всё ходит обычным
 * HTTPS через REST-интерфейс Realtime Database.
 *
 *   чтение/запись   GET|PUT|PATCH|POST|DELETE  {db}/{path}.json
 *   реалтайм        GET {db}/{path}.json с заголовком Accept: text/event-stream
 *                   — сервер держит соединение и присылает события put/patch
 *   атомарность     GET c X-Firebase-ETag: true -> ETag, затем PUT c if-match
 *                   (счётчик id сообщений растёт без гонок)
 *   доступ          ?auth=<idToken> — анонимный токен добывается в
 *                   KamiGramFirebase, при его отсутствии запросы идут без auth
 *
 * Именно этот класс заменяет MTProto-транспорт: сюда уходят сообщения,
 * «печатает», «прочитано» и «в сети», отсюда они возвращаются в интерфейс
 * Telegram ровно теми же апдейтами, что и от серверов Telegram.
 */
public final class KamiGramRtdb {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_TIMEOUT = 15000;
    private static final int REQUEST_TIMEOUT = 30000;
    /** Реалтайм-поток: keep-alive от базы приходит часто, но обрыв ловим сами. */
    private static final int STREAM_TIMEOUT = 170000;
    private static final long BACKOFF_MAX = 30000L;

    private static final ExecutorService IO = Executors.newCachedThreadPool(new ThreadFactory() {
        private int count;

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "kami-fb-io-" + (++count));
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        }
    });

    private KamiGramRtdb() {
    }

    // ------------------------------------------------------------------ типы

    /** Ответ простого запроса: тело уже строкой (или null, если узла нет). */
    public interface Result {
        void onResult(boolean ok, String body, int code, String error);
    }

    /** Реалтайм-поток одного узла. */
    public interface ValueListener {
        /**
         * @param event    put | patch | cancel | auth_revoked
         * @param path     путь ОТНОСИТЕЛЬНО корня подписки (put при подключении: "/")
         * @param dataJson JSON значения (для put всего узла — всё поддерево)
         */
        void onEvent(String event, String path, String dataJson);

        void onDisconnect(String reason);
    }

    /** Значение узла вместе с ETag — для условной записи (compare-and-set). */
    public static final class Tagged {
        public final boolean ok;
        public final String body;
        public final String etag;
        public final int code;

        Tagged(boolean ok, String body, String etag, int code) {
            this.ok = ok;
            this.body = body;
            this.etag = etag;
            this.code = code;
        }
    }

    // ------------------------------------------------------------------ утилиты

    /** Все сетевые задачи Firebase живут здесь и никогда не попадают на UI-поток. */
    public static void post(Runnable runnable) {
        if (runnable == null) {
            return;
        }
        try {
            IO.execute(runnable);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Поток, на котором апдейты отдаются в MessagesController строго по очереди. */
    public static void postSerial(Runnable runnable) {
        KamiGramFbRealtime.post(runnable);
    }

    public static String normalize(String path) {
        if (path == null) {
            return "/";
        }
        String value = path.trim();
        if (value.length() == 0) {
            return "/";
        }
        if (value.charAt(0) != '/') {
            value = "/" + value;
        }
        while (value.length() > 1 && value.charAt(value.length() - 1) == '/') {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** Полный REST-URL узла: {db}{path}.json?auth=…&{query}. */
    public static String url(String path, String query) {
        String base = KamiGramFirebase.databaseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        StringBuilder builder = new StringBuilder(base).append(normalize(path)).append(".json");
        boolean hasQuery = false;
        String token = KamiGramFirebase.token();
        if (token != null && token.length() > 0) {
            builder.append("?auth=").append(token);
            hasQuery = true;
        }
        if (query != null && query.length() > 0) {
            builder.append(hasQuery ? "&" : "?").append(query);
        }
        return builder.toString();
    }

    public static String url(String path) {
        return url(path, null);
    }

    private static HttpURLConnection open(String path, String method, boolean stream, String query) throws IOException {
        URL target = new URL(url(path, query));
        HttpURLConnection connection = (HttpURLConnection) target.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT);
        connection.setReadTimeout(stream ? STREAM_TIMEOUT : REQUEST_TIMEOUT);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", stream ? "text/event-stream" : "application/json");
        if (!stream) {
            connection.setRequestProperty("Content-Type", "application/json");
        }
        return connection;
    }

    private static String readBody(InputStream stream) throws IOException {
        if (stream == null) {
            return null;
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(stream, UTF8));
            StringBuilder builder = new StringBuilder();
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) > 0) {
                builder.append(buffer, 0, read);
            }
            return builder.toString();
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static void log(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: " + message);
        }
    }

    // ------------------------------------------------------------------ запросы

    public static void get(final String path, final Result callback) {
        post(new Runnable() {
            @Override
            public void run() {
                String body = null;
                int code = -1;
                String error = null;
                HttpURLConnection connection = null;
                try {
                    connection = open(path, "GET", false, null);
                    code = connection.getResponseCode();
                    if (code >= 200 && code < 300) {
                        body = readBody(connection.getInputStream());
                    } else {
                        error = readBody(connection.getErrorStream());
                        KamiGramFirebase.onRequestDenied(code);
                    }
                } catch (Throwable throwable) {
                    error = throwable.toString();
                    KamiGramLog.e(throwable);
                } finally {
                    close(connection);
                }
                if (callback != null) {
                    callback.onResult(code >= 200 && code < 300, body, code, error);
                }
            }
        });
    }

    /** Блокирующее чтение — только внутри фоновых задач этого класса. */
    public static String getBlocking(String path) {
        HttpURLConnection connection = null;
        try {
            connection = open(path, "GET", false, null);
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                return readBody(connection.getInputStream());
            }
            KamiGramFirebase.onRequestDenied(code);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        } finally {
            close(connection);
        }
        return null;
    }

    public static Tagged getBlockingWithEtag(String path) {
        HttpURLConnection connection = null;
        try {
            connection = open(path, "GET", false, null);
            connection.setRequestProperty("X-Firebase-ETag", "true");
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                String etag = connection.getHeaderField("ETag");
                return new Tagged(true, readBody(connection.getInputStream()), etag, code);
            }
            KamiGramFirebase.onRequestDenied(code);
            return new Tagged(false, null, null, code);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return new Tagged(false, null, null, -1);
        } finally {
            close(connection);
        }
    }

    public static void put(final String path, final String json, final Result callback) {
        post(new Runnable() {
            @Override
            public void run() {
                boolean ok = writeBlocking(path, "PUT", json, null);
                if (callback != null) {
                    callback.onResult(ok, ok ? json : null, ok ? 200 : -1, ok ? null : "write failed");
                }
            }
        });
    }

    public static boolean putBlocking(String path, String json) {
        return writeBlocking(path, "PUT", json, null);
    }

    /** Условная запись: false, если узел успел измениться (ETag не совпал). */
    public static boolean putBlockingWithEtag(String path, String json, String etag) {
        return writeBlocking(path, "PUT", json, etag);
    }

    public static boolean patchBlocking(String path, String json) {
        return writeBlocking(path, "PATCH", json, null);
    }

    public static boolean removeBlocking(String path) {
        return writeBlocking(path, "DELETE", null, null);
    }

    /** POST = push: база сама создаёт ключ и возвращает его в {"name":"…"}. */
    public static String pushBlocking(String path, String json) {
        HttpURLConnection connection = null;
        try {
            connection = open(path, "POST", false, null);
            connection.setDoOutput(true);
            byte[] payload = json == null ? new byte[0] : json.getBytes(UTF8);
            connection.setFixedLengthStreamingMode(payload.length);
            OutputStream out = connection.getOutputStream();
            try {
                out.write(payload);
                out.flush();
            } finally {
                close(out);
            }
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                String body = readBody(connection.getInputStream());
                if (body != null && body.trim().startsWith("{")) {
                    JSONObject object = new JSONObject(body);
                    return object.optString("name", null);
                }
                return null;
            }
            KamiGramFirebase.onRequestDenied(code);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        } finally {
            close(connection);
        }
        return null;
    }

    private static boolean writeBlocking(String path, String method, String json, String etag) {
        HttpURLConnection connection = null;
        try {
            connection = open(path, method, false, null);
            if (etag != null && etag.length() > 0) {
                connection.setRequestProperty("X-Firebase-ETag", "true");
                connection.setRequestProperty("if-match", etag);
            }
            if (json != null) {
                connection.setDoOutput(true);
                byte[] payload = json.getBytes(UTF8);
                connection.setFixedLengthStreamingMode(payload.length);
                OutputStream out = connection.getOutputStream();
                try {
                    out.write(payload);
                    out.flush();
                } finally {
                    close(out);
                }
            }
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                readBody(connection.getInputStream());
                return true;
            }
            if (code == 401 || code == 403 || code == 412 || code == 409) {
                KamiGramFirebase.onRequestDenied(code);
            }
            log(method + " " + path + " -> " + code);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        } finally {
            close(connection);
        }
        return false;
    }

    // ------------------------------------------------------------------ реалтайм

    public static Stream listen(String path, ValueListener listener) {
        Stream stream = new Stream(path, listener);
        stream.start();
        return stream;
    }

    /** Один SSE-поток на узел: держит соединение, сам переподключается. */
    public static final class Stream {
        private final String path;
        private final ValueListener listener;
        private volatile boolean cancelled;
        private volatile boolean connected;
        private volatile HttpURLConnection connection;
        private Thread thread;
        private int attempt;

        Stream(String path, ValueListener listener) {
            this.path = normalize(path);
            this.listener = listener;
        }

        public String path() {
            return path;
        }

        public boolean alive() {
            return !cancelled && connected;
        }

        void start() {
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "kami-fb-stream" + path.replace('/', '-'));
            thread.setDaemon(true);
            thread.start();
        }

        public void cancel() {
            cancelled = true;
            connected = false;
            close(connection);
            Thread worker = thread;
            if (worker != null) {
                worker.interrupt();
            }
        }

        private void loop() {
            while (!cancelled) {
                HttpURLConnection current = null;
                try {
                    current = open(path, "GET", true, null);
                    connection = current;
                    int code = current.getResponseCode();
                    if (code != 200) {
                        connected = false;
                        KamiGramFirebase.onRequestDenied(code);
                        notifyDisconnect("http " + code);
                        sleepBackoff();
                        continue;
                    }
                    attempt = 0;
                    connected = true;
                    KamiGramFirebase.onStreamConnected(path);
                    readEvents(current.getInputStream());
                    connected = false;
                    if (!cancelled) {
                        notifyDisconnect("closed");
                    }
                } catch (Throwable throwable) {
                    connected = false;
                    if (!cancelled) {
                        KamiGramLog.e(throwable);
                        notifyDisconnect("io");
                    }
                } finally {
                    close(current);
                    connection = null;
                }
                if (!cancelled) {
                    sleepBackoff();
                }
            }
        }

        private void sleepBackoff() {
            long delay = Math.min(BACKOFF_MAX, 800L * (1L << Math.min(5, attempt)));
            attempt++;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }

        private void notifyDisconnect(String reason) {
            if (listener != null) {
                try {
                    listener.onDisconnect(reason);
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        }

        /** Разбор SSE: event:/data: до пустой строки, затем событие отдаётся слушателю. */
        private void readEvents(InputStream input) throws IOException {
            BufferedReader reader = new BufferedReader(new InputStreamReader(input, UTF8));
            String event = "put";
            StringBuilder data = new StringBuilder();
            boolean hasData = false;
            String line;
            while (!cancelled && (line = reader.readLine()) != null) {
                if (line.length() == 0) {
                    if (hasData) {
                        dispatch(event, data.toString());
                    }
                    event = "put";
                    data.setLength(0);
                    hasData = false;
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                int colon = line.indexOf(':');
                String name = colon < 0 ? line : line.substring(0, colon);
                String value = colon < 0 ? "" : line.substring(colon + 1);
                if (value.startsWith(" ")) {
                    value = value.substring(1);
                }
                if ("event".equals(name)) {
                    event = value;
                } else if ("data".equals(name)) {
                    if (hasData) {
                        data.append('\n');
                    }
                    data.append(value);
                    hasData = true;
                }
            }
        }

        private void dispatch(String event, String data) {
            if (listener == null) {
                return;
            }
            if ("keep-alive".equals(event) || "null".equals(data) || data.length() == 0) {
                if (!"keep-alive".equals(event)) {
                    try {
                        listener.onEvent(event, "/", "null");
                    } catch (Throwable throwable) {
                        KamiGramLog.e(throwable);
                    }
                }
                return;
            }
            try {
                JSONObject object = new JSONObject(data);
                String path = object.optString("path", "/");
                String value = object.has("data") ? String.valueOf(object.get("data")) : "null";
                listener.onEvent(event, path, value);
            } catch (Throwable throwable) {
                KamiGramLog.e(throwable);
            }
        }
    }

    // ------------------------------------------------------------------ прочее

    /** Сырой POST (не в базу, а в identitytoolkit/securetoken). */
    public static String postFormBlocking(String url, String body, String contentType) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT);
            connection.setReadTimeout(REQUEST_TIMEOUT);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", contentType);
            byte[] payload = body == null ? new byte[0] : body.getBytes(UTF8);
            connection.setFixedLengthStreamingMode(payload.length);
            OutputStream out = connection.getOutputStream();
            try {
                out.write(payload);
                out.flush();
            } finally {
                close(out);
            }
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                return readBody(connection.getInputStream());
            }
            log("postForm " + url + " -> " + code + " " + readBody(connection.getErrorStream()));
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        } finally {
            close(connection);
        }
        return null;
    }

    private static void close(HttpURLConnection connection) {
        if (connection != null) {
            try {
                connection.disconnect();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void close(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /** Строковое значение узла: "null"/отсутствие узла -> null. */
    public static String stringOf(String json) {
        if (json == null) {
            return null;
        }
        String value = json.trim();
        if (value.length() == 0 || "null".equals(value)) {
            return null;
        }
        try {
            JSONArray array = new JSONArray("[" + value + "]");
            Object item = array.opt(0);
            return item == null || item == JSONObject.NULL ? null : String.valueOf(item);
        } catch (Throwable ignore) {
            return value;
        }
    }

    /** Численное значение узла (счётчики, id) без лишнего парсинга. */
    public static int intOf(String json, int fallback) {
        if (json == null) {
            return fallback;
        }
        String value = json.trim();
        if (value.length() == 0 || "null".equals(value)) {
            return fallback;
        }
        try {
            JSONArray array = new JSONArray("[" + value + "]");
            return array.optInt(0, fallback);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    public static long longOf(String json, long fallback) {
        if (json == null) {
            return fallback;
        }
        String value = json.trim();
        if (value.length() == 0 || "null".equals(value)) {
            return fallback;
        }
        try {
            JSONArray array = new JSONArray("[" + value + "]");
            return array.optLong(0, fallback);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    public static JSONObject objectOf(String json) {
        if (json == null) {
            return null;
        }
        String value = json.trim();
        if (!value.startsWith("{")) {
            return null;
        }
        try {
            return new JSONObject(value);
        } catch (Throwable ignore) {
            return null;
        }
    }
}
