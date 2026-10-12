package org.telegram.messenger.kamigram;

import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;

/**
 * KAMIGRAM_FIREBASE_RTDB_R140 — Firebase Realtime Database вместо серверов
 * Telegram как транспорт сообщений.
 *
 * Здесь только конфигурация и личность клиента:
 *   * адрес базы, ключи проекта (берутся из сборки, меняются в настройках);
 *   * анонимный токен доступа (identitytoolkit / securetoken) — без него базу
 *     с закрытыми правилами не прочитать;
 *   * uid клиента: это Telegram user id текущего аккаунта, поэтому оба
 *     собеседника вычисляют один и тот же ключ комнаты без всякого сервера;
 *   * init/shutdown — поднять или снять реалтайм и фоновый сервис.
 *
 * Дизайн и функционал Telegram не меняются: этот класс ничего не рисует,
 * он лишь говорит транспорту, куда ходить вместо MTProto.
 */
public final class KamiGramFirebase {

    /* ------------------------------------------------------------------ *
     * Конфигурация проекта. Значения вшиваются на этапе сборки
     * (mod/apply-mod.sh: FIREBASE_DB_URL / FIREBASE_API_KEY / …).
     * ------------------------------------------------------------------ */
    public static final String PROJECT_ID = "meow-874ce";
    public static final String DATABASE_URL = "https://meow-874ce-default-rtdb.europe-west1.firebasedatabase.app";
    public static final String API_KEY = "AIzaSyBm0mIvHVznIeF2PoFk6dtdaiT5r877wyA";
    public static final String AUTH_DOMAIN = "meow-874ce.firebaseapp.com";
    public static final String STORAGE_BUCKET = "meow-874ce.firebasestorage.app";
    public static final String SENDER_ID = "471541334599";
    public static final String APP_ID = "1:471541334599:web:567af3e7dbe70a37572762";

    /** Анонимный вход: токен добывается REST-ом, SDK и google-services.json не нужны. */
    private static final String SIGNUP_URL = "https://identitytoolkit.googleapis.com/v1/accounts:signUp";
    private static final String TOKEN_URL = "https://securetoken.googleapis.com/v1/token";

    /** Версия раскладки базы. Меняется — старые узлы просто не читаются. */
    public static final int PROTOCOL = 1;

    /** Корень комнаты: сообщения, «печатает», «прочитано», участники. */
    public static final String ROOT_ROOMS = "rooms";
    /** Личный ящик: указатели на комнаты, в которых есть переписка. */
    public static final String ROOT_INBOX = "inbox";
    /** Присутствие: «в сети» / «был(а) …». */
    public static final String ROOT_PRESENCE = "presence";
    /** Профили: имя и юзернейм, чтобы собеседник видел человека, а не id. */
    public static final String ROOT_USERS = "users";
    /** Служебный узел: версия протокола и время. */
    public static final String ROOT_META = "meta";

    private static volatile String cachedToken;
    private static volatile long cachedTokenExpires;
    private static volatile String refreshToken;
    private static volatile boolean tokenRequested;
    private static volatile long lastDeniedAt;
    private static volatile int streamCount;
    private static volatile long lastWriteAt;
    private static volatile long lastEventAt;

    private KamiGramFirebase() {
    }

    private static void log(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: " + message);
        }
    }

    // ------------------------------------------------------------------ режим

    /** Firebase Realtime включён вместо серверов Telegram. */
    public static boolean enabled() {
        try {
            return KamiGramConfig.value(KamiGramConfig.KEY_FIREBASE_RTDB) && databaseUrl().length() > 0;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return false;
        }
    }

    /** MTProto режется: кроме входа в аккаунт в сеть Telegram ничего не уходит. */
    public static boolean killMtproto() {
        try {
            return enabled() && KamiGramConfig.value(KamiGramConfig.KEY_FIREBASE_KILL_MTPROTO);
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** Вход через серверы Telegram разрешён (без сессии Telegram не существует). */
    public static boolean allowAuth() {
        try {
            return KamiGramConfig.value(KamiGramConfig.KEY_FIREBASE_ALLOW_AUTH);
        } catch (Throwable throwable) {
            return true;
        }
    }

    // ------------------------------------------------------------------ конфиг

    public static String databaseUrl() {
        String value = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_DB_URL, "");
        if (value != null && value.startsWith("http")) {
            return value.trim();
        }
        return DATABASE_URL;
    }

    public static String apiKey() {
        String value = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_API_KEY, "");
        if (value != null && value.length() > 20) {
            return value.trim();
        }
        return API_KEY;
    }

    public static String projectId() {
        return PROJECT_ID;
    }

    /** Короткий адрес базы для подписи в интерфейсе. */
    public static String shortUrl() {
        String value = databaseUrl();
        int index = value.indexOf("://");
        if (index > 0) {
            value = value.substring(index + 3);
        }
        if (value.length() > 46) {
            value = value.substring(0, 43) + "…";
        }
        return value;
    }

    // ------------------------------------------------------------------ личность

    /** Телеграмовский user id текущего аккаунта (0, если сессии нет). */
    public static long myUserId(int account) {
        try {
            return UserConfig.getInstance(account).getClientUserId();
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return 0L;
        }
    }

    /**
     * uid в базе. Для вошедшего аккаунта — его Telegram id, поэтому ключ комнаты
     * обе стороны считают одинаково без обращения к серверу. До входа —
     * установочный id, чтобы реалтайм не падал на экране логина.
     */
    public static String myUid(int account) {
        long userId = myUserId(account);
        if (userId != 0L) {
            return "u" + userId;
        }
        return "i" + installId();
    }

    /** Устойчивый id установки: один на приложение, живёт в настройках. */
    public static String installId() {
        String value = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_INSTALL_ID, "");
        if (value != null && value.length() >= 8) {
            return value;
        }
        value = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        KamiGramConfig.setStringValue(KamiGramConfig.KEY_FIREBASE_INSTALL_ID, value);
        return value;
    }

    public static String uidOfUser(long userId) {
        return "u" + userId;
    }

    // ------------------------------------------------------------------ комнаты

    /**
     * Ключ комнаты по dialog_id Telegram. Одинаков у всех участников:
     * личка — отсортированная пара uid, группа/канал — id чата.
     */
    public static String roomFor(int account, long dialogId) {
        if (dialogId > 0) {
            long me = myUserId(account);
            long other = dialogId;
            if (me == 0L) {
                return "dm_0_" + other;
            }
            return "dm_" + Math.min(me, other) + "_" + Math.max(me, other);
        }
        long chatId = -dialogId;
        if (isChannel(account, chatId)) {
            return "c_" + chatId;
        }
        return "g_" + chatId;
    }

    private static boolean isChannel(int account, long chatId) {
        try {
            org.telegram.tgnet.TLRPC.Chat chat = MessagesController.getInstance(account).getChat(chatId);
            return chat != null && (chat.broadcast || chat.megagroup);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public static boolean isChannelDialog(int account, long dialogId) {
        return dialogId < 0 && isChannel(account, -dialogId);
    }

    public static String roomPath(String room) {
        return ROOT_ROOMS + "/" + room;
    }

    public static String messagePath(String room, int messageId) {
        return ROOT_ROOMS + "/" + room + "/m/" + pad(messageId);
    }

    /** Ключи сообщений нулями вперёд: порядок по ключу = порядок по времени. */
    public static String pad(int messageId) {
        StringBuilder builder = new StringBuilder(Integer.toString(messageId));
        while (builder.length() < 10) {
            builder.insert(0, '0');
        }
        return builder.toString();
    }

    public static int idFromKey(String key) {
        if (key == null) {
            return 0;
        }
        try {
            int index = key.lastIndexOf('/');
            String value = index >= 0 ? key.substring(index + 1) : key;
            return Integer.parseInt(value);
        } catch (Throwable throwable) {
            return 0;
        }
    }

    public static String inboxPath(int account) {
        return ROOT_INBOX + "/" + myUid(account);
    }

    public static String presencePath(int account) {
        return ROOT_PRESENCE + "/" + myUid(account);
    }

    public static String profilePath(int account) {
        return ROOT_USERS + "/" + myUid(account);
    }

    // ------------------------------------------------------------------ доступ

    /** Токен для ?auth=… — только кэш, сеть не блокирует. */
    public static String token() {
        return cachedToken;
    }

    public static boolean hasToken() {
        return cachedToken != null && cachedToken.length() > 0;
    }

    /** Поднять токен (анонимный вход или обновление) — фоном, один раз за период. */
    public static void ensureTokenAsync() {
        if (!enabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (cachedToken != null && now < cachedTokenExpires - 120000L) {
            return;
        }
        if (tokenRequested && now - lastDeniedAt < 20000L) {
            return;
        }
        tokenRequested = true;
        lastDeniedAt = now;
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                try {
                    acquireToken();
                } finally {
                    tokenRequested = false;
                }
            }
        });
    }

    private static void acquireToken() {
        String key = apiKey();
        if (TextUtils.isEmpty(key)) {
            return;
        }
        if (refreshToken == null || refreshToken.length() == 0) {
            refreshToken = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_REFRESH_TOKEN, "");
        }
        String body = null;
        if (refreshToken != null && refreshToken.length() > 0) {
            body = KamiGramRtdb.postFormBlocking(
                TOKEN_URL + "?key=" + key,
                "grant_type=refresh_token&refresh_token=" + refreshToken,
                "application/x-www-form-urlencoded");
            if (body != null) {
                applyToken(body, "id_token", "refresh_token", "expires_in");
                if (cachedToken != null) {
                    return;
                }
            }
        }
        body = KamiGramRtdb.postFormBlocking(SIGNUP_URL + "?key=" + key, "{}", "application/json");
        if (body != null) {
            applyToken(body, "idToken", "refreshToken", "expiresIn");
        }
        log("anonymous token: " + (cachedToken == null ? "нет (работаем без auth)" : "получен"));
    }

    private static void applyToken(String body, String idField, String refreshField, String expiresField) {
        try {
            JSONObject object = new JSONObject(body);
            String id = object.optString(idField, null);
            if (id == null || id.length() == 0) {
                return;
            }
            cachedToken = id;
            KamiGramConfig.setStringValue(KamiGramConfig.KEY_FIREBASE_TOKEN, id);
            String refresh = object.optString(refreshField, null);
            if (refresh != null && refresh.length() > 0) {
                refreshToken = refresh;
                KamiGramConfig.setStringValue(KamiGramConfig.KEY_FIREBASE_REFRESH_TOKEN, refresh);
            }
            long expires = object.optLong(expiresField, 3600L);
            cachedTokenExpires = System.currentTimeMillis() + Math.max(60L, expires) * 1000L;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Восстановить токен из настроек при старте (без сети). */
    public static void restoreToken() {
        try {
            if (cachedToken == null) {
                cachedToken = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_TOKEN, "");
                if (cachedToken != null && cachedToken.length() == 0) {
                    cachedToken = null;
                }
            }
            if (refreshToken == null) {
                refreshToken = KamiGramConfig.getStringValue(KamiGramConfig.KEY_FIREBASE_REFRESH_TOKEN, "");
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** База отказала (401/403/409/412): токен сбрасывается и добывается заново. */
    public static void onRequestDenied(int code) {
        if (code != 401 && code != 403) {
            return;
        }
        cachedToken = null;
        cachedTokenExpires = 0L;
        KamiGramConfig.setStringValue(KamiGramConfig.KEY_FIREBASE_TOKEN, "");
        ensureTokenAsync();
    }

    public static void onStreamConnected(String path) {
        lastEventAt = System.currentTimeMillis();
        streamCount++;
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: реалтайм-поток поднят " + path);
        }
    }

    public static void noteWrite() {
        lastWriteAt = System.currentTimeMillis();
    }

    public static void noteEvent() {
        lastEventAt = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ запуск

    /** Вход в режим Firebase: профиль, присутствие, реалтайм, фоновый сервис. */
    public static void init(final int account) {
        restoreToken();
        if (!enabled()) {
            return;
        }
        ensureTokenAsync();
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                publishProfile(account);
                publishPresence(account, true);
            }
        });
        KamiGramFbRealtime.start(account);
        KamiGramFbService.start();
        log("режим Firebase Realtime поднят, база " + shortUrl());
    }

    /** Выключение режима: снять потоки, сервис и присутствие. */
    public static void shutdown(final int account) {
        try {
            KamiGramFbRealtime.stop(account);
            KamiGramFbService.stop();
            if (enabled()) {
                KamiGramRtdb.post(new Runnable() {
                    @Override
                    public void run() {
                        publishPresence(account, false);
                    }
                });
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Профиль в базе: имя и юзернейм берутся из локального аккаунта Telegram. */
    public static void publishProfile(int account) {
        try {
            long userId = myUserId(account);
            if (userId == 0L) {
                return;
            }
            org.telegram.tgnet.TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
            if (user == null) {
                return;
            }
            JSONObject object = new JSONObject();
            object.put("n", TextUtils.isEmpty(user.first_name) ? "" : user.first_name);
            object.put("l", TextUtils.isEmpty(user.last_name) ? "" : user.last_name);
            object.put("u", TextUtils.isEmpty(user.username) ? "" : user.username);
            object.put("t", System.currentTimeMillis() / 1000L);
            object.put("v", PROTOCOL);
            if (KamiGramRtdb.putBlocking(profilePath(account), object.toString())) {
                noteWrite();
            }
            publishBinding(account);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** «В сети» / «был(а) в сети» — то же, что Telegram шлёт в account.updateStatus. */
    public static void publishPresence(int account, boolean online) {
        try {
            if (myUserId(account) == 0L) {
                return;
            }
            JSONObject object = new JSONObject();
            object.put("on", online);
            object.put("t", System.currentTimeMillis() / 1000L);
            if (KamiGramRtdb.putBlocking(presencePath(account), object.toString())) {
                noteWrite();
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Имя собеседника из базы — для комнат, где локального профиля нет. */
    public static String displayName(JSONObject profile) {
        if (profile == null) {
            return null;
        }
        String first = profile.optString("n", "");
        String last = profile.optString("l", "");
        String name = (first + " " + last).trim();
        if (name.length() == 0) {
            name = profile.optString("u", "");
        }
        return name.length() == 0 ? null : name;
    }

    /**
     * Тумблер в центре Sakura: значение уже сохранено, здесь только поднять
     * или снять транспорт. Никаких диалогов — интерфейс Telegram не меняется.
     */
    public static void onEnabledChanged(boolean value) {
        int account = account();
        if (value) {
            init(account);
            KamiGramFbRealtime.toast("Firebase Realtime включён: сообщения ходят через нашу базу");
        } else {
            shutdown(account);
            KamiGramFbRealtime.toast("Firebase Realtime выключен: сообщения снова через серверы Telegram");
        }
    }

    /** Старт приложения: если режим включён, реалтайм поднимается сразу. */
    public static void onAppStarted(int currentAccount) {
        try {
            if (enabled()) {
                init(currentAccount);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Открыли чат: комната этого чата первой поднимается на реалтайм. */
    public static void onChatOpened(int currentAccount, long dialogId) {
        try {
            if (enabled()) {
                KamiGramFbRealtime.onChatOpened(currentAccount, dialogId);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private static int account() {
        try {
            return UserConfig.selectedAccount;
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * uid анонимного аккаунта Firebase (из JWT-токена, поле user_id). Нужен,
     * чтобы правила базы могли проверить: этот токен действительно принадлежит
     * участнику комнаты. Токен разбирается локально, в сеть ничего не уходит.
     */
    public static String authUid() {
        try {
            String token = cachedToken;
            if (token == null) {
                return null;
            }
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return null;
            }
            String payload = parts[1].replace('-', '+').replace('_', '/');
            switch (payload.length() % 4) {
                case 2:
                    payload += "==";
                    break;
                case 3:
                    payload += "=";
                    break;
                default:
                    break;
            }
            byte[] decoded = android.util.Base64.decode(payload, android.util.Base64.DEFAULT);
            JSONObject claims = new JSONObject(new String(decoded, "UTF-8"));
            return claims.optString("user_id", null);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    /**
     * Привязка анонимного токена к uid Telegram: без этой записи правила базы
     * с проверкой участников не пустят клиента в комнату.
     */
    public static void publishBinding(int account) {
        try {
            String authUid = authUid();
            if (authUid == null || authUid.length() == 0) {
                return;
            }
            JSONObject node = new JSONObject();
            node.put("tg", myUid(account));
            node.put("t", System.currentTimeMillis() / 1000L);
            KamiGramRtdb.putBlocking("bindings/" + authUid, node.toString());
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    // ------------------------------------------------------------------ состояние

    /** Строка состояния для центра Sakura: что живёт, а что нет. */
    public static String statusLine() {
        if (!enabled()) {
            return "выключен — сообщения идут через серверы Telegram";
        }
        StringBuilder builder = new StringBuilder();
        builder.append(killMtproto() ? "MTProto отрезан" : "MTProto разрешён");
        builder.append(", реалтайм: ").append(KamiGramFbRealtime.streamCount()).append(" поток(ов)");
        if (lastEventAt > 0L) {
            long seconds = (System.currentTimeMillis() - lastEventAt) / 1000L;
            builder.append(", событие ").append(seconds).append(" с назад");
        }
        if (!hasToken()) {
            builder.append(", без токена (правила базы должны разрешать доступ)");
        }
        return builder.toString();
    }

    public static long lastEventAt() {
        return lastEventAt;
    }

    public static long lastWriteAt() {
        return lastWriteAt;
    }

    public static int protocol() {
        return PROTOCOL;
    }
}
