package org.telegram.messenger.kamigram.src;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Доступ к каталогу Yummy. Все методы блокирующие — вызывать из фона.
 *
 * Тот же контракт, что у приложения: заголовки ApiClient, точки RemoteApi,
 * порядок вызовов AnimeRepository (деталка — anime/{id}?need_videos=true,
 * пустые videos добираются отдельным запросом videos(animeId)).
 * Ответы — сырые JSONObject: поля читаются через J.*, классы-модели не нужны.
 */
public final class Yani {

    public static final String UA =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36 Kelemnfno/1.2";

    private Yani() {
    }

    private static Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA);
        h.put("Accept", "application/json, text/plain, */*");
        h.put("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.6");
        return h;
    }

    /** Все ответы API Yummy обёрнуты в { response: ... }. */
    private static Object unwrap(String text) throws IOException {
        JSONObject body = Net.parse(text);
        if (body == null) throw new IOException("Пустой ответ сервера");
        String error = J.str(body, "error");
        if (!error.isEmpty()) {
            String title = J.str(body, "error_title");
            throw new IOException(title.isEmpty() ? error : title);
        }
        Object response = body.opt("response");
        if (response == null || JSONObject.NULL.equals(response)) {
            throw new IOException("Сервер вернул пустые данные");
        }
        return response;
    }

    /** Параметры каталога: sort/status/genres/types/limit/offset/q. */
    public static List<JSONObject> list(Map<String, String> params) throws IOException {
        Map<String, String> query = new LinkedHashMap<>();
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) query.put(e.getKey(), e.getValue());
            }
        }
        String text = Net.get(Net.query(Cfg.apiBase() + "anime", query), headers(), 30_000);
        Object response = unwrap(text);
        List<JSONObject> out = new ArrayList<>();
        if (response instanceof JSONArray) {
            JSONArray arr = (JSONArray) response;
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof JSONObject) out.add((JSONObject) el);
            }
        }
        return out;
    }

    public static List<JSONObject> search(String q, int limit) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("q", q);
        p.put("limit", String.valueOf(limit));
        return list(p);
    }

    public static List<JSONObject> byIds(List<Integer> ids) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i : ids) {
            if (sb.length() > 0) sb.append(",");
            sb.append(i);
        }
        Map<String, String> p = new LinkedHashMap<>();
        p.put("ids", sb.toString());
        return list(p);
    }

    /** Полная карточка: /anime/{slugOrId}?need_videos=true. */
    public static JSONObject anime(String slugOrId) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("need_videos", "true");
        String text = Net.get(Net.query(Cfg.apiBase() + "anime/" + Net.enc(slugOrId), p), headers(), 30_000);
        Object response = unwrap(text);
        if (!(response instanceof JSONObject)) throw new IOException("Сервер вернул пустые данные");
        JSONObject data = (JSONObject) response;
        JSONArray videos = J.arr(data, "videos");
        if (videos.length() == 0) {
            try {
                List<JSONObject> fresh = videos(J.intOf(data, "anime_id"));
                videos = new JSONArray();
                for (JSONObject v : fresh) videos.put(v);
                J.put(data, "videos", videos);
            } catch (Exception ignored) {
                J.put(data, "videos", new JSONArray());
            }
        }
        return data;
    }

    public static List<JSONObject> videos(int animeId) throws IOException {
        String text = Net.get(Cfg.apiBase() + "anime/" + animeId + "/videos", headers(), 30_000);
        Object response = unwrap(text);
        List<JSONObject> out = new ArrayList<>();
        if (response instanceof JSONArray) {
            JSONArray arr = (JSONArray) response;
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof JSONObject) out.add((JSONObject) el);
            }
        }
        return out;
    }
}
