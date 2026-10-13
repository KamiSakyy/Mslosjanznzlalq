package org.telegram.messenger.kamigram;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;

/**
 * Sakura: переключатели и настройки мода.
 *
 * Значения лежат в общих настройках приложения (kamigram_*), поэтому их видно
 * в экране «Sakura: центр» и они сохраняются между запусками.
 *
 * ВАЖНО про значения по умолчанию: всё, что меняет поведение Telegram,
 * по умолчанию выключено, если это может удивить пользователя (например,
 * «скачанное не удалять» — иначе нельзя чистить кэш). Наоборот, всё, что
 * экономит трафик и не мешает, включено.
 */
public final class KamiGramConfig {

    // ------------------------------------------------------------- приватность
    /** Призрак: не видно чтение, «печатает», «в сети». */
    public static final String KEY_GHOST = "kamigram_ghost";
    /** При призраке отправлять сообщения тихо (через отложку) — без отметки «в сети». */
    public static final String KEY_GHOST_SEND = "kamigram_ghost_send";
    /** Не записывать просмотры историй (серверная невидимка). */
    public static final String KEY_STORIES_STEALTH = "kamigram_stories_stealth";
    /** Снять запреты защищённого контента. */
    public static final String KEY_NO_RESTRICTIONS = "kamigram_no_restrictions";
    /** Показывать ID чатов и пользователей. */
    public static final String KEY_SHOW_IDS = "kamigram_show_ids";
    /** r116: поиск — только глобальный (без своих чатов и контактов). */
    public static final String KEY_SEARCH_GLOBAL_ONLY = "kamigram_search_global_only";
    /** r116: «чистый поиск» — включать в результаты людей. */
    public static final String KEY_SEARCH_PEOPLE = "kamigram_search_people";
    /** r116: «чистый поиск» — включать в результаты группы. */
    public static final String KEY_SEARCH_GROUPS = "kamigram_search_groups";
    /** r116: «чистый поиск» — включать в результаты ботов. */
    public static final String KEY_SEARCH_BOTS = "kamigram_search_bots";
    /** r116: «чистый поиск» — включать в результаты каналы. */
    public static final String KEY_SEARCH_CHANNELS = "kamigram_search_channels";
    /** Не спрашивать разрешения (контакты, телефон, уведомления). */
    public static final String KEY_NO_PERMISSION_NAGS = "kamigram_no_permission_nags";
    /** Запрет скриншотов во всём приложении (FLAG_SECURE). */
    public static final String KEY_NO_SCREENSHOTS = "kamigram_no_screenshots";
    /** Скрывать содержимое уведомлений. */
    public static final String KEY_HIDE_NOTIFICATION_TEXT = "kamigram_hide_notification_text";

    // ------------------------------------------------------------- прокси и сеть
    /** Мощный прокси: база живых прокси и моментальное переключение. */
    public static final String KEY_SMART_PROXY = "kamigram_smart_proxy";
    /** Нерабочий прокси выключается сам. */
    public static final String KEY_PROXY_FALLBACK = "kamigram_proxy_fallback";
    /** Прокси из буфера обмена включается сам. */
    public static final String KEY_AUTO_PROXY_CLIPBOARD = "kamigram_auto_proxy_clipboard";
    /** Ускорение загрузок и потоков (особенно на слабом интернете). */
    public static final String KEY_FAST_NET = "kamigram_fast_net";

    // ------------------------------------------------------------- трафик
    /** РЕЖИМ «ТОЛЬКО ТЕКСТ»: ни одной картинки, медиа — по нажатию. */
    public static final String KEY_TEXT_ONLY = "kamigram_text_only";
    /** Умный фильтр рекламы в сообщениях. */
    public static final String KEY_ADS_FILTER = "kamigram_ads_filter";
    /** Встроенные прокси сборки с авто-роутингом (SakuProxy). */
    public static final String KEY_BUILTIN_PROXY = "kamigram_builtin_proxy";
    /** Не грузить стикеры и наборы эмодзи. */
    public static final String KEY_NO_STICKERS = "kamigram_no_stickers";
    /** Не грузить истории и их медиа. */
    public static final String KEY_NO_STORIES = "kamigram_no_stories";
    /** Премиум-эмодзи показывать обычным эмодзи. */
    public static final String KEY_NO_ANIMATED_EMOJI = "kamigram_no_animated_emoji";
    /** Не грузить GIF и анимации. */
    public static final String KEY_NO_GIFS = "kamigram_no_gifs";
    /** Не подгружать превью ссылок. */
    public static final String KEY_NO_LINK_PREVIEW = "kamigram_no_link_preview";
    /** Не искать GIF и стикеры при вводе. */
    public static final String KEY_NO_GIF_SEARCH = "kamigram_no_gif_search";
    /** Не грузить «часто используемые» контакты. */
    public static final String KEY_NO_TOP_PEERS = "kamigram_no_top_peers";
    /** Реклама и рекомендации не запрашиваются. */
    public static final String KEY_NO_ADS = "kamigram_no_ads";
    /** Без блоков Premium / Stars / TON. */
    public static final String KEY_NO_PREMIUM_UI = "kamigram_no_premium_ui";

    // ------------------------------------------------------------- кэш
    /**
     * Устаревший ключ r93. Оставлен для совместимости с SharedPreferences, но
     * больше не меняет очистку: автоматический media-cleanup выключен, а явная
     * очистка всегда выполняется штатным Telegram CacheControlActivity.
     */
    public static final String KEY_KEEP_DOWNLOADS = "kamigram_keep_downloads";

    // ------------------------------------------------------------- внешний вид
    /** iOS-дизайн: графит, скругления, плоская шапка. */
    public static final String KEY_IOS_DESIGN = "kamigram_ios_design";
    /** Legacy preference; Sakura always uses Telegram's native theme registry. */
    public static final String KEY_TELEGRAM_THEME = "kamigram_telegram_theme";
    /** iOS-скругления облаков сообщений. */
    public static final String KEY_IOS_BUBBLES = "kamigram_ios_bubbles";
    /** Legacy accent preference; current UI reads the active Telegram theme. */
    public static final String KEY_ACCENT = "kamigram_accent";
    /** Фон чатов: 0 — чёрный (AMOLED), 1 — графит, 2 — с узором Telegram. */
    public static final String KEY_CHAT_BACKGROUND = "kamigram_chat_background";
    /** Материал-дизайн 3 (2026): крупные карточки, мягкие скругления, MD3-строки. */
    public static final String KEY_MATERIAL3 = "kamigram_material3";
    /** Компактный список чатов (меньше высота строки). */
    public static final String KEY_COMPACT_CHATS = "kamigram_compact_chats";
    /** Шрифт сообщений крупнее на N (0 — как в Telegram). */
    public static final String KEY_FONT_BOOST = "kamigram_font_boost";

    /** Плавные анимации и «стекло»: по умолчанию включены (красиво и плавно). */
    public static final String KEY_SMOOTH_ANIMATIONS = "kamigram_smooth_animations";

    /** Размытие интерфейса: дорого по ресурсам, но можно оставить — по умолчанию включено. */
    public static final String KEY_ALLOW_BLUR = "kamigram_allow_blur";
    /** Отправка сообщения по Enter. */
    public static final String KEY_ENTER_TO_SEND = "kamigram_enter_to_send";
    /* r130: локальный WS-прокси (фоновый сервис + SOCKS5 + WS-мост к DC). */
    public static final String KEY_WS_PROXY = "kamigram_ws_proxy";
    /** Тихая отправка (без звука). */
    public static final String KEY_SILENT_SEND = "kamigram_silent_send";

    // ------------------------------------------------------------- r140: Firebase Realtime
    /**
     * Firebase Realtime Database ВМЕСТО серверов Telegram: отправка сообщений,
     * «печатает», «прочитано», «в сети» и входящие ходят через нашу базу
     * реалтайма. Дизайн и функционал Telegram не меняются — меняется только
     * транспорт (см. KamiGramFbTransport / KamiGramFbRealtime).
     */
    public static final String KEY_FIREBASE_RTDB = "kamigram_firebase_rtdb";
    /** Резать MTProto: к серверам Telegram не уходит ничего, кроме входа. */
    public static final String KEY_FIREBASE_KILL_MTPROTO = "kamigram_firebase_kill_mtproto";
    /** Вход в аккаунт разрешён через Telegram (без сессии Telegram не существует). */
    public static final String KEY_FIREBASE_ALLOW_AUTH = "kamigram_firebase_allow_auth";
    /** Адрес Realtime Database (пусто — зашитый в сборку). */
    public static final String KEY_FIREBASE_DB_URL = "kamigram_firebase_db_url";
    /** API-ключ проекта Firebase (пусто — зашитый в сборку). */
    public static final String KEY_FIREBASE_API_KEY = "kamigram_firebase_api_key";
    /** Служебное: id установки, анонимный токен и его refresh. */
    public static final String KEY_FIREBASE_INSTALL_ID = "kamigram_firebase_install_id";
    public static final String KEY_FIREBASE_TOKEN = "kamigram_firebase_token";
    public static final String KEY_FIREBASE_REFRESH_TOKEN = "kamigram_firebase_refresh_token";

    // ------------------------------------------------------------- r68
    /** Группы и каналы со свыше 500 непрочитанных сами уходят в архив. */
    public static final String KEY_AUTO_ARCHIVE = "kamigram_auto_archive";

    // ------------------------------------------------------------- r70
    /** Применять настройки Sakura ко всем аккаунтам (выкл = только текущий). */
    public static final String KEY_APPLY_ALL = "kamigram_apply_all";
    /** Отправлять фото/видео всегда в HD-качестве (4096, JPEG 99). */
    public static final String KEY_SEND_HD = "kamigram_send_hd";
    /** При пересылке всегда без имени отправителя. */
    public static final String KEY_FORWARD_NO_NAME = "kamigram_forward_no_name";
    /** Точечный буст: нажатое фото/файл качает первым, со всеми потоками. */
    public static final String KEY_NET_FOCUS = "kamigram_net_focus";

    // ------------------------------------------------------------- вход
    /** Всегда простой SMS-код вместо Google-аттестации. */
    public static final String KEY_FORCE_SMS = "kamigram_force_sms";
    /** Войти сразу: без лишних подтверждений и запросов разрешений. */
    public static final String KEY_FAST_LOGIN = "kamigram_fast_login";

    private KamiGramConfig() {
    }

    /** r116: строковое значение из выбранного хранилища (фильтр по словам). */
    public static String getStringValue(String key, String fallback) {
        try {
            final SharedPreferences preferences = store();
            if (preferences == null) {
                return fallback;
            }
            String value = preferences.getString(key, null);
            if (value == null && preferences != alternateStore()) {
                final SharedPreferences backup = alternateStore();
                if (backup != null) {
                    value = backup.getString(key, null);
                }
            }
            return value == null ? fallback : value;
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    /** r116: строковое значение в выбранное хранилище. */
    public static void setStringValue(String key, String value) {
        try {
            final SharedPreferences preferences = store();
            if (preferences != null) {
                preferences.edit().putString(key, value == null ? "" : value).apply();
            }
        } catch (Throwable ignore) {
        }
    }

    private static boolean get(String key, boolean fallback) {
        try {
            // r70: флаг «ко всем аккаунтам» сам читается из ГЛОБАЛЬНЫХ
            // настроек (это точка входа), остальные ключи — из того хранилища,
            // которое выбрано флагом.
            if (KEY_APPLY_ALL.equals(key)) {
                return applyToAllGlobal();
            }
            final SharedPreferences preferences = store();
            /* r114: настройка не должна «теряться»: если в выбранном хранилище
               ключа нет (флаг «ко всем аккаунтам» переключали, аккаунт меняли),
               проверяем запасное хранилище — сохранённое значение важнее дефолта. */
            if (preferences == null || !preferences.contains(key)) {
                final SharedPreferences alternate = alternateStore();
                if (alternate != null && alternate.contains(key)) {
                    return alternate.getBoolean(key, fallback);
                }
            }
            return preferences == null || preferences.getBoolean(key, fallback);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    /** r114: хранилище, противоположное выбранному store() (для поиска «потерянных» настроек). */
    private static SharedPreferences alternateStore() {
        try {
            if (applyToAllGlobal()) {
                return MessagesController.getMainSettings(
                    org.telegram.messenger.UserConfig.selectedAccount);
            }
            return MessagesController.getGlobalMainSettings();
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static int getInt(String key, int fallback) {
        try {
            final SharedPreferences preferences = store();
            return preferences == null ? fallback : preferences.getInt(key, fallback);
        } catch (Throwable ignore) {
            return fallback;
        }
    }

    /** r70: включено ли «Применять Sakura ко всем аккаунтам» (всегда гл. хранилище). */
    private static boolean applyToAllGlobal() {
        try {
            final SharedPreferences preferences = MessagesController.getGlobalMainSettings();
            if (preferences == null) {
                return false;
            }
            return preferences.getBoolean(KEY_APPLY_ALL, false);
        } catch (Throwable ignore) {
            return true;
        }
    }

    /** r70: где хранятся настройки мода: у всех аккаунтов вместе или у каждого. */
    private static SharedPreferences store() {
        try {
            if (applyToAllGlobal()) {
                return MessagesController.getGlobalMainSettings();
            }
            int account;
            try {
                account = org.telegram.messenger.UserConfig.selectedAccount;
            } catch (Throwable ignore) {
                account = 0;
            }
            return MessagesController.getMainSettings(account);
        } catch (Throwable ignore) {
            return MessagesController.getGlobalMainSettings();
        }
    }

    /** r70: перенос настроек текущего аккаунта в общее хранилище (без затирающего эффекта). */
    private static void migrateAccountToGlobal() {
        try {
            final SharedPreferences accountPrefs = MessagesController.getMainSettings(
                org.telegram.messenger.UserConfig.selectedAccount);
            final SharedPreferences globalPrefs = MessagesController.getGlobalMainSettings();
            if (accountPrefs == null || globalPrefs == null) {
                return;
            }
            android.content.SharedPreferences.Editor editor = null;
            for (java.util.Map.Entry<String, ?> entry : accountPrefs.getAll().entrySet()) {
                if (entry.getKey() != null && entry.getKey().startsWith("kamigram_")
                    && !globalPrefs.contains(entry.getKey())) {
                    final Object val = entry.getValue();
                    if (val instanceof Boolean) {
                        if (editor == null) {
                            editor = globalPrefs.edit();
                        }
                        editor.putBoolean(entry.getKey(), (Boolean) val);
                    } else if (val instanceof Integer) {
                        if (editor == null) {
                            editor = globalPrefs.edit();
                        }
                        editor.putInt(entry.getKey(), (Integer) val);
                    }
                }
            }
            if (editor != null) {
                editor.apply();
            }
        } catch (Throwable ignore) {
        }
    }

    public static boolean value(String key) {
        return get(key, defaultValue(key));
    }

    /** Значение по умолчанию для каждого ключа. */
    public static boolean defaultValue(String key) {
        /* KAMIGRAM_DEFAULT_MEDIA_POLICY_R101.
           По умолчанию НЕ загружаются стикеры, премиум-эмодзи и истории.
           r132: из тумблеров по умолчанию включён только локальный прокси.
           Категории поиска остаются включёнными — выдача как в оригинале. */
        /* r140: Firebase Realtime — основной транспорт мода, поэтому включён
           по умолчанию вместе с полной обрезкой MTProto.
           r141: вход в аккаунт — ПОЧТА И ПАРОЛЬ (Firebase Authentication), номер
           телефона Telegram не используется вовсе, поэтому вход через серверы
           Telegram по умолчанию ЗАПРЕЩЁН, а локальный профиль создаётся сам. */
        if (KEY_FIREBASE_RTDB.equals(key) || KEY_FIREBASE_KILL_MTPROTO.equals(key)) {
            return true;
        }
        /* KAMIGRAM_FIREBASE_ALLOW_AUTH_DEFAULT */
        if (KEY_FIREBASE_ALLOW_AUTH.equals(key)) {
            return false;
        }
        if (KEY_WS_PROXY.equals(key)) {
            return true;
        }
        /* r135: стикеры, эмодзи и истории грузятся как в оригинале.
           Старые ключи в настройках больше не включают запрет. */
        if (KEY_SEARCH_PEOPLE.equals(key) || KEY_SEARCH_GROUPS.equals(key)
            || KEY_SEARCH_BOTS.equals(key) || KEY_SEARCH_CHANNELS.equals(key)) {
            return true;
        }
        if (KEY_NO_RESTRICTIONS.equals(key) || KEY_NO_ADS.equals(key) || KEY_ADS_FILTER.equals(key)) {
            return true;
        }
        return false;
    }

    public static void set(String key, boolean value) {
        try {
            // Пишем сразу в оба хранилища и через commit: иначе тумблер
            // сохранялся в одно, а чтение брало старое значение из другого
            // и переключатель «отскакивал» обратно.
            if (KEY_APPLY_ALL.equals(key)) {
                final SharedPreferences global = MessagesController.getGlobalMainSettings();
                if (global != null) {
                    global.edit().putBoolean(key, value).commit();
                }
                if (value) {
                    migrateAccountToGlobal();
                }
            } else {
                final SharedPreferences primary = store();
                final SharedPreferences backup = alternateStore();
                if (primary != null) {
                    primary.edit().putBoolean(key, value).commit();
                }
                if (backup != null && backup != primary) {
                    backup.edit().putBoolean(key, value).commit();
                }
            }
        } catch (Throwable ignore) {
        }
        // выключатель SakuProxy должен не только сохраниться, но и сразу
        // применить себя: выключение снимает встроенный прокси, включение —
        // тут же подбирает лучший живой
        try {
            if (KEY_BUILTIN_PROXY.equals(key)) {
                KamiGramBuiltinProxy.onEnabledChanged(value);
            } else if (KEY_WS_PROXY.equals(key) && !KamiGramWsProxy.suppressingConfigSync()) {
                final Context context = ApplicationLoader.applicationContext;
                if (value) {
                    KamiGramWsProxy.ensureStarted(context);
                } else {
                    KamiGramWsProxy.stop(context);
                    if (builtinProxy()) {
                        KamiGramBuiltinProxy.engageFallback(context);
                    }
                }
            } else if (KEY_FIREBASE_RTDB.equals(key)) {
                /* r140: тумблер Firebase сразу поднимает или снимает реалтайм. */
                KamiGramFirebase.onEnabledChanged(value);
            } else if (KEY_SMOOTH_ANIMATIONS.equals(key) || KEY_ALLOW_BLUR.equals(key)
                || KEY_NO_GIFS.equals(key)) {
                KamiGramOptimize.apply();
            }
        } catch (Throwable ignore) {
        }
    }

    public static void setInt(String key, int value) {
        try {
            /* r76: числовые настройки должны использовать то же хранилище, что и
               boolean-настройки. Раньше setInt() всегда писал в global main settings,
               поэтому при режиме «отдельно для аккаунтов» фон/акцент/размер текста
               визуально сбрасывались после перезапуска. */
            final SharedPreferences preferences = store();
            if (preferences != null) {
                preferences.edit().putInt(key, value).commit();
            }
        } catch (Throwable ignore) {
        }
    }

    public static int intValue(String key, int fallback) {
        return getInt(key, fallback);
    }

    /**
     * Подпись строки в настройках. Коротко и без служебной информации:
     * пользователю не нужно видеть ID, вход и прочие технические детали.
     */
    public static String summary() {
        /* В подписи — только версия сборки: по ней видно, какая сборка стоит. */
        return KamiGramBuild.label();
    }

    // ------------------------------------------------------------------ геттеры

    public static boolean ghostMode() {
        return value(KEY_GHOST);
    }

    /** Тихая отправка при призраке. */
    public static boolean ghostSend() {
        return value(KEY_GHOST_SEND);
    }

    public static boolean storiesStealth() {
        return value(KEY_STORIES_STEALTH);
    }

    public static boolean noRestrictions() {
        return value(KEY_NO_RESTRICTIONS);
    }

    public static boolean showIds() {
        return value(KEY_SHOW_IDS);
    }

    public static boolean noPermissionNags() {
        return value(KEY_NO_PERMISSION_NAGS);
    }

    public static boolean noScreenshots() {
        /* r106: скриншоты всегда разрешены, настройка убрана из интерфейса. */
        return false;
    }

    public static boolean hideNotificationText() {
        return value(KEY_HIDE_NOTIFICATION_TEXT);
    }

    public static boolean smartProxy() {
        return value(KEY_SMART_PROXY);
    }

    public static boolean proxyFallback() {
        return value(KEY_PROXY_FALLBACK);
    }

    public static boolean autoProxyFromClipboard() {
        return value(KEY_AUTO_PROXY_CLIPBOARD);
    }

    public static boolean fastNet() {
        return false;
    }

    /** Режим «только текст»: включён — не грузится ничего, кроме текста. */
    public static boolean textOnly() {
        return value(KEY_TEXT_ONLY);
    }

    /** Скрывать сообщения с метками рекламы. */
    public static boolean adsFilter() {
        return false;
    }

    /** Встроенные прокси сборки (SakuProxy) с моментальным авто-роутингом. */
    public static boolean builtinProxy() {
        return value(KEY_BUILTIN_PROXY);
    }

    /**
     * r80: retained key for old preferences; normal sends never become
     * Scheduled messages, regardless of the stored legacy value.
     */
    public static boolean autoSchedule() {
        return false; /* KAMIGRAM_INSTANT_SEND_R80 */
    }

    /** Авто-архив чатов со «100+» непрочитанных (r68). */
    public static boolean autoArchive() {
        return value(KEY_AUTO_ARCHIVE);
    }

    public static boolean noStickers() {
        return false;
    }

    public static boolean noStories() {
        return textOnly();
    }

    public static boolean noAnimatedEmoji() {
        return false;
    }

    public static boolean noGifs() {
        return false;
    }

    public static boolean noLinkPreview() {
        return false;
    }

    public static boolean noGifSearch() {
        return false;
    }

    public static boolean noTopPeers() {
        return false;
    }

    public static boolean noAds() {
        return false;
    }

    public static boolean noPremiumUi() {
        return false;
    }

    /**
     * Automatic media cleanup is permanently disabled. The legacy preference is
     * retained only so older installations can read it without a migration;
     * it must never re-enable expiry, size-limit cleanup, or timer cleanup.
     */
    public static boolean keepDownloads() {
        return true;
    }

    public static boolean iosDesign() {
        return value(KEY_IOS_DESIGN);
    }

    /** Sakura never installs a second theme: Telegram's native themes are always active. */
    public static boolean telegramTheme() {
        return true;
    }


    /** Совместимость с патчами сборки: iOS-таб-бар = iOS-дизайн. */
    public static boolean iosTabs() {
        return iosDesign();
    }

    /** Светлая тема принудительно выключена (иначе текст пропадает). */
    public static boolean forceDark() {
        return true;
    }

    public static boolean iosBubbles() {
        return value(KEY_IOS_BUBBLES);
    }

    public static boolean material3() {
        return get(KEY_MATERIAL3, true);
    }

    public static boolean compactChats() {
        return value(KEY_COMPACT_CHATS);
    }

    public static boolean enterToSend() {
        return value(KEY_ENTER_TO_SEND);
    }

    public static boolean silentSend() {
        return value(KEY_SILENT_SEND);
    }

    public static boolean forceSmsLogin() {
        return value(KEY_FORCE_SMS);
    }

    public static boolean fastLogin() {
        return value(KEY_FAST_LOGIN);
    }

    // ------------------------------------------------------------------ акцент

    /** Legacy names retained for preference migration; native Telegram colors are used. */
    private static final String[] ACCENT_NAMES = {
        "Telegram", "Telegram", "Telegram", "Telegram", "Telegram", "Telegram", "Telegram"
    };

    private static final int[] ACCENT_COLORS = {
        0xFFC8A7FF, 0xFFA78BFA, 0xFF88E0A0, 0xFFFFCF70, 0xFF7C5CFF, 0xFFA99BB8, 0xFFFF8F9F
    };

    public static int accentIndex() {
        return Math.max(0, Math.min(ACCENT_NAMES.length - 1, getInt(KEY_ACCENT, 0)));
    }

    public static int accentColor() {
        return ACCENT_COLORS[accentIndex()];
    }

    public static String accentName() {
        return ACCENT_NAMES[accentIndex()];
    }

    public static String accentNameAt(int index) {
        return ACCENT_NAMES[Math.max(0, Math.min(ACCENT_NAMES.length - 1, index))];
    }

    public static int accentCount() {
        return ACCENT_NAMES.length;
    }

    public static void setAccent(int index) {
        setInt(KEY_ACCENT, index);
    }

    // ------------------------------------------------------------------ фон чата

    public static int chatBackgroundIndex() {
        return Math.max(0, Math.min(2, getInt(KEY_CHAT_BACKGROUND, 0)));
    }

    public static String chatBackgroundName() {
        switch (chatBackgroundIndex()) {
            case 1:
                return "графит";
            case 2:
                return "узор Telegram";
            default:
                return "чёрный (AMOLED)";
        }
    }

    public static void setChatBackground(int index) {
        setInt(KEY_CHAT_BACKGROUND, index);
    }

    /** Границы размера текста (sp) и значение по умолчанию — как в Telegram. */
    public static final int FONT_SIZE_MIN = 12;
    public static final int FONT_SIZE_MAX = 24;
    public static final int FONT_SIZE_DEFAULT = 16;

    /** Шаг полоски размера текста: 0 — самый мелкий (12sp), максимум — 24sp. */
    public static int fontBoost() {
        return Math.max(0, Math.min(FONT_SIZE_MAX - FONT_SIZE_MIN, getInt(KEY_FONT_BOOST, FONT_SIZE_DEFAULT - FONT_SIZE_MIN)));
    }

    /** Итоговый размер текста в sp. */
    public static int fontSize() {
        return FONT_SIZE_MIN + fontBoost();
    }

    /** Полоска в центре мода: тянешь — текст меньше или больше. */
    public static void setFontBoost(int boost) {
        setInt(KEY_FONT_BOOST, Math.max(0, Math.min(FONT_SIZE_MAX - FONT_SIZE_MIN, boost)));
    }

    /** Служебное: чтобы не спрашивать простой SMS-код дважды. */
    private static boolean forceSmsResent;

    public static boolean forceSmsConsumed() {
        return forceSmsResent;
    }

    public static void markForceSmsResent() {
        forceSmsResent = true;
    }

    // ------------------------------------------------------------------ r140: Firebase

    /** Firebase Realtime Database вместо серверов Telegram. */
    public static boolean firebaseRealtime() {
        return value(KEY_FIREBASE_RTDB);
    }

    /** MTProto режется полностью (кроме входа в аккаунт). */
    public static boolean firebaseKillMtproto() {
        return value(KEY_FIREBASE_KILL_MTPROTO);
    }

    /** Вход и конфиг Telegram разрешены даже при включённом Firebase. */
    public static boolean firebaseAllowAuth() {
        return value(KEY_FIREBASE_ALLOW_AUTH);
    }

    // ------------------------------------------------------------------ r70

    /** Настройки Sakura применяются ко всем аккаунтам (по умолчанию да). */
    public static boolean applyToAll() {
        return value(KEY_APPLY_ALL);
    }

    /** «Отправлять всегда HD»: фото/видео уходят в максимальном качестве. */
    public static boolean sendHd() {
        return false;
    }

    /** «Пересылать без имени»: пересылки всегда без имени отправителя. */
    public static boolean forwardWithoutName() {
        return value(KEY_FORWARD_NO_NAME);
    }

    /** «Точечный буст»: нажатое медиа качает первым и со всеми потоками. */
    public static boolean netFocus() {
        return false;
    }

}
