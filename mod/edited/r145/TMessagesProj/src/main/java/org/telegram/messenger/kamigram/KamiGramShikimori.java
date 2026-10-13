package org.telegram.messenger.kamigram;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * r140: клиент Shikimori API для локального бота @anime.
 *
 * Шикимори — слой каталога: поиск, детали, календарь выхода серий, кадры,
 * связанное. Видео остаётся за AniLibria (у Шикимори его нет).
 *
 * Всё живое и проверено (2026-10-13):
 *   поиск    GET /animes?search=&limit=&order=popularity
 *   детали   GET /animes/{id} — description (BBCode), genres[], studios[],
 *            rating, duration, next_episode_at, image{}
 *   календар GET /calendar — [{next_episode, next_episode_at, anime{...}}]
 *   кадры    GET /animes/{id}/screenshots — [{original, preview}]
 *   связки   GET /animes/{id}/related — [{relation, relation_russian,
 *            anime{...}|null, manga{...}|null}]
 *
 * Два зеркала (failover): shikimori.io и shikimori.one. Картинки лежат
 * относительными путями — префиксуем отвечающим зеркалом; заглушки
 * /assets/globals/missing_* отбрасываем. Синхронные методы вызывать ТОЛЬКО
 * с фонового потока; для вызовов из UI есть *Async-обёртки.
 */
public final class KamiGramShikimori {

    public static final String BASE_1 = "https://shikimori.io";
    public static final String BASE_2 = "https://shikimori.one";
    private static final String API = "/api";
    private static final int TIMEOUT_MS = 12000;
    private static final long CALENDAR_TTL_MS = 5 * 60 * 1000L;

    /** Зеркало, ответившее последним (0/1) — предпочитаем его в след. раз. */
    private static volatile int preferBase = 0;

    private static final Map<Integer, Details> detailsCache = new HashMap<>();
    private static final Map<Integer, List<Shot>> shotsCache = new HashMap<>();
    private static final Map<Integer, List<RelEntry>> relatedCache = new HashMap<>();
    private static List<CalEntry> calendarCache;
    private static long calendarAt;

    private KamiGramShikimori() {
    }

    // ------------------------------------------------------------------ модели

    public static final class Card {
        public int id;
        public String name = "";
        public String russian = "";
        public String image = "";
        public double score;
        public int episodes;
        public int episodesAired;
        public String status = "";
        public String kind = "";
        public String airedOn = "";
        public String url = "";

        public String title() {
            if (russian != null && !russian.isEmpty()) {
                return russian;
            }
            return name == null ? "" : name;
        }

        public int year() {
            if (airedOn != null && airedOn.length() >= 4) {
                try {
                    return Integer.parseInt(airedOn.substring(0, 4));
                } catch (Throwable ignore) {
                }
            }
            return 0;
        }
    }

    public static final class Details {
        public Card card = new Card();
        public String description = "";
        public String[] genres = new String[0];
        public String[] studios = new String[0];
        public String rating = "";
        public int duration;
        public String nextEpisodeAt = "";
    }

    public static final class CalEntry {
        public Card anime = new Card();
        public int nextEpisode;
        public String nextEpisodeAt = "";
    }

    public static final class Shot {
        public String original = "";
        public String preview = "";

        public Shot() {
        }
    }

    public static final class RelEntry {
        public String relation = "";
        public String relationRu = "";
        public Card anime;
        public String mangaName = "";
        public String mangaKind = "";
    }

    // ------------------------------------------------------------------ разбор

    private static String objStr(JSONObject o, String key) {
        if (o == null) {
            return "";
        }
        final String v = o.optString(key, "");
        return "null".equals(v) ? "" : v;
    }

    /** Оценка бывает и числом, и строкой ("8.17") — разбираем руками. */
    private static double parseScore(JSONObject o, String key) {
        if (o == null) {
            return 0;
        }
        try {
            final Object v = o.opt(key);
            if (v instanceof Number) {
                return ((Number) v).doubleValue();
            }
            if (v instanceof String) {
                return Double.parseDouble((String) v);
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private static String img(JSONObject image, String host) {
        if (image == null) {
            return "";
        }
        String path = objStr(image, "original");
        if (path.isEmpty()) {
            path = objStr(image, "preview");
        }
        if (path.isEmpty() || path.contains("missing")) {
            return "";
        }
        if (path.startsWith("http")) {
            return path;
        }
        return host + path;
    }

    private static String abs(String path, String host) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        if (path.startsWith("http")) {
            return path;
        }
        return host + path;
    }

    private static Card mapCard(JSONObject a, String host) {
        final Card c = new Card();
        if (a == null) {
            return c;
        }
        c.id = a.optInt("id", 0);
        c.name = objStr(a, "name");
        c.russian = objStr(a, "russian");
        c.image = img(a.optJSONObject("image"), host);
        c.score = parseScore(a, "score");
        c.episodes = a.optInt("episodes", 0);
        c.episodesAired = a.optInt("episodes_aired", 0);
        c.status = objStr(a, "status");
        c.kind = objStr(a, "kind");
        c.airedOn = objStr(a, "aired_on");
        c.url = abs(objStr(a, "url"), host);
        return c;
    }

    /** Вычищаем BBCode вида [character=1]Имя[/character] — остаётся имя. */
    private static String cleanDescription(String raw) {
        if (raw == null) {
            return "";
        }
        try {
            return raw.replaceAll("\\[[^\\]]*\\]", "").replace("\r", "").trim();
        } catch (Throwable ignore) {
            return raw.trim();
        }
    }

    private static String[] strArray(JSONArray arr, String... keys) {
        final ArrayList<String> out = new ArrayList<>();
        if (arr == null) {
            return new String[0];
        }
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String v = "";
            for (String k : keys) {
                v = objStr(o, k);
                if (!v.isEmpty()) {
                    break;
                }
            }
            if (!v.isEmpty() && !out.contains(v)) {
                out.add(v);
            }
        }
        return out.toArray(new String[0]);
    }

    // ------------------------------------------------------------------ сеть

    private static String get(String path) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            final int baseIndex = (preferBase + attempt) % 2;
            final String base = baseIndex == 0 ? BASE_1 : BASE_2;
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(base + API + path).openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("User-Agent", "SakuraGram/1.0 (+anime bot)");
                connection.setRequestProperty("Accept", "application/json");
                connection.connect();
                final int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new Exception("HTTP " + code);
                }
                final InputStream in = connection.getInputStream();
                final ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
                final byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 2 * 1024 * 1024) {
                        throw new Exception("ответ слишком большой");
                    }
                }
                in.close();
                preferBase = baseIndex;
                return out.toString("UTF-8");
            } catch (Exception e) {
                last = e;
            } finally {
                if (connection != null) {
                    try {
                        connection.disconnect();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
        throw last != null ? last : new Exception("сеть недоступна");
    }

    private static String currentHost() {
        return preferBase == 0 ? BASE_1 : BASE_2;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable ignore) {
            return "";
        }
    }

    // ------------------------------------------------------------------ методы

    public static List<Card> search(String query, int limit) throws Exception {
        if (limit < 1) {
            limit = 8;
        }
        if (limit > 20) {
            limit = 20;
        }
        final JSONArray arr = new JSONArray(get("/animes?search=" + enc(query)
            + "&limit=" + limit + "&order=popularity"));
        final String host = currentHost();
        final ArrayList<Card> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optInt("id", 0) != 0) {
                out.add(mapCard(o, host));
            }
        }
        return out;
    }

    public static Details details(int id) throws Exception {
        final Details cached;
        synchronized (detailsCache) {
            cached = detailsCache.get(id);
        }
        if (cached != null) {
            return cached;
        }
        final JSONObject a = new JSONObject(get("/animes/" + id));
        final String host = currentHost();
        final Details d = new Details();
        d.card = mapCard(a, host);
        d.description = cleanDescription(objStr(a, "description"));
        d.genres = strArray(a.optJSONArray("genres"), "russian", "name");
        d.studios = strArray(a.optJSONArray("studios"), "name");
        d.rating = objStr(a, "rating");
        d.duration = a.optInt("duration", 0);
        d.nextEpisodeAt = objStr(a, "next_episode_at");
        synchronized (detailsCache) {
            if (detailsCache.size() > 100) {
                detailsCache.clear();
            }
            detailsCache.put(id, d);
        }
        return d;
    }

    public static List<CalEntry> calendar(int limit) throws Exception {
        synchronized (KamiGramShikimori.class) {
            if (calendarCache != null
                && System.currentTimeMillis() - calendarAt < CALENDAR_TTL_MS) {
                return new ArrayList<>(calendarCache);
            }
        }
        final JSONArray arr = new JSONArray(get("/calendar"));
        final String host = currentHost();
        final ArrayList<CalEntry> out = new ArrayList<>();
        for (int i = 0; i < arr.length() && out.size() < limit; i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            final CalEntry e = new CalEntry();
            e.anime = mapCard(o.optJSONObject("anime"), host);
            if (e.anime.id == 0) {
                continue;
            }
            e.nextEpisode = o.optInt("next_episode", 0);
            e.nextEpisodeAt = objStr(o, "next_episode_at");
            out.add(e);
        }
        synchronized (KamiGramShikimori.class) {
            calendarCache = new ArrayList<>(out);
            calendarAt = System.currentTimeMillis();
        }
        return out;
    }

    public static List<Shot> screenshots(int id) throws Exception {
        synchronized (shotsCache) {
            final List<Shot> cached = shotsCache.get(id);
            if (cached != null) {
                return new ArrayList<>(cached);
            }
        }
        final JSONArray arr = new JSONArray(get("/animes/" + id + "/screenshots"));
        final String host = currentHost();
        final ArrayList<Shot> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            final Shot s = new Shot();
            s.original = abs(objStr(o, "original"), host);
            s.preview = abs(objStr(o, "preview"), host);
            if (!s.original.isEmpty() || !s.preview.isEmpty()) {
                out.add(s);
            }
        }
        synchronized (shotsCache) {
            if (shotsCache.size() > 100) {
                shotsCache.clear();
            }
            shotsCache.put(id, new ArrayList<>(out));
        }
        return out;
    }

    public static List<RelEntry> related(int id) throws Exception {
        synchronized (relatedCache) {
            final List<RelEntry> cached = relatedCache.get(id);
            if (cached != null) {
                return new ArrayList<>(cached);
            }
        }
        final JSONArray arr = new JSONArray(get("/animes/" + id + "/related"));
        final String host = currentHost();
        final ArrayList<RelEntry> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            final RelEntry e = new RelEntry();
            e.relation = objStr(o, "relation");
            e.relationRu = objStr(o, "relation_russian");
            final JSONObject anime = o.optJSONObject("anime");
            if (anime != null && !"null".equals(String.valueOf(o.opt("anime")))) {
                e.anime = mapCard(anime, host);
                if (e.anime.id == 0) {
                    e.anime = null;
                }
            }
            final JSONObject manga = o.optJSONObject("manga");
            if (manga != null && e.anime == null) {
                e.mangaName = objStr(manga, "russian");
                if (e.mangaName.isEmpty()) {
                    e.mangaName = objStr(manga, "name");
                }
                e.mangaKind = objStr(manga, "kind");
            }
            if (e.anime != null || !e.mangaName.isEmpty()) {
                out.add(e);
            }
        }
        synchronized (relatedCache) {
            if (relatedCache.size() > 100) {
                relatedCache.clear();
            }
            relatedCache.put(id, new ArrayList<>(out));
        }
        return out;
    }

    // ------------------------------------------------------------------ async

    private static void bg(Runnable r) {
        try {
            new Thread(r, "shiki-api").start();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static <T> void fail(KamiGramAnimeApi.Callback<T> cb, String error) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(null, error));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static <T> void ok(KamiGramAnimeApi.Callback<T> cb, T value) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(value, null));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static void detailsAsync(int id, KamiGramAnimeApi.Callback<Details> cb) {
        bg(() -> {
            try {
                ok(cb, details(id));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void calendarAsync(int limit, KamiGramAnimeApi.Callback<List<CalEntry>> cb) {
        bg(() -> {
            try {
                ok(cb, calendar(limit));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void screenshotsAsync(int id, KamiGramAnimeApi.Callback<List<Shot>> cb) {
        bg(() -> {
            try {
                ok(cb, screenshots(id));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void relatedAsync(int id, KamiGramAnimeApi.Callback<List<RelEntry>> cb) {
        bg(() -> {
            try {
                ok(cb, related(id));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static String friendlyError(Throwable e) {
        final String msg = e == null ? "" : String.valueOf(e.getMessage());
        if (msg.contains("HTTP 429")) {
            return "Шикимори просит подождать минутку";
        }
        if (msg.contains("HTTP 404")) {
            return "на Шикимори такого нет (404)";
        }
        if (msg.contains("HTTP 5")) {
            return "Шикимори временно недоступен";
        }
        if (msg.contains("UnknownHost") || msg.contains("ConnectException")
            || msg.contains("SocketTimeout") || msg.contains("timed out")) {
            return "нет соединения с Шикимори";
        }
        return "не получилось загрузить";
    }

    // ------------------------------------------------------------ подписи

    public static String statusLabel(String status) {
        if ("released".equals(status)) {
            return "Вышло";
        }
        if ("ongoing".equals(status)) {
            return "Онгоинг";
        }
        if ("anons".equals(status)) {
            return "Анонс";
        }
        return status == null ? "" : status;
    }

    public static String kindLabel(String kind) {
        if (kind == null || kind.isEmpty()) {
            return "";
        }
        if ("tv".equals(kind)) {
            return "ТВ";
        }
        if ("movie".equals(kind)) {
            return "Фильм";
        }
        if ("ova".equals(kind)) {
            return "OVA";
        }
        if ("ona".equals(kind)) {
            return "ONA";
        }
        if ("special".equals(kind)) {
            return "Спецвыпуск";
        }
        if ("music".equals(kind)) {
            return "Клип";
        }
        return kind;
    }

    /**
     * "2026-10-13T19:35:00.000+03:00" → "13 окт, 19:35" в часовом поясе
     * устройства. На случай странного формата — аккуратный вырезок.
     */
    /** Дата выхода серии в миллисекундах (0 — неизвестна). */
    public static long millisOf(String iso) {
        if (iso == null || iso.isEmpty()) {
            return 0;
        }
        try {
            String norm = iso.trim().replace('T', ' ');
            final int dot = norm.indexOf('.');
            if (dot > 0) {
                int end = dot + 1;
                while (end < norm.length() && Character.isDigit(norm.charAt(end))) {
                    end++;
                }
                norm = norm.substring(0, dot) + norm.substring(end);
            }
            final SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd HH:mm:ssZ",
                Locale.US);
            try {
                String withZone = norm.replaceAll("([+-]\\d{2}):(\\d{2})$", "$1$2");
                return in.parse(withZone).getTime();
            } catch (Throwable ignore) {
                final SimpleDateFormat plain = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    Locale.US);
                plain.setTimeZone(TimeZone.getTimeZone("UTC"));
                return plain.parse(norm.length() > 19 ? norm.substring(0, 19) : norm).getTime();
            }
        } catch (Throwable ignore) {
            return 0;
        }
    }

    public static String prettyDate(String iso) {
        if (iso == null || iso.isEmpty()) {
            return "";
        }
        try {
            String norm = iso.trim().replace('T', ' ');
            final int dot = norm.indexOf('.');
            if (dot > 0) {
                int end = dot + 1;
                while (end < norm.length() && Character.isDigit(norm.charAt(end))) {
                    end++;
                }
                norm = norm.substring(0, dot) + norm.substring(end);
            }
            final SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd HH:mm:ssZ",
                Locale.US);
            Date d;
            try {
                String withZone = norm.replaceAll("([+-]\\d{2}):(\\d{2})$", "$1$2");
                d = in.parse(withZone);
            } catch (Throwable ignore) {
                final SimpleDateFormat plain = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    Locale.US);
                plain.setTimeZone(TimeZone.getTimeZone("UTC"));
                d = plain.parse(norm.length() > 19 ? norm.substring(0, 19) : norm);
            }
            final SimpleDateFormat out = new SimpleDateFormat("d MMM, HH:mm",
                new Locale("ru"));
            return out.format(d);
        } catch (Throwable ignore) {
        }
        if (iso.length() >= 16) {
            return iso.substring(8, 10) + "." + iso.substring(5, 7) + " "
                + iso.substring(11, 16);
        }
        return iso;
    }
}
