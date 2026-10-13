package org.telegram.messenger.kamigram.src;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Кадры из серий под описанием.
 *
 * Единственный источник — Shikimori, и только по shikimori_id тайтла.
 * Никаких поисков по названию и никаких сторонних баз: любой такой
 * запасной вариант при неточном совпадении показывает кадры чужого
 * аниме. Если Shikimori не ответил — блока кадров просто нет.
 *
 * Важно про формат: в ответе Shikimori поле screenshots — это массив
 * объектов {"original": "/system/screenshots/…", "preview": "…"}, а не
 * массив строк. Пути относительные, хост подставляем сами.
 */
public final class Shots {

    private static final MemCache CACHE = new MemCache();
    private static final MemCache STATUS = new MemCache();
    /** Сколько кадров нужно набрать, чтобы больше не ходить в сеть. */
    private static final int TARGET = 6;
    /** Потолок: больше восьми в ленту всё равно не помещается. */
    private static final int MAX = 8;
    private static final long GOOD_TTL = 12 * 60 * 60_000L;
    private static final long EMPTY_TTL = 60_000L;

    private Shots() {
    }

    public static List<String> fetch(int shikimoriId, int malId) {
        return fetch(shikimoriId, malId, null);
    }

    /**
     * @param shikimoriId id тайтла в Shikimori; без него кадров нет вообще
     * @param malId       не используется, оставлен ради совместимости вызовов
     * @param title       не используется: поиск по названию даёт чужие тайтлы
     */
    public static List<String> fetch(int shikimoriId, int malId, String title) {
        if (shikimoriId <= 0) return new ArrayList<>();

        String key = "shiki_" + shikimoriId;
        List<String> hit = CACHE.get(key, GOOD_TTL);
        if (hit != null && !hit.isEmpty()) return hit;
        // Пустой ответ держим всего минуту: если Shikimori отвиснет, кадры появятся сами.
        if (CACHE.get("empty_" + key, EMPTY_TTL) != null) return new ArrayList<>();

        String encoded = Cfg.s(66) + shikimoriId + ".json%3Flang%3Dru";
        // Канонический API первым: один запрос и полный ответ.
        // Кадры копим, а не берём у первого ответившего: один источник
        // может отдать только часть, а нужно TARGET штук.
        // Зеркала и GraphQL хранят одну и ту же базу Shikimori, поэтому
        // добиваем только пока идут новые кадры; если прямой запрос
        // прошёл, а добавлять нечего — дальше ходить бессмысленно.
        List<String> shots = new ArrayList<>();
        boolean answered = false;

        List<String> rest = shikimori(Cfg.s(50) + shikimoriId + ".json?lang=ru", shikimoriId);
        if (rest != null) {
            answered = true;
            merge(shots, rest);
        }

        if (shots.size() < TARGET) {
            List<String> graph = shikimoriGraph(shikimoriId);
            if (graph != null) {
                answered = true;
                merge(shots, graph);
            }
        }

        // Прямые запросы не прошли вообще — пробуем зеркала и прокси.
        if (shots.size() < TARGET && !answered) {
            List<String> alt = shikimori(Cfg.s(49) + shikimoriId + ".json?lang=ru", shikimoriId);
            if (alt == null) alt = shikimori(Cfg.s(47) + shikimoriId + ".json?lang=ru", shikimoriId);
            if (alt == null) alt = shikimori(Cfg.s(28) + shikimoriId + "?lang=ru", shikimoriId);
            if (alt == null) alt = shikimori(Cfg.s(19) + encoded, shikimoriId);
            if (alt == null) alt = shikimori(Cfg.s(29) + encoded, shikimoriId);
            if (alt != null) merge(shots, alt);
        }

        if (shots.isEmpty()) CACHE.put("empty_" + key, shots);
        else CACHE.put(key, shots);
        return shots;
    }

    /**
     * Точные счётчики серий из Shikimori: [вышло, всего] или null, если ответа нет.
     * Shikimori считает фактически вышедшие серии — в отличие от счётчиков
     * расписания и строк видео у источников, которые умеют завышать заранее.
     */
    public static int[] airedStatus(int shikimoriId) {
        if (shikimoriId <= 0) return null;
        String key = "status_" + shikimoriId;
        Object hit = STATUS.get(key, 5 * 60_000L);
        if (hit instanceof int[]) return (int[]) hit;
        try {
            Map<String, String> headers = Net.baseHeaders(Cfg.s(2), Cfg.s(48));
            headers.put("Accept", "application/json");
            JSONObject json = Net.getJson(Cfg.s(50) + shikimoriId + ".json?lang=ru", headers);
            if (json == null) return null;
            int id = J.intOf(json, "id");
            if (id > 0 && id != shikimoriId) return null;
            int[] res = new int[]{J.intOf(json, "episodes_aired"), J.intOf(json, "episodes")};
            STATUS.put(key, res);
            return res;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Дописываем новые кадры, пропуская повторы; сверх MAX не кладём. */
    private static List<String> merge(List<String> base, List<String> extra) {
        if (extra == null || extra.isEmpty()) return base;
        for (String url : extra) {
            if (base.size() >= MAX) break;
            if (url == null || url.isEmpty()) continue;
            if (base.contains(url)) continue;
            base.add(url);
        }
        return base;
    }

    /**
     * Shikimori REST: /api/animes/{id}.json и его зеркала.
     *
     * Если прокси отдал страницу другого тайтла (id в ответе не наш) —
     * ответ отбрасываем, чужие кадры не показываем.
     */
    private static List<String> shikimori(String url, int expectedId) {
        List<String> out = new ArrayList<>();
        try {
            Map<String, String> headers = Net.baseHeaders(Cfg.s(2), Cfg.s(48));
            headers.put("Accept", "application/json");
            JSONObject json = Net.getJson(url, headers);
            // null — запрос не прошёл, стоит попробовать другое зеркало;
            // пустой список — ответ получен, просто кадров у тайтла мало.
            if (json == null) return null;
            int id = J.intOf(json, "id");
            if (id > 0 && id != expectedId) return null;
            collect(out, J.arr(json, "screenshots"));
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Shikimori GraphQL: те же кадры, но сразу абсолютными ссылками.
     * Нужен как запасной ход, если REST закрыт от мобильных клиентов.
     */
    private static List<String> shikimoriGraph(int shikimoriId) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject q = new JSONObject();
            q.put("query", "{ animes(ids: \"" + shikimoriId
                    + "\") { id screenshots { originalUrl x332Url x166Url } } }");
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            headers.put("User-Agent", Net.CHROME);
            headers.put("Origin", Cfg.s(2));
            String text = Net.postJson(Cfg.s(501), q.toString(), headers);
            if (text == null || text.isEmpty()) return null;
            JSONObject data = J.obj(Net.parse(text), "data");
            if (data == null) return null;
            Object listEl = data.opt("animes");
            if (!(listEl instanceof JSONArray)) return null;
            JSONArray list = (JSONArray) listEl;
            if (list.length() == 0) return out;
            Object firstEl = list.opt(0);
            if (!(firstEl instanceof JSONObject)) return null;
            JSONObject first = (JSONObject) firstEl;
            int id = J.intOf(first, "id");
            if (id > 0 && id != shikimoriId) return null;
            collectGraph(out, J.arr(first, "screenshots"));
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Кадры REST-ответа: объекты с original / preview и относительными путями. */
    private static void collect(List<String> out, JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (el == null || JSONObject.NULL.equals(el)) continue;
            if (el instanceof JSONObject) {
                JSONObject o = (JSONObject) el;
                String v = J.str(o, "original");
                if (v.isEmpty()) v = J.str(o, "preview");
                add(out, v);
            } else if (J.isPrim(el)) {
                // старый формат — просто строка
                add(out, J.str(el));
            }
        }
    }

    /** Кадры GraphQL-ответа: absoluteUrl-поля, берём самое крупное из доступных. */
    private static void collectGraph(List<String> out, JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (!(el instanceof JSONObject)) continue;
            JSONObject o = (JSONObject) el;
            String v = J.str(o, "originalUrl");
            if (v.isEmpty()) v = J.str(o, "x332Url");
            if (v.isEmpty()) v = J.str(o, "x166Url");
            add(out, v);
        }
    }

    private static void add(List<String> out, String v) {
        if (out.size() >= MAX || v == null) return;
        v = v.trim();
        if (v.isEmpty()) return;
        if (v.startsWith("//")) {
            v = "https:" + v;
        } else if (v.startsWith("/")) {
            // Shikimori отдаёт кадры относительными путями: /system/screenshots/…
            v = Cfg.shikimori() + v;
        }
        if (!v.startsWith("http://") && !v.startsWith("https://")) return;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).equals(v)) return;
        }
        out.add(v);
    }
}
