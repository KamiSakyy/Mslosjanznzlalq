package org.telegram.messenger.kamigram.src;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Удобный доступ к JSON без динамической типизации.
 * Тот же J из приложения-источника, только поверх org.json
 * (в сборке Telegram нет Gson): имена и поведение методов те же.
 */
public final class J {

    private J() {
    }

    public static JSONObject obj(Object el) {
        return el instanceof JSONObject ? (JSONObject) el : new JSONObject();
    }

    public static JSONObject obj(JSONObject parent, String key) {
        if (parent == null) {
            return new JSONObject();
        }
        Object el = parent.opt(key);
        return el instanceof JSONObject ? (JSONObject) el : new JSONObject();
    }

    public static JSONArray arr(Object el) {
        return el instanceof JSONArray ? (JSONArray) el : new JSONArray();
    }

    public static JSONArray arr(JSONObject parent, String key) {
        if (parent == null) {
            return new JSONArray();
        }
        Object el = parent.opt(key);
        return el instanceof JSONArray ? (JSONArray) el : new JSONArray();
    }

    public static List<JSONObject> list(JSONObject parent, String key) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray a = arr(parent, key);
        for (int i = 0; i < a.length(); i++) {
            Object el = a.opt(i);
            if (el instanceof JSONObject) {
                out.add((JSONObject) el);
            }
        }
        return out;
    }

    public static List<JSONObject> list(JSONArray array) {
        List<JSONObject> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        for (int i = 0; i < array.length(); i++) {
            Object el = array.opt(i);
            if (el instanceof JSONObject) {
                out.add((JSONObject) el);
            }
        }
        return out;
    }

    public static String str(Object el) {
        if (el == null || JSONObject.NULL.equals(el)) {
            return "";
        }
        if (el instanceof String) {
            return (String) el;
        }
        if (el instanceof JSONObject || el instanceof JSONArray) {
            return el.toString();
        }
        return String.valueOf(el);
    }

    public static String str(JSONObject parent, String key) {
        return parent == null ? "" : str(parent.opt(key));
    }

    public static double num(Object el) {
        if (el == null || JSONObject.NULL.equals(el)) {
            return 0;
        }
        try {
            if (el instanceof Number) {
                return ((Number) el).doubleValue();
            }
            return Double.parseDouble(str(el).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    public static double num(JSONObject parent, String key) {
        return parent == null ? 0 : num(parent.opt(key));
    }

    public static int intOf(JSONObject parent, String key) {
        return (int) Math.round(num(parent, key));
    }

    /** Числовое значение из нескольких ключей подряд (первое ненулевое). */
    public static int firstNum(JSONObject parent, String... keys) {
        for (String k : keys) {
            double v = num(parent, k);
            if (v != 0) {
                return (int) Math.round(v);
            }
        }
        return 0;
    }

    public static String firstStr(JSONObject parent, String... keys) {
        for (String k : keys) {
            String v = str(parent, k);
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    public static boolean has(JSONObject parent, String key) {
        return parent != null && parent.has(key) && !parent.isNull(key);
    }

    /** Обход всех строковых значений объекта (например, sources { "720": "http…" }). */
    public static List<Map.Entry<String, Object>> entries(JSONObject parent) {
        List<Map.Entry<String, Object>> out = new ArrayList<>();
        if (parent != null) {
            Iterator<String> keys = parent.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                out.add(new AbstractMap.SimpleImmutableEntry<>(k, parent.opt(k)));
            }
        }
        return out;
    }

    /** Простое значение (не объект и не массив). */
    public static boolean isPrim(Object el) {
        return el != null && !JSONObject.NULL.equals(el)
            && !(el instanceof JSONObject) && !(el instanceof JSONArray);
    }

    /** put без проверяемого исключения (для сборки объектов вручную). */
    public static void put(JSONObject o, String key, Object value) {
        if (o == null || key == null) {
            return;
        }
        try {
            o.put(key, value == null ? JSONObject.NULL : value);
        } catch (JSONException ignored) {
        }
    }
}
