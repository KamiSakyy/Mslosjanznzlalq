package org.telegram.messenger.kamigram;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * r138: локальное хранилище бота @anime (per-account SharedPreferences).
 *
 * История сообщений, списки («Смотрю» / «В планах» / «Отложено»), «Продолжить»,
 * настройки (качество, ожидание ввода) — всё живёт на устройстве и никуда не
 * отправляется. Сервер Telegram о боте не знает.
 */
public final class KamiGramAnimeStore {

    private static final int HISTORY_CAP = 120;

    private static final String K_NEXT_ID = "next_id";
    private static final String K_HIDDEN = "hidden";
    private static final String K_FOLDER = "folder";
    private static final String K_AWAIT = "await";
    private static final String K_AWAIT_ARG = "await_arg";
    private static final String K_QUALITY = "quality";
    private static final String K_HISTORY = "history";
    private static final String K_WATCHING = "list_watching";
    private static final String K_PLANNED = "list_planned";
    private static final String K_POSTPONED = "list_postponed";
    private static final String K_FAV = "list_fav";
    private static final String K_CONTINUE = "continue";

    private KamiGramAnimeStore() {
    }

    // ------------------------------------------------------------------ записи

    /** Одна кнопка: callback (d), ссылка (u) или инлайн в этом чате (si). */
    public static final class Btn {
        public final String t;
        public final String d;
        public final String u;
        /** r142: не null — кнопка инлайн-поиска, значение — запрос в поле. */
        public final String si;

        public Btn(String t, String d, String u, String si) {
            this.t = t == null ? "" : t;
            this.d = d;
            this.u = u;
            this.si = si;
        }

        public static Btn cb(String t, String d) {
            return new Btn(t, d, null, null);
        }

        public static Btn url(String t, String u) {
            return new Btn(t, null, u, null);
        }

        public static Btn sw(String t, String query) {
            return new Btn(t, null, null, query == null ? "" : query);
        }
    }

    /** Цитата (blockquote) поверх текста. */
    public static final class Quote {
        public final int offset;
        public final int length;

        public Quote(int offset, int length) {
            this.offset = offset;
            this.length = length;
        }
    }

    /** Сохранённое сообщение: текст + цитаты + клавиатура. */
    public static final class Msg {
        public Msg() {
        }

        public int id;
        public boolean out;
        public int date;
        public String text = "";
        public final List<Quote> quotes = new ArrayList<>();
        /** Инлайн-клавиатура: ряды кнопок (null — нет). */
        public List<List<Btn>> inline;
        /** Обычная (reply) клавиатура: ряды подписей (null — нет). */
        public List<List<String>> reply;
        public String replyPlaceholder = "";
        /** r140: фото (null — текстовое). Координаты родного хранилища. */
        public ArrayList<KamiGramAnimePhoto.PSize> photo;
        /** r140: откуда взята картинка (для справки). */
        public String photoUrl = "";
        /** r141: прикреплённое видео серии (0 — не видео). */
        public long videoDoc;
        public int videoW;
        public int videoH;
        public int videoDur;
        public String videoName = "";
        /** r141: поток серии (пережить перезапуск; протух — сетка обновит). */
        public String videoUrl = "";
        /** r146: номер серии, вес, тип потока, источник, скачанный файл. */
        public int videoOrd;
        public long videoSize;
        public String videoKind = "";
        public String videoReferer = "";
        public String videoLocal = "";
    }

    /** Элемент списков: релиз + прогресс. */
    public static final class Entry {
        public Entry() {
        }

        public int id;
        public String name = "";
        public int episode;
        public int total;
        public long at;
        /** Избранное: сезон, дата следующей серии, слать ли вести (1/0). */
        public String season = "";
        public long nextDate;
        public int notify = 1;
    }

    // ------------------------------------------------------------------ prefs

    private static SharedPreferences prefs(int account) {
        final Context ctx = ApplicationLoader.applicationContext;
        return ctx.getSharedPreferences("kamigram_anime_" + account, Context.MODE_PRIVATE);
    }

    public static int nextId(int account) {
        final SharedPreferences p = prefs(account);
        int id = p.getInt(K_NEXT_ID, 1);
        if (id < 1) {
            id = 1;
        }
        p.edit().putInt(K_NEXT_ID, id + 1).apply();
        return id;
    }

    public static boolean isHidden(int account) {
        try {
            return prefs(account).getBoolean(K_HIDDEN, false);
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static void setHidden(int account, boolean hidden) {
        try {
            prefs(account).edit().putBoolean(K_HIDDEN, hidden).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static int folder(int account) {
        try {
            return prefs(account).getInt(K_FOLDER, 0);
        } catch (Throwable ignore) {
            return 0;
        }
    }

    public static void setFolder(int account, int folderId) {
        try {
            prefs(account).edit().putInt(K_FOLDER, folderId).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Что ждём от пользователя: "" / "search" / "goto:<releaseId>". */
    public static String await(int account) {
        try {
            return prefs(account).getString(K_AWAIT, "");
        } catch (Throwable ignore) {
            return "";
        }
    }

    public static void setAwait(int account, String value) {
        try {
            prefs(account).edit().putString(K_AWAIT, value == null ? "" : value).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Предпочитаемое качество: max / 1080 / 720 / 480. */
    public static String quality(int account) {
        try {
            final String q = prefs(account).getString(K_QUALITY, "max");
            return q == null || q.isEmpty() ? "max" : q;
        } catch (Throwable ignore) {
            return "max";
        }
    }

    public static void setQuality(int account, String q) {
        try {
            prefs(account).edit().putString(K_QUALITY, q == null ? "max" : q).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------------ история

    public static List<Msg> history(int account) {
        final ArrayList<Msg> out = new ArrayList<>();
        try {
            final String raw = prefs(account).getString(K_HISTORY, "[]");
            final JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                final Msg m = new Msg();
                m.id = o.optInt("i", 0);
                m.out = o.optInt("o", 0) == 1;
                m.date = o.optInt("d", 0);
                m.text = o.optString("t", "");
                final JSONArray qa = o.optJSONArray("e");
                if (qa != null) {
                    for (int j = 0; j < qa.length(); j++) {
                        final JSONArray pair = qa.optJSONArray(j);
                        if (pair != null && pair.length() >= 2) {
                            m.quotes.add(new Quote(pair.optInt(0), pair.optInt(1)));
                        }
                    }
                }
                final JSONArray kb = o.optJSONArray("k");
                if (kb != null) {
                    m.inline = new ArrayList<>();
                    for (int r = 0; r < kb.length(); r++) {
                        final JSONArray row = kb.optJSONArray(r);
                        final ArrayList<Btn> buttons = new ArrayList<>();
                        if (row != null) {
                            for (int b = 0; b < row.length(); b++) {
                                final JSONObject bo = row.optJSONObject(b);
                                if (bo == null) {
                                    continue;
                                }
                                buttons.add(new Btn(bo.optString("t", ""),
                                    bo.has("d") ? bo.optString("d", "") : null,
                                    bo.has("u") ? bo.optString("u", "") : null,
                                    bo.has("si") ? bo.optString("si", "") : null));
                            }
                        }
                        if (!buttons.isEmpty()) {
                            m.inline.add(buttons);
                        }
                    }
                    if (m.inline.isEmpty()) {
                        m.inline = null;
                    }
                }
                final JSONArray rk = o.optJSONArray("rk");
                if (rk != null) {
                    m.reply = new ArrayList<>();
                    for (int r = 0; r < rk.length(); r++) {
                        final JSONArray row = rk.optJSONArray(r);
                        final ArrayList<String> labels = new ArrayList<>();
                        if (row != null) {
                            for (int b = 0; b < row.length(); b++) {
                                labels.add(row.optString(b, ""));
                            }
                        }
                        if (!labels.isEmpty()) {
                            m.reply.add(labels);
                        }
                    }
                    if (m.reply.isEmpty()) {
                        m.reply = null;
                    } else {
                        m.replyPlaceholder = o.optString("rp", "");
                    }
                }
                final JSONArray pa = o.optJSONArray("p");
                if (pa != null && pa.length() > 0) {
                    m.photo = new ArrayList<>();
                    for (int j = 0; j < pa.length(); j++) {
                        final JSONArray a = pa.optJSONArray(j);
                        if (a == null || a.length() < 7) {
                            continue;
                        }
                        final KamiGramAnimePhoto.PSize ps =
                            new KamiGramAnimePhoto.PSize();
                        ps.type = a.optString(0, "x");
                        ps.w = a.optInt(1);
                        ps.h = a.optInt(2);
                        ps.size = a.optInt(3);
                        ps.volume = a.optLong(4);
                        ps.dc = a.optInt(5);
                        ps.local = a.optInt(6);
                        if (ps.w > 0 && ps.h > 0) {
                            m.photo.add(ps);
                        }
                    }
                    if (m.photo.isEmpty()) {
                        m.photo = null;
                    } else {
                        m.photoUrl = o.optString("pu", "");
                    }
                }
                m.videoDoc = o.optLong("vd", 0);
                m.videoW = o.optInt("vw", 0);
                m.videoH = o.optInt("vh", 0);
                m.videoDur = o.optInt("vt", 0);
                m.videoName = o.optString("vn", "");
                m.videoUrl = o.optString("vu", "");
                m.videoOrd = o.optInt("vo", 0);
                m.videoSize = o.optLong("vs", 0);
                m.videoKind = o.optString("vk", "");
                m.videoReferer = o.optString("vr", "");
                m.videoLocal = o.optString("vl", "");
                if (m.id > 0 && m.date > 0) {
                    out.add(m);
                }
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return out;
    }

    public static void appendMsg(int account, Msg m) {
        try {
            final List<Msg> list = history(account);
            // дедуп по id (защита от двойных вставок при гонках)
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id == m.id) {
                    list.remove(i);
                    break;
                }
            }
            list.add(m);
            while (list.size() > HISTORY_CAP) {
                list.remove(0);
            }
            saveHistory(account, list);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Перезаписать сообщение на месте (правка, не новое). */
    public static boolean updateMsg(int account, Msg m) {
        try {
            if (m == null) {
                return false;
            }
            final List<Msg> list = history(account);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id == m.id) {
                    list.set(i, m);
                    saveHistory(account, list);
                    return true;
                }
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return false;
    }

    private static void saveHistory(int account, List<Msg> list) {
        try {
            final JSONArray arr = new JSONArray();
            for (Msg s : list) {
                final JSONObject o = new JSONObject();
                o.put("i", s.id);
                o.put("o", s.out ? 1 : 0);
                o.put("d", s.date);
                o.put("t", s.text);
                if (!s.quotes.isEmpty()) {
                    final JSONArray qa = new JSONArray();
                    for (Quote q : s.quotes) {
                        qa.put(new JSONArray().put(q.offset).put(q.length));
                    }
                    o.put("e", qa);
                }
                if (s.photo != null && !s.photo.isEmpty()) {
                    final JSONArray pa = new JSONArray();
                    for (KamiGramAnimePhoto.PSize ps : s.photo) {
                        if (ps == null || ps.w <= 0 || ps.h <= 0) {
                            continue;
                        }
                        pa.put(new JSONArray().put(ps.type).put(ps.w).put(ps.h)
                            .put(ps.size).put(ps.volume).put(ps.dc).put(ps.local));
                    }
                    if (pa.length() > 0) {
                        o.put("p", pa);
                        o.put("pu", s.photoUrl == null ? "" : s.photoUrl);
                    }
                }
                if (s.videoDoc != 0) {
                    o.put("vd", s.videoDoc);
                    o.put("vw", s.videoW);
                    o.put("vh", s.videoH);
                    o.put("vt", s.videoDur);
                    o.put("vn", s.videoName == null ? "" : s.videoName);
                    o.put("vu", s.videoUrl == null ? "" : s.videoUrl);
                    o.put("vo", s.videoOrd);
                    o.put("vs", s.videoSize);
                    o.put("vk", s.videoKind == null ? "" : s.videoKind);
                    o.put("vr", s.videoReferer == null ? "" : s.videoReferer);
                    o.put("vl", s.videoLocal == null ? "" : s.videoLocal);
                }
                if (s.inline != null && !s.inline.isEmpty()) {
                    final JSONArray kb = new JSONArray();
                    for (List<Btn> row : s.inline) {
                        final JSONArray jr = new JSONArray();
                        for (Btn b : row) {
                            final JSONObject bo = new JSONObject();
                            bo.put("t", b.t);
                            if (b.d != null) {
                                bo.put("d", b.d);
                            }
                            if (b.u != null) {
                                bo.put("u", b.u);
                            }
                            if (b.si != null) {
                                bo.put("si", b.si);
                            }
                            jr.put(bo);
                        }
                        kb.put(jr);
                    }
                    o.put("k", kb);
                }
                if (s.reply != null && !s.reply.isEmpty()) {
                    final JSONArray rk = new JSONArray();
                    for (List<String> row : s.reply) {
                        final JSONArray jr = new JSONArray();
                        for (String label : row) {
                            jr.put(label);
                        }
                        rk.put(jr);
                    }
                    o.put("rk", rk);
                    if (s.replyPlaceholder != null && !s.replyPlaceholder.isEmpty()) {
                        o.put("rp", s.replyPlaceholder);
                    }
                }
                arr.put(o);
            }
            prefs(account).edit().putString(K_HISTORY, arr.toString()).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Удалить сообщения по id (пользователь стёр их в чате). */
    public static void deleteIds(int account, List<Integer> ids) {
        try {
            if (ids == null || ids.isEmpty()) {
                return;
            }
            final List<Msg> list = history(account);
            boolean changed = false;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (ids.contains(list.get(i).id)) {
                    list.remove(i);
                    changed = true;
                }
            }
            if (!changed) {
                return;
            }
            final JSONArray arr = new JSONArray();
            for (Msg s : list) {
                final JSONObject o = new JSONObject();
                o.put("i", s.id);
                o.put("o", s.out ? 1 : 0);
                o.put("d", s.date);
                o.put("t", s.text);
                if (!s.quotes.isEmpty()) {
                    final JSONArray qa = new JSONArray();
                    for (Quote q : s.quotes) {
                        qa.put(new JSONArray().put(q.offset).put(q.length));
                    }
                    o.put("e", qa);
                }
                if (s.photo != null && !s.photo.isEmpty()) {
                    final JSONArray pa = new JSONArray();
                    for (KamiGramAnimePhoto.PSize ps : s.photo) {
                        if (ps == null || ps.w <= 0 || ps.h <= 0) {
                            continue;
                        }
                        pa.put(new JSONArray().put(ps.type).put(ps.w).put(ps.h)
                            .put(ps.size).put(ps.volume).put(ps.dc).put(ps.local));
                    }
                    if (pa.length() > 0) {
                        o.put("p", pa);
                        o.put("pu", s.photoUrl == null ? "" : s.photoUrl);
                    }
                }
                if (s.videoDoc != 0) {
                    o.put("vd", s.videoDoc);
                    o.put("vw", s.videoW);
                    o.put("vh", s.videoH);
                    o.put("vt", s.videoDur);
                    o.put("vn", s.videoName == null ? "" : s.videoName);
                    o.put("vu", s.videoUrl == null ? "" : s.videoUrl);
                    o.put("vo", s.videoOrd);
                    o.put("vs", s.videoSize);
                    o.put("vk", s.videoKind == null ? "" : s.videoKind);
                    o.put("vr", s.videoReferer == null ? "" : s.videoReferer);
                    o.put("vl", s.videoLocal == null ? "" : s.videoLocal);
                }
                if (s.inline != null && !s.inline.isEmpty()) {
                    final JSONArray kb = new JSONArray();
                    for (List<Btn> row : s.inline) {
                        final JSONArray jr = new JSONArray();
                        for (Btn b : row) {
                            final JSONObject bo = new JSONObject();
                            bo.put("t", b.t);
                            if (b.d != null) {
                                bo.put("d", b.d);
                            }
                            if (b.u != null) {
                                bo.put("u", b.u);
                            }
                            if (b.si != null) {
                                bo.put("si", b.si);
                            }
                            jr.put(bo);
                        }
                        kb.put(jr);
                    }
                    o.put("k", kb);
                }
                if (s.reply != null && !s.reply.isEmpty()) {
                    final JSONArray rk = new JSONArray();
                    for (List<String> row : s.reply) {
                        final JSONArray jr = new JSONArray();
                        for (String label : row) {
                            jr.put(label);
                        }
                        rk.put(jr);
                    }
                    o.put("rk", rk);
                    if (s.replyPlaceholder != null && !s.replyPlaceholder.isEmpty()) {
                        o.put("rp", s.replyPlaceholder);
                    }
                }
                arr.put(o);
            }
            prefs(account).edit().putString(K_HISTORY, arr.toString()).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static void clearHistory(int account) {
        try {
            final SharedPreferences.Editor e = prefs(account).edit();
            e.putString(K_HISTORY, "[]");
            e.putInt(K_NEXT_ID, 1);
            e.apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------------ списки

    private static Map<Integer, Entry> readMap(int account, String key) {
        final LinkedHashMap<Integer, Entry> out = new LinkedHashMap<>();
        try {
            final String raw = prefs(account).getString(key, "{}");
            final JSONObject o = new JSONObject(raw);
            final Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                final String k = keys.next();
                final JSONObject v = o.optJSONObject(k);
                if (v == null) {
                    continue;
                }
                try {
                    final Entry e = new Entry();
                    e.id = Integer.parseInt(k);
                    e.name = v.optString("n", "");
                    e.episode = v.optInt("e", 0);
                    e.total = v.optInt("t", 0);
                    e.at = v.optLong("at", 0);
                    e.season = v.optString("s", "");
                    e.nextDate = v.optLong("nx", 0);
                    e.notify = v.optInt("nt", 1);
                    out.put(e.id, e);
                } catch (Throwable ignore) {
                }
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return out;
    }

    private static void writeMap(int account, String key, Map<Integer, Entry> map) {
        try {
            final JSONObject o = new JSONObject();
            for (Map.Entry<Integer, Entry> kv : map.entrySet()) {
                final JSONObject v = new JSONObject();
                v.put("n", kv.getValue().name);
                v.put("e", kv.getValue().episode);
                v.put("t", kv.getValue().total);
                v.put("at", kv.getValue().at);
                v.put("s", kv.getValue().season);
                v.put("nx", kv.getValue().nextDate);
                v.put("nt", kv.getValue().notify);
                o.put(String.valueOf(kv.getKey()), v);
            }
            prefs(account).edit().putString(key, o.toString()).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static String listKey(String list) {
        if ("fav".equals(list)) {
            return K_FAV;
        }
        if ("planned".equals(list)) {
            return K_PLANNED;
        }
        if ("postponed".equals(list)) {
            return K_POSTPONED;
        }
        return K_WATCHING;
    }

    /** Переключить релиз в списке. Возвращает true, если теперь в списке. */
    public static boolean toggleList(int account, String list, int releaseId, String name, int total) {
        final String key = listKey(list);
        final Map<Integer, Entry> map = readMap(account, key);
        final boolean now;
        if (map.containsKey(releaseId)) {
            map.remove(releaseId);
            now = false;
        } else {
            final Entry e = new Entry();
            e.id = releaseId;
            e.name = name == null ? "" : name;
            e.total = total;
            e.at = System.currentTimeMillis();
            map.put(releaseId, e);
            now = true;
        }
        writeMap(account, key, map);
        return now;
    }

    public static boolean inList(int account, String list, int releaseId) {
        return readMap(account, listKey(list)).containsKey(releaseId);
    }

    public static List<Entry> listEntries(int account, String list) {
        return new ArrayList<>(readMap(account, listKey(list)).values());
    }

    public static int listCount(int account, String list) {
        return readMap(account, listKey(list)).size();
    }

    public static void removeFromList(int account, String list, int releaseId) {
        final String key = listKey(list);
        final Map<Integer, Entry> map = readMap(account, key);
        if (map.remove(releaseId) != null) {
            writeMap(account, key, map);
        }
    }

    /** Положить в избранное со счётчиком вышедших серий. */
    public static void addFav(int account, int releaseId, String title, String season,
                             int total, int aired) {
        final Map<Integer, Entry> map = readMap(account, K_FAV);
        final Entry e = new Entry();
        e.id = releaseId;
        e.name = title == null ? "" : title;
        e.season = season == null ? "" : season;
        e.total = total;
        e.episode = Math.max(0, aired);
        e.notify = 1;
        e.at = System.currentTimeMillis();
        map.put(releaseId, e);
        writeMap(account, K_FAV, map);
    }

    /** Обновить счётчик серий избранного (вести уже отправлены отдельно). */
    public static void updateFavState(int account, int releaseId, int aired, long nextDate) {
        final Map<Integer, Entry> map = readMap(account, K_FAV);
        final Entry e = map.get(releaseId);
        if (e == null) {
            return;
        }
        e.episode = Math.max(e.episode, aired);
        e.nextDate = nextDate;
        writeMap(account, K_FAV, map);
    }

    // ------------------------------------------------------------------ «продолжить»

    public static void markContinue(int account, int releaseId, String name, int episode, int total) {
        final Map<Integer, Entry> map = readMap(account, K_CONTINUE);
        final Entry e = new Entry();
        e.id = releaseId;
        e.name = name == null ? "" : name;
        e.episode = episode;
        e.total = total;
        e.at = System.currentTimeMillis();
        map.put(releaseId, e);
        // держим последние 30
        while (map.size() > 30) {
            Integer oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<Integer, Entry> kv : map.entrySet()) {
                if (kv.getValue().at < oldestAt) {
                    oldestAt = kv.getValue().at;
                    oldest = kv.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            map.remove(oldest);
        }
        writeMap(account, K_CONTINUE, map);
    }

    public static List<Entry> continueEntries(int account) {
        final List<Entry> out = new ArrayList<>(readMap(account, K_CONTINUE).values());
        for (int i = 0; i < out.size(); i++) {
            for (int j = i + 1; j < out.size(); j++) {
                if (out.get(j).at > out.get(i).at) {
                    final Entry tmp = out.get(i);
                    out.set(i, out.get(j));
                    out.set(j, tmp);
                }
            }
        }
        return out;
    }

    public static Entry continueEntry(int account, int releaseId) {
        return readMap(account, K_CONTINUE).get(releaseId);
    }
}
