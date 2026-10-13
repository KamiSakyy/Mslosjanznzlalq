/*
 * KAMIGRAM_FIREBASE_AUTH_R140 - регистрация и вход через ПОЧТУ И ПАРОЛЬ.
 *
 * Firebase Authentication (Identity Toolkit REST, тот же apiKey, что и у RTDB):
 *   POST https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=API_KEY
 *        {"email":"...","password":"...","returnSecureToken":true}
 *   POST https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=API_KEY
 *        {"email":"...","password":"...","returnSecureToken":true}
 *   POST https://securetoken.googleapis.com/v1/token?key=API_KEY
 *        grant_type=refresh_token&refresh_token=...
 *
 * Ответы: {"idToken","refreshToken","expiresIn","localId"} (в signIn ещё "email").
 * idToken - JWT, его uid нужен правилам RTDB (bindings/<uid>); localId и есть этот uid.
 *
 * Анонимного входа НЕТ: пользователь обязан создать аккаунт (почта + пароль) или войти
 * в существующий. Пароль нигде не сохраняется - только email, refreshToken и idToken.
 */
package org.telegram.messenger.kamigram;

import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class KamiGramFbAuth {

    /* ключи в общем конфиге Sakura (пароль НЕ хранится) */
    public static final String KEY_EMAIL = "fb_auth_email";
    public static final String KEY_UID = "fb_auth_uid";
    public static final String KEY_TOKEN = "fb_auth_token";
    public static final String KEY_REFRESH = "fb_auth_refresh";
    public static final String KEY_EXPIRES = "fb_auth_expires";

    private static final String ID_URL = "https://identitytoolkit.googleapis.com/v1/";
    private static final String TOKEN_URL = "https://securetoken.googleapis.com/v1/token";
    /* на сколько раньше истечения обновляем токен */
    private static final long REFRESH_AHEAD_MS = 5 * 60 * 1000L;
    /* период фоновой проверки токена */
    private static final long CHECK_PERIOD_MIN = 15L;

    public interface Callback {
        void onResult(boolean ok, String message);
    }

    private static ScheduledExecutorService exec;
    private static final AtomicBoolean busy = new AtomicBoolean(false);
    private static volatile long started = 0L;

    private KamiGramFbAuth() {
    }

    /* ------------------------------------------------------------------ состояние */

    public static boolean signedIn() {
        return !TextUtils.isEmpty(KamiGramConfig.getStringValue(KEY_REFRESH, ""));
    }

    public static String email() {
        return KamiGramConfig.getStringValue(KEY_EMAIL, "");
    }

    public static String uid() {
        return KamiGramConfig.getStringValue(KEY_UID, "");
    }

    /** idToken для REST-запросов к RTDB (пустая строка, если аккаунта нет). */
    public static String token() {
        String token = KamiGramConfig.getStringValue(KEY_TOKEN, "");
        if (expiresSoon() && signedIn()) {
            refreshNow(null);
        }
        return token;
    }

    private static boolean expiresSoon() {
        String expires = KamiGramConfig.getStringValue(KEY_EXPIRES, "0");
        long ms;
        try {
            ms = Long.parseLong(expires);
        } catch (Throwable ignore) {
            ms = 0L;
        }
        return System.currentTimeMillis() + REFRESH_AHEAD_MS >= ms;
    }

    /* ------------------------------------------------------------------ вход и регистрация */

    /** Вход по почте и паролю. */
    public static void signIn(final String email, final String password, final Callback callback) {
        submit("signInWithPassword", email, password, callback);
    }

    /**
     * Одно нажатие «ПРОДОЛЖИТЬ» на экране входа: сначала пробуем войти по почте
     * и паролю, а если база отвечает EMAIL_NOT_FOUND - сразу регистрируем этот же
     * адрес. Отдельного экрана регистрации нет, как нет его и в Telegram: ввёл
     * данные - и ты внутри.
     */
    public static void signInOrSignUp(final String email, final String password, final Callback callback) {
        final String mail = email == null ? "" : email.trim();
        if (!mail.contains("@")) {
            report(callback, false, "Некорректный адрес почты");
            return;
        }
        if (password == null || password.length() < 6) {
            report(callback, false, "Пароль должен быть не короче 6 символов");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            report(callback, false, "Подождите, идёт предыдущий запрос");
            return;
        }
        executor().execute(new Runnable() {
            @Override
            public void run() {
                boolean created = false;
                try {
                    JSONObject json;
                    try {
                        json = attempt("signInWithPassword", mail, password);
                    } catch (FirebaseAuthException e) {
                        if (!e.raw.contains("EMAIL_NOT_FOUND")) {
                            report(callback, false, e.getMessage());
                            return;
                        }
                        json = attempt("signUp", mail, password);
                        created = true;
                    }
                    if (apply(json, mail)) {
                        report(callback, true, created ? "Аккаунт создан: " + mail : "Аккаунт: " + mail);
                    } else {
                        report(callback, false, "Firebase не выдал токен");
                    }
                } catch (FirebaseAuthException e) {
                    report(callback, false, e.getMessage());
                } catch (Throwable e) {
                    report(callback, false, "Ошибка сети: " + e.getClass().getSimpleName());
                } finally {
                    busy.set(false);
                }
            }
        });
    }

    /** Регистрация нового аккаунта (почта + пароль). */
    public static void signUp(final String email, final String password, final Callback callback) {
        submit("signUp", email, password, callback);
    }

    private static void submit(final String method, final String email, final String password, final Callback callback) {
        final String mail = email == null ? "" : email.trim();
        if (!mail.contains("@")) {
            report(callback, false, "Некорректный адрес почты");
            return;
        }
        if (password == null || password.length() < 6) {
            report(callback, false, "Пароль должен быть не короче 6 символов");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            report(callback, false, "Подождите, идёт предыдущий запрос");
            return;
        }
        executor().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (apply(attempt(method, mail, password), mail)) {
                        report(callback, true, "Аккаунт: " + mail);
                    } else {
                        report(callback, false, "Firebase не выдал токен");
                    }
                } catch (FirebaseAuthException e) {
                    report(callback, false, e.getMessage());
                } catch (Throwable e) {
                    report(callback, false, "Ошибка сети: " + e.getClass().getSimpleName());
                } finally {
                    busy.set(false);
                }
            }
        });
    }

    /** Выход из аккаунта Firebase (локальные токены стираются). */
    public static void signOut() {
        save("", "", "", "", 0L);
        if (exec != null) {
            exec.shutdownNow();
            exec = null;
            started = 0L;
        }
    }

    /** Обновление idToken по refreshToken. */
    public static void refreshNow(final Callback callback) {
        final String refreshToken = KamiGramConfig.getStringValue(KEY_REFRESH, "");
        if (TextUtils.isEmpty(refreshToken)) {
            report(callback, false, "Нет аккаунта Firebase");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        executor().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = TOKEN_URL + "?key=" + KamiGramFirebase.API_KEY;
                    String payload = "grant_type=refresh_token&refresh_token=" + refreshToken;
                    String answer = httpPost(url, payload, "application/x-www-form-urlencoded");
                    JSONObject json = new JSONObject(answer);
                    String idToken = json.optString("id_token", "");
                    String newRefresh = json.optString("refresh_token", refreshToken);
                    String userId = json.optString("user_id", KamiGramConfig.getStringValue(KEY_UID, ""));
                    if (TextUtils.isEmpty(idToken)) {
                        report(callback, false, "Firebase не обновил токен");
                        return;
                    }
                    long expiresIn = json.optLong("expires_in", 3600L);
                    save(KamiGramConfig.getStringValue(KEY_EMAIL, ""), userId, idToken, newRefresh,
                            System.currentTimeMillis() + expiresIn * 1000L);
                    report(callback, true, null);
                } catch (FirebaseAuthException e) {
                    report(callback, false, e.getMessage());
                } catch (Throwable e) {
                    report(callback, false, "Ошибка сети: " + e.getClass().getSimpleName());
                } finally {
                    busy.set(false);
                }
            }
        });
    }

    /** Старт после входа: периодическая проверка токена. */
    public static void start() {
        if (!signedIn() || started > 0L) {
            return;
        }
        started = System.currentTimeMillis();
        if (expiresSoon()) {
            refreshNow(null);
        }
        executor().scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                if (expiresSoon()) {
                    refreshNow(null);
                }
            }
        }, CHECK_PERIOD_MIN, CHECK_PERIOD_MIN, TimeUnit.MINUTES);
    }

    /** Токен пригоден (не истёк) - вызывается перед публикацией в RTDB. */
    public static boolean tokenUsable() {
        return signedIn() && !expiresSoon();
    }

    private static void save(String email, String uid, String token, String refresh, long expiresAt) {
        KamiGramConfig.setStringValue(KEY_EMAIL, email == null ? "" : email);
        KamiGramConfig.setStringValue(KEY_UID, uid == null ? "" : uid);
        KamiGramConfig.setStringValue(KEY_TOKEN, token == null ? "" : token);
        KamiGramConfig.setStringValue(KEY_REFRESH, refresh == null ? "" : refresh);
        KamiGramConfig.setStringValue(KEY_EXPIRES, String.valueOf(expiresAt));
    }

    private static void report(Callback callback, boolean ok, String message) {
        if (callback == null) {
            return;
        }
        try {
            callback.onResult(ok, message);
        } catch (Throwable ignore) {
            KamiGramLog.e(ignore);
        }
    }

    private static ScheduledExecutorService executor() {
        ScheduledExecutorService e = exec;
        if (e == null) {
            synchronized (KamiGramFbAuth.class) {
                e = exec;
                if (e == null) {
                    e = Executors.newSingleThreadScheduledExecutor();
                    exec = e;
                }
            }
        }
        return e;
    }

    /* ------------------------------------------------------------------ HTTP + ошибки */

    private static final class FirebaseAuthException extends Exception {
        /** Сырой код Firebase (EMAIL_NOT_FOUND, EMAIL_EXISTS, …) - по нему решаем, что делать. */
        final String raw;

        FirebaseAuthException(String message, String raw) {
            super(message);
            this.raw = raw == null ? "" : raw;
        }
    }

    private static String httpPost(String url, String payload, String contentType) throws Throwable {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", contentType);
            connection.setRequestProperty("Accept", "application/json");
            OutputStream out = connection.getOutputStream();
            try {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignore) {
                }
            }
            int code = connection.getResponseCode();
            InputStream in;
            if (code >= 200 && code < 300) {
                in = connection.getInputStream();
            } else {
                in = connection.getErrorStream();
                if (in == null) {
                    in = connection.getInputStream();
                }
            }
            String body = readAll(in);
            if (code < 200 || code >= 300) {
                throw new FirebaseAuthException(errorText(body), errorCode(body));
            }
            return body;
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static String readAll(InputStream in) throws Throwable {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        try {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignore) {
            }
        }
        return out.toString("UTF-8");
    }

    /** Один запрос к Identity Toolkit: accounts:signUp или accounts:signInWithPassword. */
    private static JSONObject attempt(String method, String mail, String password) throws Throwable {
        JSONObject body = new JSONObject();
        body.put("email", mail);
        body.put("password", password);
        body.put("returnSecureToken", true);
        String url = ID_URL + "accounts:" + method + "?key=" + KamiGramFirebase.API_KEY;
        return new JSONObject(httpPost(url, body.toString(), "application/json"));
    }

    /** Сохранить сессию из ответа Firebase. false - если токена нет. */
    private static boolean apply(JSONObject json, String mail) {
        String idToken = json.optString("idToken", "");
        String refreshToken = json.optString("refreshToken", "");
        String localId = json.optString("localId", "");
        if (TextUtils.isEmpty(idToken) || TextUtils.isEmpty(refreshToken)) {
            return false;
        }
        long expiresIn = json.optLong("expiresIn", 3600L);
        save(mail, localId, idToken, refreshToken, System.currentTimeMillis() + expiresIn * 1000L);
        return true;
    }

    /** Сырой код ошибки Firebase, до перевода на русский. */
    public static String errorCode(String body) {
        try {
            JSONObject error = new JSONObject(body).optJSONObject("error");
            if (error != null) {
                String message = error.optString("message", "");
                int space = message.indexOf(' ');
                return (space > 0 && space < 40 ? message.substring(0, space) : message).toUpperCase();
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    /** Ошибки Firebase Identity Toolkit на русском. */
    public static String errorText(String body) {
        String code = "";
        try {
            JSONObject json = new JSONObject(body);
            JSONObject error = json.optJSONObject("error");
            if (error != null) {
                code = error.optString("message", "");
            }
        } catch (Throwable ignore) {
        }
        if (TextUtils.isEmpty(code)) {
            return "Firebase отклонил запрос";
        }
        String clean = code;
        int space = clean.indexOf(' ');
        if (space > 0 && space < 40) {
            clean = clean.substring(0, space);
        }
        clean = clean.toUpperCase();
        if (clean.contains("EMAIL_EXISTS")) {
            return "Эта почта уже зарегистрирована - войдите";
        }
        if (clean.contains("INVALID_LOGIN_CREDENTIALS") || clean.contains("WRONG_PASSWORD")
                || clean.contains("INVALID_PASSWORD") || clean.contains("USER_DISABLED")) {
            return "Неверная почта или пароль";
        }
        if (clean.contains("EMAIL_NOT_FOUND")) {
            return "Аккаунт с такой почтой не найден";
        }
        if (clean.contains("WEAK_PASSWORD")) {
            return "Слишком простой пароль (нужно минимум 6 символов)";
        }
        if (clean.contains("INVALID_EMAIL")) {
            return "Некорректный адрес почты";
        }
        if (clean.contains("TOO_MANY_ATTEMPTS")) {
            return "Слишком много попыток, повторите позже";
        }
        if (clean.contains("OPERATION_NOT_ALLOWED")) {
            return "В Firebase Console не включён вход по Email/Password";
        }
        if (clean.contains("NETWORK_REQUEST_FAILED")) {
            return "Нет связи с Firebase";
        }
        if (clean.contains("INVALID_REFRESH_TOKEN") || clean.contains("TOKEN_EXPIRED")) {
            return "Сессия истекла - войдите заново";
        }
        return "Firebase: " + code;
    }
}
