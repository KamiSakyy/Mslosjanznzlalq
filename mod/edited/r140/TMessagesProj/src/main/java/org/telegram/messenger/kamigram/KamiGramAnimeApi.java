package org.telegram.messenger.kamigram;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * r138: клиент Aniliberty API v1 для локального бота @anime.
 *
 * Всё живое и проверено (2026-10-12):
 *   каталог  GET /anime/catalog/releases?limit<=50&page&f[search]&f[genres]&
 *            f[types]=TV|MOVIE&f[sorting]=RATING_DESC&f[publish_statuses]=IS_ONGOING&
 *            f[years][from_year]/[to_year]&f[seasons]
 *   детали   GET /anime/releases/{id} — релиз + episodes[] + torrents[] + members[]
 *   случайка GET /anime/releases/random — [release]
 *   жанры    GET /anime/genres — [{id,name,total_releases}]
 *
 * Две взаимозаменяемые базы (failover): aniliberty.top и anilibria.top.
 * Постеры/превью в API лежат относительными путями — префиксуем рабочей базой.
 * Синхронные методы вызывать ТОЛЬКО с фонового потока; для вызовов из UI есть
 * *Async-обёртки (сами уходят в фон и возвращаются в UI-поток).
 */
public final class KamiGramAnimeApi {

    public static final String BASE_1 = "https://aniliberty.top";
    public static final String BASE_2 = "https://anilibria.top";
    private static final String API = "/api/v1";
    private static final int LIMIT_MAX = 50;
    private static final int TIMEOUT_MS = 12000;

    /** Индекс базы, ответившей последней (0/1) — предпочитаем её в след. раз. */
    private static volatile int preferBase = 0;

    private KamiGramAnimeApi() {
    }

    // ------------------------------------------------------------------ модели

    public static final class Release {
        public int id;
        public String alias = "";
        public String title = "";
        public String titleAlt = "";
        public int year;
        public String type = "";
        public String season = "";
        public double rating;
        public String poster = "";
        public boolean ongoing;
        public String age = "";
        public String publishDay = "";
        public String description = "";
        public int episodesTotal;
        public int watching;
        public int planned;
        public int favorites;
        /** r140: id тайтла на Шикимори (календарь, кадры, связанное). */
        public int shikimoriId;
        public String shikimoriUrl = "";
        public String[] genres = new String[0];
        /** Хост базы, отдавшей этот релиз — для постера и страницы. */
        public String host = BASE_1;

        public String pageUrl() {
            return host + "/anime/releases/release/" + alias;
        }

        public String posterUrl() {
            if (poster == null || poster.isEmpty()) {
                return "";
            }
            if (poster.startsWith("http")) {
                return poster;
            }
            return host + poster;
        }
    }

    public static final class Episode {
        public int ordinal;
        public String name = "";
        public String hls480 = "";
        public String hls720 = "";
        public String hls1080 = "";
        /** Длительность: API отдаёт секунды (эпизод ~1400). */
        public double duration;
        public String preview = "";
        /** Хост базы, отдавшей серию — для превью. */
        public String host = BASE_1;

        /** Длительность строго в секундах (защита от минут). */
        public double durationSec() {
            if (duration > 0 && duration < 100) {
                return duration * 60.0;
            }
            return duration;
        }

        public String previewUrl() {
            if (preview == null || preview.isEmpty()) {
                return "";
            }
            if (preview.startsWith("http")) {
                return preview;
            }
            final String h = host == null || host.isEmpty() ? BASE_1 : host;
            return h + preview;
        }

        public boolean hasVideo() {
            return !hls480.isEmpty() || !hls720.isEmpty() || !hls1080.isEmpty();
        }

        public String bestHls(String pref) {
            if ("1080".equals(pref) && !hls1080.isEmpty()) {
                return hls1080;
            }
            if ("720".equals(pref) && !hls720.isEmpty()) {
                return hls720;
            }
            if ("480".equals(pref) && !hls480.isEmpty()) {
                return hls480;
            }
            if (!hls1080.isEmpty()) {
                return hls1080;
            }
            if (!hls720.isEmpty()) {
                return hls720;
            }
            return hls480;
        }

        public String qualityLabel() {
            final StringBuilder sb = new StringBuilder();
            if (!hls480.isEmpty()) {
                sb.append("480p ");
            }
            if (!hls720.isEmpty()) {
                sb.append("720p ");
            }
            if (!hls1080.isEmpty()) {
                sb.append("1080p");
            }
            return sb.toString().trim();
        }
    }

    public static final class Torrent {
        public String label = "";
        public String quality = "";
        public long size;
        public String magnet = "";
        public int seeders;
    }

    public static final class Detail {
        public Release release;
        public final List<Episode> episodes = new ArrayList<>();
        public final List<Torrent> torrents = new ArrayList<>();
        public String dubbers = "";
        public String externalPlayer = "";
    }

    public static final class Genre {
        public int id;
        public String name = "";
        public int total;
    }

    public static final class Page {
        public final List<Release> items = new ArrayList<>();
        public int total;
        public int page = 1;
        public int totalPages = 1;
    }

    public interface Callback<T> {
        void run(T result, String error);
    }

    // ------------------------------------------------------------------ разбор

    private static String objStr(JSONObject o, String key) {
        if (o == null) {
            return "";
        }
        final String v = o.optString(key, "");
        return "null".equals(v) ? "" : v;
    }

    private static Release parseRelease(JSONObject o, String host) {
        final Release r = new Release();
        r.host = host;
        r.id = o.optInt("id", 0);
        r.alias = objStr(o, "alias");
        final JSONObject name = o.optJSONObject("name");
        r.title = objStr(name, "main");
        r.titleAlt = objStr(name, "english");
        final String alt = objStr(name, "alternative");
        if (!alt.isEmpty()) {
            r.titleAlt = r.titleAlt.isEmpty() ? alt : r.titleAlt + " / " + alt;
        }
        r.year = o.optInt("year", 0);
        r.type = objStr(o.optJSONObject("type"), "description");
        if (r.type.isEmpty()) {
            r.type = objStr(o.optJSONObject("type"), "value");
        }
        r.season = objStr(o.optJSONObject("season"), "description");
        double rating = 0;
        final JSONObject site = o.optJSONObject("rating");
        if (site != null) {
            rating = site.optDouble("average", 0);
        }
        final JSONObject shikiObj = o.optJSONObject("shikimori");
        final double shiki = shikiObj != null ? shikiObj.optDouble("rating", 0) : 0;
        if (shikiObj != null) {
            r.shikimoriId = shikiObj.optInt("id", 0);
            r.shikimoriUrl = objStr(shikiObj, "url");
        }
        final double mal = o.optJSONObject("mal") != null
            ? o.optJSONObject("mal").optDouble("rating", 0) : 0;
        if (shiki > rating) {
            rating = shiki;
        }
        if (mal > rating) {
            rating = mal;
        }
        r.rating = rating;
        final JSONObject poster = o.optJSONObject("poster");
        if (poster != null) {
            final JSONObject opt = poster.optJSONObject("optimized");
            r.poster = objStr(opt, "src");
            if (r.poster.isEmpty()) {
                r.poster = objStr(poster, "src");
            }
        }
        r.ongoing = o.optBoolean("is_ongoing", false);
        r.age = objStr(o.optJSONObject("age_rating"), "label");
        r.publishDay = objStr(o.optJSONObject("publish_day"), "description");
        r.description = objStr(o, "description");
        r.episodesTotal = o.optInt("episodes_total", 0);
        r.watching = o.optInt("added_in_watching_collection", 0);
        r.planned = o.optInt("added_in_planned_collection", 0);
        r.favorites = o.optInt("added_in_users_favorites", 0);
        final JSONArray genres = o.optJSONArray("genres");
        if (genres != null) {
            final ArrayList<String> names = new ArrayList<>();
            for (int i = 0; i < genres.length(); i++) {
                final String g = objStr(genres.optJSONObject(i), "name");
                if (!g.isEmpty()) {
                    names.add(g);
                }
            }
            r.genres = names.toArray(new String[0]);
        }
        return r;
    }

    private static Detail parseDetail(JSONObject o, String host) {
        final Detail d = new Detail();
        d.release = parseRelease(o, host);
        d.externalPlayer = objStr(o, "external_player");
        final JSONArray eps = o.optJSONArray("episodes");
        if (eps != null) {
            for (int i = 0; i < eps.length(); i++) {
                final JSONObject e = eps.optJSONObject(i);
                if (e == null) {
                    continue;
                }
                final Episode ep = new Episode();
                ep.ordinal = e.optInt("ordinal", i + 1);
                ep.name = objStr(e, "name");
                ep.hls480 = objStr(e, "hls_480");
                ep.hls720 = objStr(e, "hls_720");
                ep.hls1080 = objStr(e, "hls_1080");
                ep.duration = e.optDouble("duration", 0);
                ep.host = host;
                final JSONObject pv = e.optJSONObject("preview");
                if (pv != null) {
                    ep.preview = objStr(pv.optJSONObject("optimized"), "src");
                    if (ep.preview.isEmpty()) {
                        ep.preview = objStr(pv, "src");
                    }
                    if (ep.preview.isEmpty()) {
                        ep.preview = objStr(pv, "preview");
                    }
                } else {
                    ep.preview = objStr(e, "preview");
                }
                d.episodes.add(ep);
            }
        }
        final JSONArray torrents = o.optJSONArray("torrents");
        if (torrents != null) {
            for (int i = 0; i < torrents.length(); i++) {
                final JSONObject t = torrents.optJSONObject(i);
                if (t == null) {
                    continue;
                }
                final Torrent torrent = new Torrent();
                torrent.label = objStr(t, "label");
                torrent.quality = objStr(t, "quality");
                torrent.size = t.optLong("size", 0);
                torrent.magnet = objStr(t, "magnet");
                torrent.seeders = t.optInt("seeders", 0);
                d.torrents.add(torrent);
            }
        }
        final JSONArray members = o.optJSONArray("members");
        if (members != null) {
            final ArrayList<String> names = new ArrayList<>();
            for (int i = 0; i < members.length() && names.size() < 6; i++) {
                final JSONObject m = members.optJSONObject(i);
                if (m == null) {
                    continue;
                }
                String nick = objStr(m, "nickname");
                if (nick.isEmpty()) {
                    nick = objStr(m, "username");
                }
                if (nick.isEmpty()) {
                    nick = objStr(m, "name");
                }
                if (!nick.isEmpty() && !names.contains(nick)) {
                    names.add(nick);
                }
            }
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(names.get(i));
            }
            d.dubbers = sb.toString();
        }
        return d;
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
                    if (out.size() > 4 * 1024 * 1024) {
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

    /** Синхронный каталог. Ключи f: search, genres, types, sorting, publish_statuses, years_from, years_to, seasons. */
    public static Page catalog(Map<String, String> f, int page, int limit) throws Exception {
        if (limit < 1) {
            limit = 10;
        }
        if (limit > LIMIT_MAX) {
            limit = LIMIT_MAX;
        }
        if (page < 1) {
            page = 1;
        }
        final StringBuilder path = new StringBuilder("/anime/catalog/releases?limit=");
        path.append(limit).append("&page=").append(page);
        if (f != null) {
            for (Map.Entry<String, String> e : f.entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) {
                    continue;
                }
                final String key = e.getKey();
                if ("years_from".equals(key)) {
                    path.append("&f%5Byears%5D%5Bfrom_year%5D=").append(enc(e.getValue()));
                } else if ("years_to".equals(key)) {
                    path.append("&f%5Byears%5D%5Bto_year%5D=").append(enc(e.getValue()));
                } else {
                    path.append("&f%5B").append(enc(key)).append("%5D=").append(enc(e.getValue()));
                }
            }
        }
        final JSONObject root = new JSONObject(get(path.toString()));
        final Page result = new Page();
        final String host = currentHost();
        final JSONArray data = root.optJSONArray("data");
        if (data != null) {
            for (int i = 0; i < data.length(); i++) {
                final JSONObject o = data.optJSONObject(i);
                if (o != null) {
                    result.items.add(parseRelease(o, host));
                }
            }
        }
        final JSONObject meta = root.optJSONObject("meta");
        final JSONObject pagination = meta != null ? meta.optJSONObject("pagination") : null;
        if (pagination != null) {
            result.total = pagination.optInt("total", result.items.size());
            result.page = pagination.optInt("current_page", page);
            result.totalPages = pagination.optInt("total_pages", 1);
        } else {
            result.total = result.items.size();
        }
        return result;
    }

    public static Detail detail(int releaseId) throws Exception {
        final JSONObject o = new JSONObject(get("/anime/releases/" + releaseId));
        return parseDetail(o, currentHost());
    }

    public static Release random() throws Exception {
        final JSONArray arr = new JSONArray(get("/anime/releases/random"));
        if (arr.length() == 0) {
            throw new Exception("пустой ответ");
        }
        return parseRelease(arr.getJSONObject(0), currentHost());
    }

    public static List<Genre> genres() throws Exception {
        final JSONArray arr = new JSONArray(get("/anime/genres"));
        final ArrayList<Genre> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            final Genre g = new Genre();
            g.id = o.optInt("id", 0);
            g.name = objStr(o, "name");
            g.total = o.optInt("total_releases", 0);
            if (g.id != 0 && !g.name.isEmpty()) {
                out.add(g);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ async

    private static void bg(Runnable r) {
        try {
            new Thread(r, "anime-api").start();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static <T> void fail(Callback<T> cb, String error) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(null, error));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static <T> void ok(Callback<T> cb, T value) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(value, null));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static void catalogAsync(Map<String, String> f, int page, int limit, Callback<Page> cb) {
        bg(() -> {
            try {
                ok(cb, catalog(f, page, limit));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void detailAsync(int releaseId, Callback<Detail> cb) {
        bg(() -> {
            try {
                ok(cb, detail(releaseId));
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void randomAsync(Callback<Release> cb) {
        bg(() -> {
            try {
                ok(cb, random());
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static void genresAsync(Callback<List<Genre>> cb) {
        bg(() -> {
            try {
                ok(cb, genres());
            } catch (Exception e) {
                fail(cb, friendlyError(e));
            }
        });
    }

    public static String friendlyError(Throwable e) {
        final String msg = e == null ? "" : String.valueOf(e.getMessage());
        if (msg.contains("HTTP 422")) {
            return "сервер отклонил запрос (422)";
        }
        if (msg.contains("HTTP 404")) {
            return "на сервере такого нет (404)";
        }
        if (msg.contains("HTTP 5")) {
            return "сервер аниме временно недоступен";
        }
        if (msg.contains("UnknownHost") || msg.contains("ConnectException")
            || msg.contains("SocketTimeout") || msg.contains("timed out")) {
            return "нет соединения с сервером аниме";
        }
        return "не получилось загрузить";
    }

    /** Удобный конструктор фильтров: f("search", q, "types", "MOVIE"). */
    public static Map<String, String> f(String... kv) {
        final LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i] != null && kv[i + 1] != null && !kv[i + 1].isEmpty()) {
                map.put(kv[i], kv[i + 1]);
            }
        }
        return map;
    }
}
