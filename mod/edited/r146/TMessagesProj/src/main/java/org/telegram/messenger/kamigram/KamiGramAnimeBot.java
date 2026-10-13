package org.telegram.messenger.kamigram;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.utils.tlutils.TLKeyboardHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import org.json.JSONObject;
import org.telegram.messenger.kamigram.src.Fmt;
import org.telegram.messenger.kamigram.src.J;
import org.telegram.messenger.kamigram.src.Shots;
import org.telegram.messenger.kamigram.src.Lookup;
import org.telegram.messenger.kamigram.src.SourceEngine;
import org.telegram.messenger.kamigram.src.StreamSource;
import org.telegram.messenger.kamigram.src.Track;
import org.telegram.messenger.kamigram.src.Yani;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * r138: локальный бот @anime — «Смотреть аниме».
 * r140: +Шикимори (календарь выхода серий, кадры, связанное), постеры и
 * превью прямо в чате родным конвейером фото, в сетке серий видно
 * выбранную (▶), длительность серий — в секундах, как отдаёт API.
 * r141: серия — сразу прикреплённое видео (тап играет, кнопки «Смотреть»
 * больше нет; серии и качество переключают это же видео), инлайн-поиск
 * @anime из любого чата.
 *
 * Это ОБЫЧНЫЙ чат Telegram: родной ChatActivity, родные инлайн-кнопки,
 * родная reply-клавиатура, родной список диалогов и профиль. Никакого своего
 * дизайна — весь UI рисует сам Telegram. Бот существует только в этом моде:
 * пользователь, история и все ответы живут на устройстве, аниме-данные —
 * из публичного Aniliberty API v1. Сервер Telegram о боте не знает: все
 * запросы в его сторону отвечаются локально в ConnectionsManager.
 *
 * Протокол callback-кнопок (<=64 байт):
 *   m меню · cat каталог · prof профиль · sea поиск-подсказка · rnd случайка
 *   rec рекомендации · sch расписание · new[:P] новые · hot сейчас смотрят
 *   top топ онгоингов · cont продолжить · mov[:P] фильмы · ong[:P] онгоинги
 *   pop[:P] популярное · gen жанры · g<ID>[:P] жанр · a<ID>[:EP] страница аниме
 *   e<ID>:<ord> серия · h<ID>:<ord>:<q> HLS в плеер · pg<ID> страница в браузере
 *   q<ID>:<ord>:<q> качество+смотреть · t<ID> торренты · w/p/d<ID> списки
 *   x<ID>:<w|p|d> убрать из списка · lw/lp/ld списки · don донат
 *   goto<ID> перейти к серии · seap:P страница поиска
 *   shcal календарь Шикимори · s<ID> страница Шикимори
 *   sw<ID> смотреть с Шикимори · ss<ID>[:a<AID>] кадры
 *   sr<ID>[:a<AID>] связанное
 *   r141: e<ID>:<ord>[:<pg>] серия-видео (переключает видео на месте),
 *   q<ID>:<ord>:<q> качество (переключает видео на месте), h — старые кнопки
 */
public final class KamiGramAnimeBot {

    public static final long BOT_ID = 777000100200L;
    public static final String BOT_USERNAME = "anime";
    public static final String BOT_NAME = "Tsuyu Anime";

    private static final int PAGE_SIZE = 10;
    private static final int EP_PER_PAGE = 12;

    private static volatile TLRPC.User cachedUser;
    /** r142: аватар бота (Эмилия) — готовится один раз, хранится в кэше. */
    private static final Object avatarLock = new Object();
    private static volatile TLRPC.TL_userProfilePhoto avatarPhoto;
    private static volatile List<KamiGramAnimePhoto.PSize> avatarSizes;
    private static boolean avatarBusy;
    private static boolean avatarRetried;
    private static final Map<Integer, String> lastQuery = new HashMap<>();
    private static final Map<Integer, Integer> shikiToAnilib = new HashMap<>();
    private static final Map<Integer, KamiGramAnimeApi.Detail> detailCache = new HashMap<>();
    private static final Map<Integer, KamiGramAnimeApi.Release> releaseCache = new HashMap<>();
    /** Большой каталог: sid = 10 000 000 + anime_id, младшие — AniLibria. */
    private static final int YANI_SID = 10_000_000;
    private static final Map<Integer, JSONObject> yaniCache = new HashMap<>();
    private static final Map<Integer, List<Track>> yaniTracks = new HashMap<>();
    private static final Map<String, Integer> yaniDub = new HashMap<>();

    private static boolean isYani(int sid) {
        return sid >= YANI_SID;
    }

    private KamiGramAnimeBot() {
    }

    // ------------------------------------------------------------ идентификаторы

    public static boolean isBotDialog(long dialogId) {
        return dialogId == BOT_ID;
    }

    public static boolean isBotMessage(MessageObject message) {
        try {
            return message != null && message.getDialogId() == BOT_ID;
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static boolean isAnimeUsername(String username) {
        return username != null && BOT_USERNAME.equalsIgnoreCase(username.trim());
    }

    /** Только чистая ссылка на пользователя; бот-ссылки с параметрами не трогаем. */
    public static boolean isAnimeLink(String username, String group, String sticker,
                                     String emoji, String botUser, String botChat,
                                     String botChatAdminParams, String message,
                                     String contactToken, String folderSlug) {
        if (!isAnimeUsername(username)) {
            return false;
        }
        return group == null && sticker == null && emoji == null && botUser == null
            && botChat == null && botChatAdminParams == null && message == null
            && contactToken == null && folderSlug == null;
    }

    // ------------------------------------------------------------ пользователь

    public static TLRPC.User getBotUser() {
        try {
            if (cachedUser == null) {
                synchronized (KamiGramAnimeBot.class) {
                    if (cachedUser == null) {
                        final TLRPC.TL_user u = new TLRPC.TL_user();
                        u.id = BOT_ID;
                        u.first_name = BOT_NAME;
                        u.last_name = "";
                        u.username = BOT_USERNAME;
                        u.bot = true;
                        u.bot_inline_placeholder = "Поиск аниме…";
                        u.verified = true;
                        u.support = false;
                        u.restricted = false;
                        u.deleted = false;
                        u.min = false;
                        u.contact = false;
                        u.mutual_contact = false;
                        u.bot_chat_history = false;
                        u.bot_nochats = false;
                        // ненулевой: иначе клиент не грузит даже локальную аватарку
                        u.access_hash = BOT_ID;
                        u.photo = null;
                        u.status = new TLRPC.TL_userStatusRecently();
                        cachedUser = u;
                    }
                }
            }
            return cachedUser;
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return null;
        }
    }

    /** Кладём бота в кэш контроллера, чтобы прямые чтения словаря тоже работали. */
    private static void ensureKnown(int account) {
        try {
            final MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                // всегда кладём в словарь: прямые чтения users.get тоже должны
                // находить бота (putUser по тому же id идемпотентен)
                mc.putUser(getBotUser(), false);
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        ensureAvatar(account);
        startFavWatcher(account);
    }

    /**
     * r142: аватар бота — наша Эмилия. Картинка из сборки готовится родным
     * конвейером фото, файлы ложатся в общее хранилище — дальше аватар
     * рисуется сам везде: диалог, шапка чата, профиль. Кэш вычистили —
     * приготовим заново при следующем открытии бота.
     */
    private static void ensureAvatar(int account) {
        try {
            final TLRPC.User u = getBotUser();
            if (u == null) {
                return;
            }
            if (avatarPhoto != null) {
                if (KamiGramAnimePhoto.exists(account, avatarSizes)) {
                    u.photo = avatarPhoto;
                    return;
                }
                avatarPhoto = null;
                avatarSizes = null;
                u.photo = null;
            }
            synchronized (avatarLock) {
                if (avatarBusy) {
                    return;
                }
                avatarBusy = true;
            }
            final InputStream in;
            try {
                in = ApplicationLoader.applicationContext.getAssets()
                    .open("kamigram_bot_avatar.png");
            } catch (Throwable t) {
                synchronized (avatarLock) {
                    avatarBusy = false;
                }
                KamiGramLog.e(t);
                return;
            }
            // готовая картинка вернётся в UI-поток — там же и обновим вид
            KamiGramAnimePhoto.prepareLocal(account, in, (sizes, err) -> {
                try {
                    if (sizes == null || sizes.isEmpty()) {
                        if (!avatarRetried) {
                            avatarRetried = true;
                            AndroidUtilities.runOnUIThread(() -> ensureAvatar(account), 3000);
                        }
                        return;
                    }
                    KamiGramAnimePhoto.PSize small = null;
                    KamiGramAnimePhoto.PSize big = null;
                    for (KamiGramAnimePhoto.PSize ps : sizes) {
                        if (ps == null || ps.w <= 0 || ps.h <= 0) {
                            continue;
                        }
                        final int area = ps.w * ps.h;
                        if (small == null || area < small.w * small.h) {
                            small = ps;
                        }
                        if (big == null || area > big.w * big.h) {
                            big = ps;
                        }
                    }
                    if (small == null || big == null) {
                        return;
                    }
                    final TLRPC.TL_userProfilePhoto av = new TLRPC.TL_userProfilePhoto();
                    av.photo_id = 777000100201L;
                    av.dc_id = 0;
                    final TLRPC.TL_fileLocationToBeDeprecated sl =
                        new TLRPC.TL_fileLocationToBeDeprecated();
                    sl.dc_id = small.dc;
                    sl.volume_id = small.volume;
                    sl.local_id = small.local;
                    sl.secret = 0;
                    av.photo_small = sl;
                    final TLRPC.TL_fileLocationToBeDeprecated bl =
                        new TLRPC.TL_fileLocationToBeDeprecated();
                    bl.dc_id = big.dc;
                    bl.volume_id = big.volume;
                    bl.local_id = big.local;
                    bl.secret = 0;
                    av.photo_big = bl;
                    final List<KamiGramAnimePhoto.PSize> kept = new ArrayList<>(2);
                    kept.add(small);
                    kept.add(big);
                    avatarSizes = kept;
                    avatarPhoto = av;
                    final TLRPC.User u2 = getBotUser();
                    if (u2 != null) {
                        u2.photo = av;
                    }
                    try {
                        final MessagesController mc = MessagesController.getInstance(account);
                        if (mc != null) {
                            mc.putUser(u2, false);
                        }
                    } catch (Throwable ignore) {
                    }
                    NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.updateInterfaces,
                        MessagesController.UPDATE_MASK_AVATAR);
                    NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.dialogsNeedReload);
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                } finally {
                    synchronized (avatarLock) {
                        avatarBusy = false;
                    }
                }
            });
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static TLRPC.TL_botCommand cmd(String command, String description) {
        final TLRPC.TL_botCommand c = new TLRPC.TL_botCommand();
        c.command = command;
        c.description = description;
        return c;
    }

    /** Ответ на users.getFullUser: профиль, описание, команды для кнопки меню. */
    public static TLRPC.TL_users_userFull getBotFull() {
        final TLRPC.TL_users_userFull res = new TLRPC.TL_users_userFull();
        try {
            final TLRPC.TL_userFull full = new TLRPC.TL_userFull();
            full.user = getBotUser();
            full.about = "⛩ Смотрите аниме прямо в Telegram с помощью Tsuyu";
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            final TL_bots.TL_botInfo info = new TL_bots.TL_botInfo();
            info.description = full.about;
            info.commands = new ArrayList<>();
            info.commands.add(cmd("start", "главное меню"));
            info.commands.add(cmd("menu", "главное меню"));
            info.commands.add(cmd("catalog", "каталог аниме"));
            info.commands.add(cmd("search", "поиск по названию"));
            info.commands.add(cmd("random", "случайное аниме"));
            info.commands.add(cmd("favorites", "избранное"));
            full.bot_info = info;
            res.full_user = full;
            res.users = new ArrayList<>();
            res.users.add(getBotUser());
            res.chats = new ArrayList<>();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return res;
    }

    // ------------------------------------------------------------ диалог в списке

    private static TLRPC.TL_dialog fakeDialog(int account) {
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = BOT_ID;
        d.folder_id = KamiGramAnimeStore.folder(account);
        d.unread_count = 0;
        d.unread_mentions_count = 0;
        final List<KamiGramAnimeStore.Msg> hist = KamiGramAnimeStore.history(account);
        if (!hist.isEmpty()) {
            final KamiGramAnimeStore.Msg last = hist.get(hist.size() - 1);
            d.top_message = last.id;
            d.last_message_date = last.date;
            d.read_inbox_max_id = last.id;
            d.read_outbox_max_id = last.id;
        } else {
            d.top_message = 0;
            d.last_message_date = (int) (System.currentTimeMillis() / 1000L);
        }
        return d;
    }

    /**
     * Подмешиваем бота в список диалогов папки (вызывается из getDialogs —
     * список живой, мутация видна всем читателям).
     */
    public static ArrayList<TLRPC.Dialog> injectDialog(int account, int folderId,
                                                        ArrayList<TLRPC.Dialog> dialogs) {
        try {
            ensureKnown(account);
            final MessagesController mc = MessagesController.getInstance(account);
            TLRPC.Dialog ours = null;
            for (int i = 0; dialogs != null && i < dialogs.size(); i++) {
                if (dialogs.get(i) != null && dialogs.get(i).id == BOT_ID) {
                    ours = dialogs.get(i);
                    break;
                }
            }
            if (KamiGramAnimeStore.isHidden(account)) {
                if (ours != null) {
                    dialogs.remove(ours);
                }
                if (mc != null) {
                    mc.dialogs_dict.remove(BOT_ID);
                    mc.dialogMessage.remove(BOT_ID);
                }
                return dialogs;
            }
            if (folderId != KamiGramAnimeStore.folder(account)) {
                if (ours != null) {
                    dialogs.remove(ours);
                }
                return dialogs;
            }
            ensureSeeded(account);
            final TLRPC.TL_dialog fresh = fakeDialog(account);
            if (ours == null) {
                // вставка с сохранением порядка по дате
                int pos = dialogs.size();
                for (int i = 0; i < dialogs.size(); i++) {
                    final TLRPC.Dialog d = dialogs.get(i);
                    if (d != null && d.last_message_date < fresh.last_message_date) {
                        pos = i;
                        break;
                    }
                }
                dialogs.add(pos, fresh);
                ours = fresh;
            } else {
                ours.top_message = fresh.top_message;
                ours.last_message_date = fresh.last_message_date;
            }
            if (mc != null) {
                mc.dialogs_dict.put(BOT_ID, ours);
                final List<KamiGramAnimeStore.Msg> hist = KamiGramAnimeStore.history(account);
                if (!hist.isEmpty()) {
                    // без раскладки: getDialogs иногда зовут с фона, ячейка доложит сама
                    final MessageObject prev =
                        buildMessage(account, hist.get(hist.size() - 1), false);
                    if (prev != null) {
                        final ArrayList<MessageObject> preview = new ArrayList<>(1);
                        preview.add(prev);
                        mc.dialogMessage.put(BOT_ID, preview);
                    }
                } else {
                    mc.dialogMessage.remove(BOT_ID);
                }
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return dialogs;
    }

    /** Удаление чата: история стирается, бот прячется из списка. */
    public static void deleteChat(int account) {
        try {
            KamiGramAnimeStore.clearHistory(account);
            KamiGramAnimeStore.setHidden(account, true);
            KamiGramAnimeStore.setAwait(account, "");
            final MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                mc.dialogs_dict.remove(BOT_ID);
                mc.dialogMessage.remove(BOT_ID);
                for (int folder = 0; folder <= 1; folder++) {
                    try {
                        final ArrayList<TLRPC.Dialog> list = mc.getDialogs(folder);
                        for (int i = list.size() - 1; i >= 0; i--) {
                            if (list.get(i) != null && list.get(i).id == BOT_ID) {
                                list.remove(i);
                            }
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    NotificationCenter.getInstance(account)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                }
            });
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Архив/папки: бот переезжает локально, серверу ничего не шлём. */
    public static void setFolder(int account, int folderId) {
        try {
            KamiGramAnimeStore.setHidden(account, false);
            KamiGramAnimeStore.setFolder(account, folderId);
            final MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                final TLRPC.Dialog d = mc.dialogs_dict.get(BOT_ID);
                if (d != null) {
                    d.folder_id = folderId;
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    NotificationCenter.getInstance(account)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                }
            });
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------ открытие чата

    private static void prepareOpen(int account) {
        KamiGramAnimeStore.setHidden(account, false);
        ensureKnown(account);
        ensureSeeded(account);
        // прогреваем запись диалога (хук в getDialogs положит её в словарь)
        try {
            final MessagesController mc = MessagesController.getInstance(account);
            if (mc != null) {
                mc.getDialogs(KamiGramAnimeStore.folder(account));
            }
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static void openBotChat(LaunchActivity activity, int account) {
        try {
            if (activity == null) {
                return;
            }
            prepareOpen(account);
            final Bundle args = new Bundle();
            args.putLong("user_id", BOT_ID);
            activity.presentFragment(new ChatActivity(args));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    public static void openBotChat(BaseFragment fragment, int account) {
        try {
            if (fragment == null) {
                return;
            }
            prepareOpen(account);
            final Bundle args = new Bundle();
            args.putLong("user_id", BOT_ID);
            fragment.presentFragment(new ChatActivity(args));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Открытие из центра Sakura. */
    public static void openFromCenter(Context context) {
        try {
            final Activity activity = AndroidUtilities.findActivity(context);
            if (!(activity instanceof LaunchActivity)) {
                return;
            }
            final int account = UserConfig.selectedAccount;
            prepareOpen(account);
            final Bundle args = new Bundle();
            args.putLong("user_id", BOT_ID);
            ((LaunchActivity) activity).presentFragment(new ChatActivity(args));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------ сообщения: сборка

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000L);
    }

    private static TLRPC.TL_peerUser peerBot() {
        final TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = BOT_ID;
        return p;
    }

    private static TLRPC.TL_peerUser peerUser(long userId) {
        final TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = userId;
        return p;
    }

    public static MessageObject buildMessage(int account, KamiGramAnimeStore.Msg s) {
        return buildMessage(account, s, true);
    }

    public static MessageObject buildMessage(int account, KamiGramAnimeStore.Msg s,
                                             boolean generateLayout) {
        final TLRPC.Message m = buildTlMessage(account, s);
        if (m == null) {
            return null;
        }
        MessageObject mo = null;
        try {
            mo = new MessageObject(account, m, generateLayout, false);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
        return mo;
    }

    /** Чистый TL_message (нужен, в частности, для клавиатуры бота). */
    public static TLRPC.TL_message buildTlMessage(int account, KamiGramAnimeStore.Msg s) {
        if (s == null) {
            return null;
        }
        final TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = s.id;
        m.date = s.date;
        m.message = s.text == null ? "" : s.text;
        m.media = new TLRPC.TL_messageMediaEmpty();
        m.entities = new ArrayList<>();
        if (s.quotes != null) {
            for (KamiGramAnimeStore.Quote q : s.quotes) {
                if (q == null || q.length <= 0 || q.offset < 0
                    || q.offset + q.length > m.message.length()) {
                    continue;
                }
                final TLRPC.TL_messageEntityBlockquote e = new TLRPC.TL_messageEntityBlockquote();
                e.offset = q.offset;
                e.length = q.length;
                m.entities.add(e);
            }
        }
        // r141: видео серии — обычный messageMediaDocument, превью уже лежит
        // в родном хранилище. Поток плеер возьмёт из реестра по document.id.
        // Превью нет — видео всё равно прикрепляется и играет по тапу.
        if (s.videoDoc != 0) {
            // ссылку держим в реестре: тап по старому видео тоже играет
            KamiGramAnimePlayer.register(s.videoDoc, s.videoUrl, s.videoReferer);
            if (s.videoKind != null && !s.videoKind.isEmpty()) {
                KamiGramAnimePlayer.registerKind(s.videoDoc, s.videoKind);
            }
            final TLRPC.TL_messageMediaDocument media =
                new TLRPC.TL_messageMediaDocument();
            List<TLRPC.PhotoSize> thumbs = null;
            if (s.photo != null && !s.photo.isEmpty()
                && KamiGramAnimePhoto.exists(account, s.photo)) {
                thumbs = KamiGramAnimePhoto.buildPhoto(s.photo).sizes;
            }
            media.document = KamiGramAnimePlayer.buildChatDocument(s.videoDoc, thumbs,
                s.videoW, s.videoH, s.videoDur, s.videoSize, s.videoName);
            media.alt_documents = new ArrayList<>();
            m.media = media;
            if (s.videoLocal != null && !s.videoLocal.isEmpty()) {
                try {
                    if (new File(s.videoLocal).exists()) {
                        m.attachPath = s.videoLocal;
                    }
                } catch (Throwable ignore) {
                }
            }
            if (m.message.length() > 1000) {
                m.message = cut(m.message, 1000);
            }
            m.entities = new ArrayList<>();
            // r142: превью уже лежит внутри видео — ниже не перезаписывать.
        } else if (s.photo != null && !s.photo.isEmpty()
            && KamiGramAnimePhoto.exists(account, s.photo)) {
            // r140: фото — обычный messageMediaPhoto, файл уже лежит в родном
            // хранилище (его туда положил prepare). Нет файла — тихо остаёмся
            // текстом: сообщение никуда не падает.
            final TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 1;
            media.photo = KamiGramAnimePhoto.buildPhoto(s.photo);
            m.media = media;
            if (m.message.length() > 1000) {
                m.message = cut(m.message, 1000);
            }
            m.entities = new ArrayList<>();
        }
        if (s.out) {
            final long me;
            try {
                me = UserConfig.getInstance(account).getClientUserId();
            } catch (Throwable ignore) {
                return null;
            }
            m.from_id = peerUser(me);
            m.peer_id = peerBot();
            m.out = true;
            m.flags |= 2;
            m.unread = false;
            m.random_id = ((long) (int) (Math.random() * Integer.MAX_VALUE) << 32)
                | (System.currentTimeMillis() & 0xffffffffL) | ((long) m.id << 48);
        } else {
            m.from_id = peerBot();
            m.peer_id = peerBot();
            m.out = false;
            m.unread = false;
        }
        m.dialog_id = BOT_ID;
        if (s.inline != null && !s.inline.isEmpty()) {
            final TLRPC.TL_replyInlineMarkup markup = new TLRPC.TL_replyInlineMarkup();
            markup.rows = new ArrayList<>();
            for (List<KamiGramAnimeStore.Btn> row : s.inline) {
                if (row == null || row.isEmpty()) {
                    continue;
                }
                final TL_keyboard.TL_keyboardInlineButtonRow kr =
                    new TL_keyboard.TL_keyboardInlineButtonRow();
                kr.buttons = new ArrayList<>();
                for (KamiGramAnimeStore.Btn b : row) {
                    if (b == null) {
                        continue;
                    }
                    final TL_keyboard.TL_keyboardInlineButton btn =
                        new TL_keyboard.TL_keyboardInlineButton();
                    btn.text = b.t;
                    if (b.si != null) {
                        // r142: «Поиск» — инлайн в этом же чате (@anime + запрос)
                        final TL_keyboard.TL_inlineButtonTypeSwitchInline sw =
                            new TL_keyboard.TL_inlineButtonTypeSwitchInline();
                        sw.same_peer = true;
                        sw.query = b.si;
                        sw.peer_types = new ArrayList<>();
                        btn.type = sw;
                    } else if (b.u != null) {
                        final TL_keyboard.TL_inlineButtonTypeUrl url =
                            new TL_keyboard.TL_inlineButtonTypeUrl();
                        url.url = b.u;
                        btn.type = url;
                    } else {
                        final TL_keyboard.TL_inlineButtonTypeCallback cb =
                            new TL_keyboard.TL_inlineButtonTypeCallback();
                        try {
                            cb.data = (b.d == null ? "" : b.d).getBytes("UTF-8");
                        } catch (Throwable ignore) {
                            cb.data = new byte[0];
                        }
                        btn.type = cb;
                    }
                    kr.buttons.add(btn);
                }
                if (!kr.buttons.isEmpty()) {
                    markup.rows.add(kr);
                }
            }
            if (!markup.rows.isEmpty()) {
                m.reply_markup = markup;
            }
        } else if (s.reply != null && !s.reply.isEmpty()) {
            final TLRPC.TL_replyKeyboardMarkup markup = new TLRPC.TL_replyKeyboardMarkup();
            markup.resize = true;
            markup.is_persistent = true;
            markup.single_use = false;
            markup.selective = false;
            if (s.replyPlaceholder != null && !s.replyPlaceholder.isEmpty()) {
                markup.placeholder = s.replyPlaceholder;
            }
            markup.rows = new ArrayList<>();
            for (List<String> row : s.reply) {
                if (row == null || row.isEmpty()) {
                    continue;
                }
                final TL_keyboard.KeyboardButtonRow kr = new TL_keyboard.KeyboardButtonRow();
                kr.buttons = new ArrayList<>();
                for (String label : row) {
                    final TL_keyboard.TL_keyboardButton btn = new TL_keyboard.TL_keyboardButton();
                    btn.text = label == null ? "" : label;
                    btn.type = new TL_keyboard.TL_buttonTypeDefault();
                    kr.buttons.add(btn);
                }
                markup.rows.add(kr);
            }
            m.reply_markup = markup;
        }
        return m;
    }

    // ------------------------------------------------------------ сообщения: отправка

    private static List<List<String>> mainReplyKeyboard() {
        final ArrayList<List<String>> rows = new ArrayList<>();
        final ArrayList<String> row = new ArrayList<>();
        row.add("👤 Профиль");
        row.add("📚 Каталог");
        row.add("🏠 Главная");
        rows.add(row);
        return rows;
    }

    private static KamiGramAnimeStore.Msg newBotMsg(int account, String text) {
        final KamiGramAnimeStore.Msg m = new KamiGramAnimeStore.Msg();
        m.id = KamiGramAnimeStore.nextId(account);
        m.out = false;
        m.date = now();
        m.text = text;
        // Нижняя клавиатура не хранится в сообщениях: её отдаёт хук
        // loadBotKeyboard (postBotKeyboard) — так она видна всегда.
        return m;
    }

    private static MessageObject persistBot(int account, KamiGramAnimeStore.Msg m) {
        KamiGramAnimeStore.appendMsg(account, m);
        return buildMessage(account, m);
    }

    /** Живой пуш в открытый чат + превью диалога. Безопасно с любого потока. */
    private static void push(int account, MessageObject mo) {
        if (mo == null) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                ensureKnown(account);
                final MessagesController mc = MessagesController.getInstance(account);
                if (mc == null) {
                    return;
                }
                // диалог обязан существовать до обновления интерфейса
                if (mc.dialogs_dict.get(BOT_ID) == null) {
                    mc.dialogs_dict.put(BOT_ID, fakeDialog(account));
                }
                final ArrayList<MessageObject> list = new ArrayList<>(1);
                list.add(mo);
                mc.updateInterfaceWithMessages(BOT_ID, list, 0);
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
        });
    }

    private static void say(int account, KamiGramAnimeStore.Msg m) {
        push(account, persistBot(account, m));
    }

    /**
     * r140: сообщение с картинкой. Сначала картинка готовится родным
     * конвейером фото, потом сообщение уходит — одним целым, с подписью
     * и кнопками. Не скачалось — уходит обычным текстом.
     */
    private static void sayRich(int account, KamiGramAnimeStore.Msg m, String photoUrl) {
        if (m == null) {
            return;
        }
        if (photoUrl == null || photoUrl.isEmpty()) {
            say(account, m);
            return;
        }
        KamiGramAnimePhoto.prepare(account, photoUrl, (sizes, err) -> {
            if (sizes != null && !sizes.isEmpty()) {
                m.photo = sizes;
                m.photoUrl = photoUrl;
            }
            say(account, m);
        });
    }

    /**
     * r141: сообщение серии с прикреплённым видео. Превью готовится родным
     * конвейером (не вышло — пробуем постер, совсем не вышло — видео всё
     * равно прикрепляется и играет по тапу).
     */
    private static void sayRichVideo(int account, KamiGramAnimeStore.Msg m,
                                     String thumbUrl, String posterUrl, int tapMsgId) {
        if (m == null) {
            return;
        }
        if (thumbUrl == null || thumbUrl.isEmpty()) {
            sayRichVideoPoster(account, m, posterUrl, tapMsgId);
            return;
        }
        KamiGramAnimePhoto.prepare(account, thumbUrl, (sizes, err) -> {
            if (sizes != null && !sizes.isEmpty()) {
                attachVideoThumb(m, sizes, thumbUrl);
                deliverVideo(account, m, tapMsgId);
            } else {
                sayRichVideoPoster(account, m, posterUrl, tapMsgId);
            }
        });
    }

    private static void sayRichVideoPoster(int account, KamiGramAnimeStore.Msg m,
                                           String posterUrl, int tapMsgId) {
        if (posterUrl == null || posterUrl.isEmpty()) {
            deliverVideo(account, m, tapMsgId);
            return;
        }
        KamiGramAnimePhoto.prepare(account, posterUrl, (sizes, err) -> {
            if (sizes != null && !sizes.isEmpty()) {
                attachVideoThumb(m, sizes, posterUrl);
            }
            deliverVideo(account, m, tapMsgId);
        });
    }

    private static void attachVideoThumb(KamiGramAnimeStore.Msg m,
                                         ArrayList<KamiGramAnimePhoto.PSize> sizes,
                                         String url) {
        m.photo = sizes;
        m.photoUrl = url;
        int bw = 0;
        int bh = 0;
        for (KamiGramAnimePhoto.PSize p : sizes) {
            if (p != null && p.w > 0 && p.h > 0 && p.w * p.h > bw * bh) {
                bw = p.w;
                bh = p.h;
            }
        }
        if (bw > 0 && bh > 0) {
            m.videoW = bw;
            m.videoH = bh;
        }
    }

    /** Найти сообщение бота в истории. */
    private static KamiGramAnimeStore.Msg findMsg(int account, int msgId) {
        if (msgId <= 0) {
            return null;
        }
        try {
            for (KamiGramAnimeStore.Msg s : KamiGramAnimeStore.history(account)) {
                if (s != null && s.id == msgId) {
                    return s;
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** Правка на месте: тот же id, новый текст и кнопки. */
    private static void editMsg(int account, int tapMsgId, KamiGramAnimeStore.Msg fresh) {
        if (fresh == null || tapMsgId <= 0) {
            return;
        }
        try {
            final KamiGramAnimeStore.Msg old = findMsg(account, tapMsgId);
            if (old == null || old.out) {
                return;
            }
            fresh.id = tapMsgId;
            fresh.date = old.date;
            fresh.out = false;
            if (!KamiGramAnimeStore.updateMsg(account, fresh)) {
                return;
            }
            final MessageObject mo = buildMessage(account, fresh);
            if (mo == null) {
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    final MessagesController mc = MessagesController.getInstance(account);
                    if (mc == null) {
                        return;
                    }
                    final List<KamiGramAnimeStore.Msg> hist = KamiGramAnimeStore.history(account);
                    if (!hist.isEmpty() && hist.get(hist.size() - 1).id == tapMsgId) {
                        final MessageObject prev = buildMessage(account, fresh, false);
                        if (prev != null) {
                            final ArrayList<MessageObject> preview = new ArrayList<>(1);
                            preview.add(prev);
                            mc.dialogMessage.put(BOT_ID, preview);
                        }
                    }
                    final ArrayList<MessageObject> list = new ArrayList<>(1);
                    list.add(mo);
                    NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.replaceMessagesObjects, BOT_ID, list);
                    NotificationCenter.getInstance(account)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                }
            });
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Текстовый экран по тапу: правим то же сообщение, чужое — заменяем. */
    private static void showText(int account, int tapMsgId, KamiGramAnimeStore.Msg m) {
        if (m == null) {
            return;
        }
        if (tapMsgId > 0) {
            final KamiGramAnimeStore.Msg old = findMsg(account, tapMsgId);
            if (old != null && !old.out && old.videoDoc == 0
                && (old.photo == null || old.photo.isEmpty())) {
                m.photo = null;
                m.photoUrl = "";
                m.videoDoc = 0;
                editMsg(account, tapMsgId, m);
                return;
            }
            if (old != null && !old.out) {
                final ArrayList<Integer> ids = new ArrayList<>(1);
                ids.add(tapMsgId);
                deleteBotMessages(account, ids);
            }
        }
        say(account, m);
    }

    /** Карточка с постером по тапу: фото то же — правим, иначе заменяем. */
    private static void showDetail(int account, int tapMsgId, KamiGramAnimeStore.Msg m,
                                   String photoUrl) {
        if (m == null) {
            return;
        }
        if (tapMsgId > 0) {
            final KamiGramAnimeStore.Msg old = findMsg(account, tapMsgId);
            if (old != null && !old.out && old.videoDoc == 0
                && old.photo != null && !old.photo.isEmpty()) {
                m.photo = old.photo;
                m.photoUrl = old.photoUrl;
                editMsg(account, tapMsgId, m);
                return;
            }
            if (old != null && !old.out) {
                final ArrayList<Integer> ids = new ArrayList<>(1);
                ids.add(tapMsgId);
                deleteBotMessages(account, ids);
            }
        }
        sayRich(account, m, photoUrl);
    }

    /** Видео серии: новая серия — новым сообщением, та же — правим. */
    private static void deliverVideo(int account, KamiGramAnimeStore.Msg m, int tapMsgId) {
        if (m == null) {
            return;
        }
        if (tapMsgId > 0 && m.videoDoc != 0) {
            final KamiGramAnimeStore.Msg old = findMsg(account, tapMsgId);
            if (old != null && !old.out && old.videoDoc != 0
                && old.videoOrd == m.videoOrd) {
                editMsg(account, tapMsgId, m);
                return;
            }
            if (old != null && !old.out && old.videoDoc == 0) {
                final ArrayList<Integer> ids = new ArrayList<>(1);
                ids.add(tapMsgId);
                deleteBotMessages(account, ids);
            }
        }
        say(account, m);
    }

    /** Узнать вес видео и тихо дописать его в сообщение. */
    private static void warmSize(int account, int msgId, String url, String kind,
                                 String referer) {
        if (msgId <= 0 || url == null || url.isEmpty()) {
            return;
        }
        new Thread(() -> {
            KamiGramAnimeStore.Msg cur = null;
            for (int i = 0; i < 10 && cur == null; i++) {
                try {
                    cur = findMsg(account, msgId);
                    if (cur == null) {
                        Thread.sleep(1000);
                    }
                } catch (Throwable ignore) {
                    return;
                }
            }
            if (cur == null || cur.videoSize > 0) {
                return;
            }
            final long size;
            try {
                size = KamiGramAnimePlayer.probeSize(url, kind, referer);
            } catch (Throwable ignore) {
                return;
            }
            if (size <= 0) {
                return;
            }
            cur.videoSize = size;
            KamiGramAnimeStore.updateMsg(account, cur);
            final KamiGramAnimeStore.Msg fresh = cur;
            AndroidUtilities.runOnUIThread(() -> editMsg(account, msgId, fresh));
        }, "anime-size").start();
    }

    /** Скачать серию в память Telegram — для оффлайна и пересылки. */
    private static void downloadEpisode(int account, ChatActivity parent, int tapMsgId) {
        final KamiGramAnimeStore.Msg old = findMsg(account, tapMsgId);
        if (old == null || old.videoDoc == 0 || old.videoUrl == null
            || old.videoUrl.isEmpty()) {
            toast(parent, "не нашёл видео этого сообщения");
            return;
        }
        if (old.videoLocal != null && !old.videoLocal.isEmpty()
            && new File(old.videoLocal).exists()) {
            toast(parent, "✅ Уже скачана — смотри без интернета");
            return;
        }
        final String url = old.videoUrl;
        String kind = old.videoKind;
        if (kind == null || kind.isEmpty()) {
            kind = (url.contains(".m3u8") || url.contains(".m3u")) ? "hls" : "mp4";
        }
        if ("dash".equals(kind)) {
            toast(parent, "это видео — только онлайн");
            return;
        }
        toast(parent, "⏳ Качаю серию в память Telegram…");
        final long docId = old.videoDoc;
        final String kindF = kind;
        final String ref = old.videoReferer;
        final String name = old.videoName;
        new Thread(() -> {
            final String path;
            try {
                path = KamiGramAnimePlayer.downloadToCache(account, docId, url, kindF,
                    ref, name);
            } catch (Throwable t) {
                KamiGramLog.e(t);
                toast(parent, "не получилось скачать");
                return;
            }
            if (path == null || path.isEmpty()) {
                toast(parent, "не получилось скачать");
                return;
            }
            try {
                final KamiGramAnimeStore.Msg cur = findMsg(account, tapMsgId);
                if (cur == null) {
                    return;
                }
                cur.videoLocal = path;
                try {
                    cur.videoSize = new File(path).length();
                } catch (Throwable ignore) {
                }
                if (cur.inline != null) {
                    for (List<KamiGramAnimeStore.Btn> row : cur.inline) {
                        if (row == null) {
                            continue;
                        }
                        for (int i = 0; i < row.size(); i++) {
                            final KamiGramAnimeStore.Btn b = row.get(i);
                            if (b != null && b.d != null && b.d.startsWith("dl")) {
                                row.set(i, KamiGramAnimeStore.Btn.cb("✅ Скачано", b.d));
                            }
                        }
                    }
                }
                KamiGramAnimeStore.updateMsg(account, cur);
                AndroidUtilities.runOnUIThread(() -> {
                    editMsg(account, tapMsgId, cur);
                    toast(parent, "✅ Серия сохранена — смотри без интернета");
                });
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
        }, "anime-dl").start();
    }

    /** r140: страница сетки серий, на которой живёт серия ord. */
    private static int epPageOf(KamiGramAnimeApi.Detail d, int ord) {
        if (d == null) {
            return 1;
        }
        for (int i = 0; i < d.episodes.size(); i++) {
            if (d.episodes.get(i).ordinal == ord) {
                return i / EP_PER_PAGE + 1;
            }
        }
        return 1;
    }

    private static void sayError(int account, String error) {
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            "😔 " + (error == null || error.isEmpty() ? "не получилось загрузить" : error)
                + "\n\nПопробуйте ещё раз чуть позже.");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        m.reply = null;
        say(account, m);
    }

    // ------------------------------------------------------------ история: loadMessages

    private static void ensureSeeded(int account) {
        try {
            if (!KamiGramAnimeStore.history(account).isEmpty()) {
                return;
            }
            KamiGramAnimeStore.appendMsg(account, menuMsg(account));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /**
     * Локальный ответ на MessagesController.loadMessages для диалога бота.
     * Параметры повторяют реальный конвейер один в один.
     */
    public static void loadHistory(int account, int count, int maxId, int loadType,
                                   int lastMessageId, int mode, int classGuid, int loadIndex) {
        // сборка сообщений только в UI-потоке: внутри генерация раскладок
        AndroidUtilities.runOnUIThread(() -> {
            try {
                ensureSeeded(account);
                final ArrayList<MessageObject> objects = new ArrayList<>();
                boolean isEnd = true;
                int lastDate = 0;
                if (mode != ChatActivity.MODE_SCHEDULED) {
                    final List<KamiGramAnimeStore.Msg> hist = KamiGramAnimeStore.history(account);
                    final ArrayList<KamiGramAnimeStore.Msg> slice = new ArrayList<>();
                    for (int i = hist.size() - 1; i >= 0; i--) {
                        final KamiGramAnimeStore.Msg s = hist.get(i);
                        if (maxId > 0 && s.id >= maxId) {
                            continue;
                        }
                        slice.add(0, s);
                        if (slice.size() >= count) {
                            // есть ли ещё более старые?
                            for (int j = i - 1; j >= 0; j--) {
                                if (maxId <= 0 || hist.get(j).id < maxId) {
                                    isEnd = false;
                                    break;
                                }
                            }
                            break;
                        }
                    }
                    if (slice.size() < count) {
                        isEnd = true;
                    }
                    for (KamiGramAnimeStore.Msg s : slice) {
                        final MessageObject mo = buildMessage(account, s);
                        if (mo != null) {
                            objects.add(mo);
                            if (s.date > lastDate) {
                                lastDate = s.date;
                            }
                        }
                    }
                }
                NotificationCenter.getInstance(account).postNotificationName(
                    NotificationCenter.messagesDidLoad, BOT_ID, count, objects,
                    true, 0, lastMessageId, 0, lastDate, loadType, isEnd,
                    classGuid, loadIndex, maxId, 0, mode);
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
        });
    }

    // ------------------------------------------------------------ входящие от пользователя

    /** Перехват SendMessagesHelper.sendMessage для пира бота. */
    public static void onUserMessage(int account, SendMessagesHelper.SendMessageParams p) {
        try {
            if (p == null) {
                return;
            }
            String text = p.message != null ? p.message : p.caption;
            if (text == null) {
                text = "";
            }
            text = text.trim();
            final boolean hasMedia = p.photo != null || p.document != null
                || p.videoEditedInfo != null || p.location != null
                || (p.path != null && !p.path.isEmpty());
            if (text.isEmpty() && hasMedia) {
                text = "📎 Вложение";
            }
            if (text.isEmpty()) {
                // пересылка без текста и прочие пустые входящие — не теряем молча
                text = "📎 Пересланное сообщение";
            }
            if (text.length() > 1000) {
                text = text.substring(0, 1000);
            }
            // эхо пользователя — сразу
            final KamiGramAnimeStore.Msg echo = new KamiGramAnimeStore.Msg();
            echo.id = KamiGramAnimeStore.nextId(account);
            echo.out = true;
            echo.date = now();
            echo.text = text;
            push(account, persistBot(account, echo));
            routeUserText(account, text, hasMedia);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void routeUserText(int account, String text, boolean hasMedia) {
        final String await = KamiGramAnimeStore.await(account);
        String cmd = text;
        final int at = cmd.indexOf('@');
        if (cmd.startsWith("/") && at > 0) {
            cmd = cmd.substring(0, at);
        }
        if ("/start".equalsIgnoreCase(cmd) || "/menu".equalsIgnoreCase(cmd)
            || "🏠 Главная".equals(text) || "Главная".equals(text)) {
            KamiGramAnimeStore.setAwait(account, "");
            say(account, menuMsg(account));
            return;
        }
        if ("/catalog".equalsIgnoreCase(cmd) || "📚 Каталог".equals(text) || "Каталог".equals(text)) {
            KamiGramAnimeStore.setAwait(account, "");
            say(account, catalogMsg(account));
            return;
        }
        if ("👤 Профиль".equals(text) || "Профиль".equals(text) || "/profile".equalsIgnoreCase(cmd)
            || "❤️ Избранное".equals(text) || "Избранное".equals(text)
            || "/favorites".equalsIgnoreCase(cmd) || "/fav".equalsIgnoreCase(cmd)) {
            KamiGramAnimeStore.setAwait(account, "");
            say(account, userListMsg(account, "fav"));
            return;
        }
        if ("/search".equalsIgnoreCase(cmd)) {
            askSearch(account);
            return;
        }
        if ("/random".equalsIgnoreCase(cmd)) {
            KamiGramAnimeStore.setAwait(account, "");
            sendRandom(account);
            return;
        }
        if ("/calendar".equalsIgnoreCase(cmd) || "📅 Календарь".equals(text)
            || "Календарь".equals(text)) {
            KamiGramAnimeStore.setAwait(account, "");
            sendShikiCalendar(account);
            return;
        }
        if (await.startsWith("goto:")) {
            final String digits = text.replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) {
                try {
                    final int releaseId = Integer.parseInt(await.substring(5));
                    final int ord = Integer.parseInt(digits);
                    KamiGramAnimeStore.setAwait(account, "");
                    sendEpisode(account, null, releaseId, ord, 0, 0);
                    return;
                } catch (Throwable ignore) {
                }
            }
            final KamiGramAnimeStore.Msg m = newBotMsg(account,
                "🔢 Напишите номер серии цифрами — например, 12.");
            m.reply = null;
            say(account, m);
            return;
        }
        if ("search".equals(await) || !text.startsWith("/")) {
            if (text.startsWith("📎")) {
                final KamiGramAnimeStore.Msg m = newBotMsg(account,
                    "🤖 Я понимаю только текст: напишите название аниме или откройте меню.");
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m"),
                    KamiGramAnimeStore.Btn.sw("🔍 Поиск", "")));
                m.inline = kb;
                m.reply = null;
                say(account, m);
                return;
            }
            KamiGramAnimeStore.setAwait(account, "");
            sendSearch(account, text, 1);
            return;
        }
        KamiGramAnimeStore.setAwait(account, "");
        say(account, menuMsg(account));
    }

    private static void askSearch(int account) {
        KamiGramAnimeStore.setAwait(account, "search");
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            "🔍 Напишите название аниме — найду по всему каталогу.");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        m.reply = null;
        say(account, m);
    }

    // ------------------------------------------------------------ колбэки кнопок

    /** Перехват SendMessagesHelper.sendCallback для сообщений бота. */
    public static void onCallback(int account, ChatActivity parent, MessageObject message,
                                  TL_keyboard.KeyboardButtonProto button) {
        try {
            if (button == null) {
                return;
            }
            String data = "";
            try {
                final TL_keyboard.TL_inlineButtonTypeCallback t = TLKeyboardHelper.getType(
                    button, TL_keyboard.TL_inlineButtonTypeCallback.class);
                if (t != null && t.data != null) {
                    data = new String(t.data, "UTF-8");
                } else if (button.getData() != null) {
                    data = new String(button.getData(), "UTF-8");
                }
            } catch (Throwable ignore) {
            }
            int tapMsgId = 0;
            try {
                tapMsgId = message == null ? 0 : message.getId();
            } catch (Throwable ignore2) {
            }
            routeCallback(account, parent, data == null ? "" : data, tapMsgId);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static Context callbackContext(ChatActivity parent) {
        try {
            if (parent != null && parent.getParentActivity() != null) {
                return parent.getParentActivity();
            }
        } catch (Throwable ignore) {
        }
        return ApplicationLoader.applicationContext;
    }

    private static void toast(ChatActivity parent, String text) {
        try {
            KamiGramUi.notify(callbackContext(parent), text);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static int intArg(String data, int index) {
        try {
            final String[] parts = data.split(":");
            return Integer.parseInt(parts[index]);
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static void routeCallback(int account, ChatActivity parent, String data,
                                      int tapMsgId) {
        if (data.isEmpty()) {
            return;
        }
        final char c0 = data.charAt(0);
        // --- односимвольные и короткие команды
        if ("m".equals(data)) {
            showText(account, tapMsgId, menuMsg(account));
            return;
        }
        if ("cat".equals(data)) {
            showText(account, tapMsgId, catalogMsg(account));
            return;
        }
        if ("prof".equals(data) || "fav".equals(data)) {
            showText(account, tapMsgId, userListMsg(account, "fav"));
            return;
        }
        if ("sea".equals(data)) {
            askSearch(account);
            return;
        }
        if ("rnd".equals(data)) {
            sendRandom(account);
            return;
        }
        if ("rec".equals(data)) {
            sendListKind(account, "rec", 1);
            return;
        }
        if ("shcal".equals(data)) {
            sendShikiCalendar(account);
            return;
        }
        if ("top".equals(data)) {
            sendTopOngoing(account);
            return;
        }
        if ("cont".equals(data)) {
            showText(account, tapMsgId, continueMsg(account));
            return;
        }
        if ("gen".equals(data)) {
            sendGenres(account);
            return;
        }
        if (data.startsWith("new")) {
            sendFavNews(account, parent, tapMsgId);
            return;
        }
        if (data.startsWith("pop")) {
            sendListKind(account, "pop", data.length() > 4 ? intArg(data, 1) : 1);
            return;
        }
        if (data.startsWith("ong")) {
            sendListKind(account, "ong", data.length() > 4 ? intArg(data, 1) : 1);
            return;
        }
        if (data.startsWith("mov")) {
            sendListKind(account, "mov", data.length() > 4 ? intArg(data, 1) : 1);
            return;
        }
        if (data.startsWith("seap:")) {
            final String q = lastQuery.get(account);
            if (q == null || q.isEmpty()) {
                askSearch(account);
            } else {
                sendSearch(account, q, Math.max(1, intArg(data, 1)));
            }
            return;
        }
        // --- жанр g<ID>[:P]
        if (c0 == 'g' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            final String[] parts = data.split(":");
            try {
                sendGenre(account, Integer.parseInt(parts[0].substring(1)),
                    parts.length > 1 ? Math.max(1, Integer.parseInt(parts[1])) : 1);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- страница аниме a<ID>[:EP]
        if (c0 == 'a' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            final String[] parts = data.split(":");
            try {
                sendAnime(account, Integer.parseInt(parts[0].substring(1)),
                    parts.length > 1 ? Math.max(1, Integer.parseInt(parts[1])) : 1, tapMsgId);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r141: серия-видео e<ID>:<ord>[:<pg>] — переключает видео на месте
        if (c0 == 'e' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            final String[] parts = data.split(":");
            try {
                sendEpisode(account, parent, Integer.parseInt(parts[0].substring(1)),
                    parts.length > 1 ? Math.max(1, Integer.parseInt(parts[1])) : 1,
                    tapMsgId,
                    parts.length > 2 ? Math.max(0, Integer.parseInt(parts[2])) : 0);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- HLS h<ID>:<ord>:<q>
        if (c0 == 'h' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            final String[] parts = data.split(":");
            try {
                playHls(account, parent, Integer.parseInt(parts[0].substring(1)),
                    parts.length > 1 ? Math.max(1, Integer.parseInt(parts[1])) : 1,
                    parts.length > 2 ? parts[2] : "max");
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r141: качество q<ID>:<ord>:<q> — запомнить и переключить видео
        if (c0 == 'q' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            final String[] parts = data.split(":");
            try {
                final String q = parts.length > 2 ? parts[2] : "max";
                KamiGramAnimeStore.setQuality(account, q);
                toast(parent, "📺 Качество: " + ("max".equals(q) ? "максимум" : q + "p"));
                sendEpisode(account, parent, Integer.parseInt(parts[0].substring(1)),
                    parts.length > 1 ? Math.max(1, Integer.parseInt(parts[1])) : 1,
                    tapMsgId, 0);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r140: кадры Шикимори ss<ID>[:a<AID>]
        if (data.startsWith("ss")) {
            final String[] parts = data.substring(2).split(":");
            try {
                final int shiki = Integer.parseInt(parts[0]);
                int back = 0;
                if (parts.length > 1 && parts[1].startsWith("a")) {
                    back = Integer.parseInt(parts[1].substring(1));
                }
                sendShots(account, shiki, back);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r140: связанное sr<ID>[:a<AID>]
        if (data.startsWith("sr")) {
            final String[] parts = data.substring(2).split(":");
            try {
                final int shiki = Integer.parseInt(parts[0]);
                int back = 0;
                if (parts.length > 1 && parts[1].startsWith("a")) {
                    back = Integer.parseInt(parts[1].substring(1));
                }
                sendRelated(account, shiki, back);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r140: смотреть с Шикимори sw<ID>
        if (data.startsWith("sw")) {
            try {
                sendShikiWatch(account, parent, Integer.parseInt(data.substring(2)));
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- r140: страница Шикимори s<ID>
        if (c0 == 's' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            try {
                sendShikiTitle(account, Integer.parseInt(data.substring(1)));
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- списки w/p/d<ID>
        if ((c0 == 'w' || c0 == 'p' || c0 == 'd') && data.length() > 1
            && Character.isDigit(data.charAt(1))) {
            try {
                final String list = c0 == 'w' ? "watching" : (c0 == 'p' ? "planned" : "postponed");
                toggleUserList(account, parent, list, Integer.parseInt(data.substring(1)), tapMsgId);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- избранное f<ID>
        if (c0 == 'f' && data.length() > 1 && Character.isDigit(data.charAt(1))) {
            try {
                toggleFavList(account, parent, Integer.parseInt(data.substring(1)), tapMsgId);
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- убрать из списка x<ID>:<w|p|d|v>
        if (c0 == 'x') {
            final String[] parts = data.split(":");
            try {
                final int id = Integer.parseInt(parts[0].substring(1));
                final String list = parts.length > 1 && "p".equals(parts[1]) ? "planned"
                    : (parts.length > 1 && "d".equals(parts[1]) ? "postponed"
                    : (parts.length > 1 && "v".equals(parts[1]) ? "fav" : "watching"));
                KamiGramAnimeStore.removeFromList(account, list, id);
                toast(parent, "Убрано из списка");
                showText(account, tapMsgId, userListMsg(account, list));
            } catch (Throwable ignore) {
            }
            return;
        }
        // --- скачать серию dl<ID>:<ord>
        if (data.startsWith("dl")) {
            downloadEpisode(account, parent, tapMsgId);
            return;
        }
        // --- перейти к серии goto<ID>
        if (data.startsWith("goto")) {
            try {
                final int id = Integer.parseInt(data.substring(4));
                KamiGramAnimeStore.setAwait(account, "goto:" + id);
                final KamiGramAnimeStore.Msg m = newBotMsg(account,
                    "🔢 Напишите номер серии цифрами — например, 12.");
                m.reply = null;
                say(account, m);
            } catch (Throwable ignore) {
            }
            return;
        }
        if (data.startsWith("dub")) {
            final String[] parts = data.substring(3).split(":");
            try {
                final int sid = Integer.parseInt(parts[0]);
                if (parts.length > 1) {
                    setYaniDub(account, parent, sid, Integer.parseInt(parts[1]), tapMsgId);
                } else {
                    sendDubPicker(account, sid, tapMsgId);
                }
            } catch (Throwable ignore) {
            }
            return;
        }
    }

    // ------------------------------------------------------------ экраны: текст и кнопки

    private static ArrayList<KamiGramAnimeStore.Btn> row(KamiGramAnimeStore.Btn... buttons) {
        final ArrayList<KamiGramAnimeStore.Btn> r = new ArrayList<>();
        for (KamiGramAnimeStore.Btn b : buttons) {
            r.add(b);
        }
        return r;
    }

    private static String rankOf(int watchedCount) {
        if (watchedCount >= 100) {
            return "Легенда";
        }
        if (watchedCount >= 40) {
            return "Отаку";
        }
        if (watchedCount >= 15) {
            return "Знаток";
        }
        if (watchedCount >= 5) {
            return "Любитель";
        }
        return "Новичок";
    }

    private static KamiGramAnimeStore.Msg menuMsg(int account) {
        KamiGramAnimeStore.setAwait(account, "");
        final String head = "Добро пожаловать в Tsuyu Anime\n\n";
        final String quote = "📺 Доступные качества: 1080p, 720p, 480p — все тайтлы\n"
            + "🎙 Озвучка AniLibria, и ещё более 30+\n"
            + "Все аниме бесплатно и без рекламы";
        final KamiGramAnimeStore.Msg m = newBotMsg(account, head + quote);
        m.quotes.add(new KamiGramAnimeStore.Quote(head.length(), quote.length()));
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("⚡ Рекомендации", "rec"),
            KamiGramAnimeStore.Btn.cb("🎲 Случайное", "rnd")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🆕 Новые серии", "new"),
            KamiGramAnimeStore.Btn.cb("📅 Календарь", "shcal")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🟢 Топ онгоинги", "top"),
            KamiGramAnimeStore.Btn.cb("▶ Продолжить", "cont")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("📚 Каталог", "cat"),
            KamiGramAnimeStore.Btn.cb("❤️ Избранное", "fav")));
        kb.add(row(KamiGramAnimeStore.Btn.sw("🔍 Поиск", "")));
        m.inline = kb;
        return m;
    }

    private static KamiGramAnimeStore.Msg catalogMsg(int account) {
        KamiGramAnimeStore.setAwait(account, "");
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            "📚 Каталог — все тайтлы с озвучкой AniLibria\n\nВыберите раздел:");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("🔥 Популярное", "pop"),
            KamiGramAnimeStore.Btn.cb("🆕 Новые серии", "new")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("📼 Онгоинги", "ong"),
            KamiGramAnimeStore.Btn.cb("🎬 Фильмы", "mov")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🎭 По жанрам", "gen"),
            KamiGramAnimeStore.Btn.cb("🎲 Случайное", "rnd")));
        kb.add(row(KamiGramAnimeStore.Btn.sw("🔍 Поиск", ""),
            KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static KamiGramAnimeStore.Msg profileMsg(int account) {
        KamiGramAnimeStore.setAwait(account, "");
        final int watching = KamiGramAnimeStore.listCount(account, "watching");
        final int planned = KamiGramAnimeStore.listCount(account, "planned");
        final int postponed = KamiGramAnimeStore.listCount(account, "postponed");
        final List<KamiGramAnimeStore.Entry> cont = KamiGramAnimeStore.continueEntries(account);
        final StringBuilder sb = new StringBuilder("👤 Профиль\n\n");
        sb.append("⭐ Смотрю: ").append(watching).append("\n");
        sb.append("⏳ В планах: ").append(planned).append("\n");
        sb.append("📼 Отложено: ").append(postponed).append("\n");
        sb.append("🔰 Ранг: ").append(rankOf(cont.size()));
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("⭐ Смотрю", "lw"),
            KamiGramAnimeStore.Btn.cb("⏳ В планах", "lp")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("📼 Отложено", "ld"),
            KamiGramAnimeStore.Btn.cb("▶ Продолжить", "cont")));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static String listTitle(String list) {
        if ("fav".equals(list)) {
            return "❤️ Избранное";
        }
        if ("planned".equals(list)) {
            return "⏳ В планах";
        }
        if ("postponed".equals(list)) {
            return "📼 Отложено";
        }
        return "⭐ Смотрю";
    }

    private static KamiGramAnimeStore.Msg userListMsg(int account, String list) {
        final List<KamiGramAnimeStore.Entry> entries = KamiGramAnimeStore.listEntries(account, list);
        final KamiGramAnimeStore.Msg m;
        if (entries.isEmpty()) {
            m = newBotMsg(account, listTitle(list) + "\n\nПока пусто. Откройте любое аниме "
                + "и нажмите кнопку списка — оно появится здесь.");
        } else {
            final StringBuilder sb = new StringBuilder(listTitle(list)).append("\n");
            final int show = Math.min(entries.size(), 20);
            for (int i = 0; i < show; i++) {
                final KamiGramAnimeStore.Entry e = entries.get(i);
                sb.append("\n").append(i + 1).append(". ").append(e.name);
                if (e.episode > 0) {
                    if ("fav".equals(list)) {
                        sb.append(" · вышла ").append(e.episode).append(" серия");
                    } else {
                        sb.append(" — ").append(e.episode).append(" серия");
                    }
                }
            }
            if (entries.size() > show) {
                sb.append("\n…и ещё ").append(entries.size() - show);
            }
            m = newBotMsg(account, sb.toString());
        }
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final String tag = "fav".equals(list) ? "v"
            : ("planned".equals(list) ? "p" : ("postponed".equals(list) ? "d" : "w"));
        final int show = Math.min(entries.size(), 10);
        for (int i = 0; i < show; i++) {
            final KamiGramAnimeStore.Entry e = entries.get(i);
            kb.add(row(KamiGramAnimeStore.Btn.cb(cut(e.name, 30), "a" + e.id),
                KamiGramAnimeStore.Btn.cb("❌", "x" + e.id + ":" + tag)));
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static KamiGramAnimeStore.Msg continueMsg(int account) {
        final List<KamiGramAnimeStore.Entry> entries = KamiGramAnimeStore.continueEntries(account);
        final KamiGramAnimeStore.Msg m;
        if (entries.isEmpty()) {
            m = newBotMsg(account, "▶ Продолжить смотреть\n\nВы пока ничего не смотрели. "
                + "Выберите аниме — и оно появится здесь.");
        } else {
            final StringBuilder sb = new StringBuilder("▶ Продолжить смотреть\n");
            final int show = Math.min(entries.size(), 10);
            for (int i = 0; i < show; i++) {
                final KamiGramAnimeStore.Entry e = entries.get(i);
                sb.append("\n").append(i + 1).append(". ").append(e.name);
                if (e.episode > 0) {
                    sb.append(" — ").append(e.episode).append(" серия");
                    if (e.total > 0) {
                        sb.append(" из ").append(e.total);
                    }
                }
            }
            m = newBotMsg(account, sb.toString());
        }
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final int show = Math.min(entries.size(), 10);
        for (int i = 0; i < show; i++) {
            final KamiGramAnimeStore.Entry e = entries.get(i);
            final int pg = e.episode > 0 ? (e.episode - 1) / EP_PER_PAGE + 1 : 1;
            kb.add(row(KamiGramAnimeStore.Btn.cb(
                "▶ " + cut(e.name, 26) + (e.episode > 0 ? " · " + e.episode + " с." : ""),
                "a" + e.id + ":" + pg)));
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    // ------------------------------------------------------------ экраны: сеть

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static String fmtRating(double rating) {
        if (rating <= 0) {
            return "—";
        }
        final String s = String.valueOf(Math.round(rating * 10) / 10.0);
        return s;
    }

    private static void cacheRelease(KamiGramAnimeApi.Release r) {
        if (r == null || r.id == 0) {
            return;
        }
        try {
            if (releaseCache.size() > 200) {
                releaseCache.clear();
            }
            releaseCache.put(r.id, r);
        } catch (Throwable ignore) {
        }
    }

    private static void cacheDetail(KamiGramAnimeApi.Detail d) {
        if (d == null || d.release == null) {
            return;
        }
        try {
            if (detailCache.size() > 60) {
                detailCache.clear();
            }
            detailCache.put(d.release.id, d);
            cacheRelease(d.release);
        } catch (Throwable ignore) {
        }
    }

    /** Списки каталога: rec/pop/ong/mov/new. */
    private static void sendListKind(int account, String kind, int page) {
        if (page < 1) {
            page = 1;
        }
        final Map<String, String> f;
        final String title;
        if ("rec".equals(kind)) {
            f = KamiGramAnimeApi.f("sorting", "RATING_DESC");
            title = "⚡ Рекомендации";
        } else if ("pop".equals(kind)) {
            f = KamiGramAnimeApi.f("sorting", "RATING_DESC");
            title = "🔥 Популярное";
        } else if ("ong".equals(kind)) {
            f = KamiGramAnimeApi.f("publish_statuses", "IS_ONGOING");
            title = "📼 Онгоинги";
        } else if ("mov".equals(kind)) {
            f = KamiGramAnimeApi.f("types", "MOVIE");
            title = "🎬 Фильмы";
        } else {
            f = KamiGramAnimeApi.f();
            title = "🆕 Новые серии";
        }
        final String tag = kind;
        final int pg = page;
        KamiGramAnimeApi.catalogAsync(f, pg, PAGE_SIZE, (res, err) -> {
            if (err != null || res == null) {
                sayError(account, err);
                return;
            }
            final StringBuilder sb = new StringBuilder(title);
            sb.append(" — ").append(res.total).append("\n");
            int n = (pg - 1) * PAGE_SIZE;
            for (KamiGramAnimeApi.Release r : res.items) {
                cacheRelease(r);
                n++;
                sb.append("\n").append(n).append(". ").append(r.title);
                if (r.year > 0) {
                    sb.append(" (").append(r.year).append(")");
                }
                sb.append(" ⭐").append(fmtRating(r.rating));
                if (r.episodesTotal > 0) {
                    sb.append(" · ").append(r.episodesTotal).append(" эп.");
                }
            }
            final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
            final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
            for (KamiGramAnimeApi.Release r : res.items) {
                kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
            }
            kb.add(pagerRow(tag + ":" + pg + "/" + res.totalPages, pg, res.totalPages,
                tag + ":", "m"));
            m.inline = kb;
            say(account, m);
        });
    }

    private static ArrayList<KamiGramAnimeStore.Btn> pagerRow(String label, int page,
                                                              int totalPages, String prefix,
                                                              String home) {
        final ArrayList<KamiGramAnimeStore.Btn> r = new ArrayList<>();
        if (page > 1) {
            r.add(KamiGramAnimeStore.Btn.cb("◀", prefix + (page - 1)));
        }
        r.add(KamiGramAnimeStore.Btn.cb(page + "/" + Math.max(1, totalPages), prefix + page));
        if (page < totalPages) {
            r.add(KamiGramAnimeStore.Btn.cb("▶", prefix + (page + 1)));
        }
        if (!"m".equals(home)) {
            r.add(KamiGramAnimeStore.Btn.cb("🏠", home));
        }
        if (r.size() == 1) {
            r.clear();
            r.add(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m"));
        }
        return r;
    }

    private static void sendSearch(int account, String query, int page) {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            askSearch(account);
            return;
        }
        lastQuery.put(account, q);
        new Thread(() -> {
            try {
                final Map<String, String> p = new LinkedHashMap<>();
                p.put("q", q);
                p.put("limit", String.valueOf(PAGE_SIZE));
                p.put("offset", String.valueOf((page - 1) * PAGE_SIZE));
                final List<JSONObject> items = Yani.list(p);
                if (items == null || items.isEmpty()) {
                    if (page > 1) {
                        sayYaniEnd(account, q);
                    } else {
                        sendSearchLibria(account, q, page);
                    }
                    return;
                }
                sayYaniList(account, q, page, items);
            } catch (Throwable t) {
                if (page > 1) {
                    sayYaniEnd(account, q);
                } else {
                    sendSearchLibria(account, q, page);
                }
            }
        }, "anime-search").start();
    }

    private static void sayYaniEnd(int account, String q) {
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            "🔍 «" + cut(q, 60) + "» — больше ничего нет.");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("🔍 Искать снова", "sea"),
            KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        say(account, m);
    }

    private static void sayYaniList(int account, String q, int page, List<JSONObject> items) {
        final StringBuilder sb = new StringBuilder("🔍 «").append(cut(q, 60)).append("»\n");
        int n = (page - 1) * PAGE_SIZE;
        for (JSONObject o : items) {
            if (o == null) {
                continue;
            }
            n++;
            sb.append("\n").append(n).append(". ").append(J.str(o, "title"));
            final int year = J.intOf(o, "year");
            if (year > 0) {
                sb.append(" (").append(year).append(")");
            }
            final double rating = yaniRating(o);
            if (rating > 0) {
                sb.append(" ⭐").append(fmtRating(rating));
            }
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        for (JSONObject o : items) {
            if (o == null) {
                continue;
            }
            final int sid = YANI_SID + J.intOf(o, "anime_id");
            kb.add(row(KamiGramAnimeStore.Btn.cb(cut(J.str(o, "title"), 34), "a" + sid)));
        }
        final int totalPages = items.size() >= PAGE_SIZE ? page + 1 : page;
        kb.add(pagerRow("", page, totalPages, "seap:", "m"));
        m.inline = kb;
        say(account, m);
    }

    private static void sendSearchLibria(int account, String query, int page) {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            askSearch(account);
            return;
        }
        lastQuery.put(account, q);
        KamiGramAnimeApi.catalogAsync(KamiGramAnimeApi.f("search", q), page, PAGE_SIZE,
            (res, err) -> {
                if (err != null || res == null) {
                    sayError(account, err);
                    return;
                }
                if (res.items.isEmpty()) {
                    final KamiGramAnimeStore.Msg empty = newBotMsg(account,
                        "🔍 «" + cut(q, 60) + "» — ничего не найдено.\n\n"
                            + "Попробуйте другое название: русское или английское.");
                    final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                    kb.add(row(KamiGramAnimeStore.Btn.cb("🔍 Искать снова", "sea"),
                        KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                    empty.inline = kb;
                    say(account, empty);
                    return;
                }
                final StringBuilder sb = new StringBuilder("🔍 «").append(cut(q, 60))
                    .append("» — ").append(res.total).append("\n");
                int n = (page - 1) * PAGE_SIZE;
                for (KamiGramAnimeApi.Release r : res.items) {
                    cacheRelease(r);
                    n++;
                    sb.append("\n").append(n).append(". ").append(r.title);
                    if (r.year > 0) {
                        sb.append(" (").append(r.year).append(")");
                    }
                    sb.append(" ⭐").append(fmtRating(r.rating));
                }
                final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                for (KamiGramAnimeApi.Release r : res.items) {
                    kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
                }
                kb.add(pagerRow("", page, res.totalPages, "seap:", "m"));
                m.inline = kb;
                say(account, m);
            });
    }

    private static void sendRandom(int account) {
        KamiGramAnimeApi.randomAsync((res, err) -> {
            if (err != null || res == null) {
                sayError(account, err);
                return;
            }
            sendAnime(account, res.id, 1, 0);
        });
    }

    private static void sendGenres(int account) {
        KamiGramAnimeApi.genresAsync((res, err) -> {
            if (err != null || res == null || res.isEmpty()) {
                sayError(account, err);
                return;
            }
            final KamiGramAnimeStore.Msg m = newBotMsg(account,
                "🎭 Выберите жанр — покажу тайтлы:");
            final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
            ArrayList<KamiGramAnimeStore.Btn> row = null;
            for (KamiGramAnimeApi.Genre g : res) {
                if (row == null) {
                    row = new ArrayList<>();
                }
                row.add(KamiGramAnimeStore.Btn.cb(cut(g.name, 16) + " · " + g.total, "g" + g.id));
                if (row.size() == 2) {
                    kb.add(row);
                    row = null;
                }
            }
            if (row != null) {
                kb.add(row);
            }
            kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
            m.inline = kb;
            say(account, m);
        });
    }

    private static void sendGenre(int account, int genreId, int page) {
        KamiGramAnimeApi.catalogAsync(KamiGramAnimeApi.f("genres", String.valueOf(genreId)),
            page, PAGE_SIZE, (res, err) -> {
                if (err != null || res == null) {
                    sayError(account, err);
                    return;
                }
                final StringBuilder sb = new StringBuilder("🎭 Жанр — ")
                    .append(res.total).append("\n");
                int n = (page - 1) * PAGE_SIZE;
                for (KamiGramAnimeApi.Release r : res.items) {
                    cacheRelease(r);
                    n++;
                    sb.append("\n").append(n).append(". ").append(r.title);
                    if (r.year > 0) {
                        sb.append(" (").append(r.year).append(")");
                    }
                    sb.append(" ⭐").append(fmtRating(r.rating));
                }
                final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                for (KamiGramAnimeApi.Release r : res.items) {
                    kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
                }
                kb.add(pagerRow("", page, res.totalPages, "g" + genreId + ":", "m"));
                m.inline = kb;
                say(account, m);
            });
    }

    private static double releaseRating(KamiGramAnimeApi.Release r) {
        return r == null ? 0 : r.rating;
    }

    /** 🔥 Сейчас смотрят: онгоинги по счётчику watching. */
    private static void sendHot(int account) {
        KamiGramAnimeApi.catalogAsync(KamiGramAnimeApi.f("publish_statuses", "IS_ONGOING"),
            1, 50, (res, err) -> {
                if (err != null || res == null || res.items.isEmpty()) {
                    sayError(account, err);
                    return;
                }
                final ArrayList<KamiGramAnimeApi.Release> items =
                    new ArrayList<>(res.items);
                for (int i = 0; i < items.size(); i++) {
                    for (int j = i + 1; j < items.size(); j++) {
                        if (items.get(j).watching > items.get(i).watching) {
                            final KamiGramAnimeApi.Release tmp = items.get(i);
                            items.set(i, items.get(j));
                            items.set(j, tmp);
                        }
                    }
                }
                final StringBuilder sb = new StringBuilder("🔥 Сейчас смотрят\n");
                final int show = Math.min(items.size(), 10);
                for (int i = 0; i < show; i++) {
                    final KamiGramAnimeApi.Release r = items.get(i);
                    cacheRelease(r);
                    sb.append("\n").append(i + 1).append(". ").append(r.title)
                        .append(" — 👀 ").append(r.watching);
                }
                final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                for (int i = 0; i < show; i++) {
                    final KamiGramAnimeApi.Release r = items.get(i);
                    kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
                }
                kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                m.inline = kb;
                say(account, m);
            });
    }

    /** 🟢 Топ онгоинги: онгоинги по рейтингу. */
    private static void sendTopOngoing(int account) {
        KamiGramAnimeApi.catalogAsync(KamiGramAnimeApi.f("publish_statuses", "IS_ONGOING"),
            1, 50, (res, err) -> {
                if (err != null || res == null || res.items.isEmpty()) {
                    sayError(account, err);
                    return;
                }
                final ArrayList<KamiGramAnimeApi.Release> items =
                    new ArrayList<>(res.items);
                for (int i = 0; i < items.size(); i++) {
                    for (int j = i + 1; j < items.size(); j++) {
                        if (releaseRating(items.get(j)) > releaseRating(items.get(i))) {
                            final KamiGramAnimeApi.Release tmp = items.get(i);
                            items.set(i, items.get(j));
                            items.set(j, tmp);
                        }
                    }
                }
                final StringBuilder sb = new StringBuilder("🟢 Топ онгоинги\n");
                final int show = Math.min(items.size(), 10);
                for (int i = 0; i < show; i++) {
                    final KamiGramAnimeApi.Release r = items.get(i);
                    cacheRelease(r);
                    sb.append("\n").append(i + 1).append(". ").append(r.title)
                        .append(" ⭐").append(fmtRating(r.rating));
                }
                final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                for (int i = 0; i < show; i++) {
                    final KamiGramAnimeApi.Release r = items.get(i);
                    kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
                }
                kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                m.inline = kb;
                say(account, m);
            });
    }

    /** 📅 Расписание: онгоинги, сгруппированные по дню выхода. */
    private static void sendSchedule(int account) {
        KamiGramAnimeApi.catalogAsync(KamiGramAnimeApi.f("publish_statuses", "IS_ONGOING"),
            1, 50, (res, err) -> {
                if (err != null || res == null || res.items.isEmpty()) {
                    sayError(account, err);
                    return;
                }
                final String[] days = {"Понедельник", "Вторник", "Среда", "Четверг",
                    "Пятница", "Суббота", "Воскресенье"};
                final StringBuilder sb = new StringBuilder("📅 Расписание выхода серий\n");
                final ArrayList<KamiGramAnimeApi.Release> btns = new ArrayList<>();
                for (String day : days) {
                    final ArrayList<KamiGramAnimeApi.Release> group = new ArrayList<>();
                    for (KamiGramAnimeApi.Release r : res.items) {
                        if (day.equalsIgnoreCase(r.publishDay)) {
                            group.add(r);
                        }
                    }
                    if (group.isEmpty()) {
                        continue;
                    }
                    sb.append("\n").append(day).append(":\n");
                    for (KamiGramAnimeApi.Release r : group) {
                        cacheRelease(r);
                        sb.append("• ").append(r.title).append("\n");
                        if (btns.size() < 20) {
                            btns.add(r);
                        }
                    }
                }
                final ArrayList<KamiGramAnimeApi.Release> rest = new ArrayList<>();
                for (KamiGramAnimeApi.Release r : res.items) {
                    boolean known = false;
                    for (String day : days) {
                        if (day.equalsIgnoreCase(r.publishDay)) {
                            known = true;
                            break;
                        }
                    }
                    if (!known) {
                        rest.add(r);
                    }
                }
                if (!rest.isEmpty()) {
                    sb.append("\nДругие дни:\n");
                    for (KamiGramAnimeApi.Release r : rest) {
                        cacheRelease(r);
                        sb.append("• ").append(r.title).append("\n");
                        if (btns.size() < 20) {
                            btns.add(r);
                        }
                    }
                }
                final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString().trim());
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                for (KamiGramAnimeApi.Release r : btns) {
                    kb.add(row(KamiGramAnimeStore.Btn.cb(cut(r.title, 34), "a" + r.id)));
                }
                kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                m.inline = kb;
                say(account, m);
            });
    }

    // ------------------------------------------------------------ шикимори: r140

    /** 📅 Календарь выхода серий с Шикимори. */
    private static void sendShikiCalendar(int account) {
        KamiGramShikimori.calendarAsync(20, (res, err) -> {
            if (err != null || res == null || res.isEmpty()) {
                sayError(account, err);
                return;
            }
            final StringBuilder sb = new StringBuilder("📅 Календарь выхода серий\n");
            final int show = Math.min(res.size(), 12);
            for (int i = 0; i < show; i++) {
                final KamiGramShikimori.CalEntry e = res.get(i);
                sb.append("\n").append(i + 1).append(". ").append(e.anime.title());
                if (e.nextEpisode > 0) {
                    sb.append(" — ").append(e.nextEpisode).append(" серия");
                }
                final String when = KamiGramShikimori.prettyDate(e.nextEpisodeAt);
                if (!when.isEmpty()) {
                    sb.append(" · ").append(when);
                }
                if (e.nextEpisodeAt != null && !e.nextEpisodeAt.isEmpty()) {
                    final long left = KamiGramShikimori.millisOf(e.nextEpisodeAt)
                        - System.currentTimeMillis();
                    if (left > 0) {
                        sb.append(" (").append(countdown(left)).append(")");
                    } else {
                        sb.append(" (уже вышла ✅)");
                    }
                }
            }
            final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
            final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
            for (int i = 0; i < show; i++) {
                final KamiGramShikimori.CalEntry e = res.get(i);
                kb.add(row(KamiGramAnimeStore.Btn.cb(cut(e.anime.title(), 34),
                    "s" + e.anime.id)));
            }
            kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
            m.inline = kb;
            say(account, m);
        });
    }

    /** Страница тайтла с Шикимори: постер + инфо + кнопки. */
    private static void sendShikiTitle(int account, int shikiId) {
        KamiGramShikimori.detailsAsync(shikiId, (d, err) -> {
            if (err != null || d == null || d.card == null || d.card.id == 0) {
                sayError(account, err);
                return;
            }
            sayRich(account, shikiTitleMsg(account, d), d.card.image);
        });
    }

    private static KamiGramAnimeStore.Msg shikiTitleMsg(int account,
                                                       KamiGramShikimori.Details d) {
        final KamiGramShikimori.Card c = d.card;
        final StringBuilder head = new StringBuilder(c.title());
        if (!c.name.isEmpty() && !c.name.equals(c.russian)) {
            head.append("\n").append(cut(c.name, 80));
        }
        head.append("\n\n");
        final StringBuilder quote = new StringBuilder();
        if (c.score > 0) {
            quote.append("⭐ ").append(fmtRating(c.score));
        }
        final int year = c.year();
        if (year > 0) {
            if (quote.length() > 0) {
                quote.append(" · ");
            }
            quote.append(year);
        }
        final String kind = KamiGramShikimori.kindLabel(c.kind);
        if (!kind.isEmpty()) {
            if (quote.length() > 0) {
                quote.append(" · ");
            }
            quote.append(kind);
        }
        final String status = KamiGramShikimori.statusLabel(c.status);
        if (!status.isEmpty()) {
            quote.append("\n").append("ongoing".equals(c.status) ? "📼 " : "✅ ")
                .append(status);
            if ("ongoing".equals(c.status) && c.episodesAired > 0) {
                quote.append(" · вышла ").append(c.episodesAired).append(" серия");
            }
        }
        if (c.episodes > 0) {
            quote.append("\n📺 Серий: ").append(c.episodes);
        } else if (c.episodesAired > 0) {
            quote.append("\n📺 Вышло серий: ").append(c.episodesAired);
        }
        if (d.genres != null && d.genres.length > 0) {
            quote.append("\n🎭 ").append(cut(joinNames(d.genres, 6), 120));
        }
        if (d.studios != null && d.studios.length > 0) {
            quote.append("\n🎬 ").append(cut(joinNames(d.studios, 3), 80));
        }
        if (d.duration > 0) {
            quote.append("\n⏱ ~").append(d.duration).append(" мин/серия");
        }
        final StringBuilder tail = new StringBuilder();
        if (!d.description.isEmpty()) {
            tail.append("\n\n").append(cut(d.description, 450));
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            head.toString() + quote.toString() + tail.toString());
        m.quotes.add(new KamiGramAnimeStore.Quote(head.length(), quote.length()));
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("▶ Смотреть", "sw" + c.id)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("📸 Скриншоты", "ss" + c.id),
            KamiGramAnimeStore.Btn.cb("🔗 Связанное", "sr" + c.id)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static String joinNames(String[] names, int max) {
        if (names == null || names.length == 0) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.length && i < max; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(names[i]);
        }
        return sb.toString();
    }

    /**
     * ▶ Смотреть со страницы Шикимори: ищем тот же тайтл в AniLibria
     * (как веб-версия: сначала русское название, потом английское).
     */
    private static void sendShikiWatch(int account, ChatActivity parent, int shikiId) {
        toast(parent, "⏳ Ищу озвучку…");
        KamiGramShikimori.detailsAsync(shikiId, (d, err) -> {
            if (err != null || d == null || d.card == null) {
                toast(parent, err != null ? err : "не получилось загрузить");
                return;
            }
            new Thread(() -> {
                int found = resolveYani(d.card.id, d);
                if (found <= 0) {
                    found = resolveAnilibria(d);
                }
                final int aid = found;
                AndroidUtilities.runOnUIThread(() -> {
                    if (aid > 0) {
                        sendAnime(account, aid, 1, 0);
                        return;
                    }
                    final KamiGramAnimeStore.Msg m = newBotMsg(account,
                        "😔 Видео для «" + cut(d.card.title(), 60)
                            + "» пока нет с озвучкой.\n\nОписание и скриншоты — выше, "
                            + "а серия появится, когда выйдет озвучка.");
                    final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                    kb.add(row(KamiGramAnimeStore.Btn.cb("📸 Скриншоты", "ss" + d.card.id),
                        KamiGramAnimeStore.Btn.cb("🔗 Связанное", "sr" + d.card.id)));
                    kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                    m.inline = kb;
                    say(account, m);
                });
            }, "shiki-resolve").start();
        });
    }

    /** Связка Шикимори→AniLibria по названию. Вызывать с фона. */
    private static int resolveAnilibria(KamiGramShikimori.Details d) {
        if (d == null || d.card == null || d.card.id == 0) {
            return 0;
        }
        final Integer known = shikiToAnilib.get(d.card.id);
        if (known != null && known > 0) {
            return known;
        }
        final String[] queries = {d.card.russian, d.card.name};
        for (String q : queries) {
            if (q == null || q.trim().isEmpty()) {
                continue;
            }
            final String query = q.trim();
            try {
                final KamiGramAnimeApi.Page page = KamiGramAnimeApi.catalog(
                    KamiGramAnimeApi.f("search", query), 1, 6);
                if (page == null || page.items.isEmpty()) {
                    continue;
                }
                KamiGramAnimeApi.Release best = page.items.get(0);
                int bestScore = 0;
                for (KamiGramAnimeApi.Release r : page.items) {
                    cacheRelease(r);
                    final int score = Math.max(matchScore(r.title, query),
                        matchScore(r.titleAlt, query));
                    if (score > bestScore) {
                        bestScore = score;
                        best = r;
                    }
                }
                if (shikiToAnilib.size() > 200) {
                    shikiToAnilib.clear();
                }
                shikiToAnilib.put(d.card.id, best.id);
                return best.id;
            } catch (Throwable ignore) {
            }
        }
        return 0;
    }

    private static int matchScore(String title, String query) {
        if (title == null || title.isEmpty() || query == null || query.isEmpty()) {
            return 0;
        }
        final String t = title.toLowerCase();
        final String q = query.toLowerCase();
        if (t.equals(q)) {
            return 3;
        }
        if (t.startsWith(q) || t.contains(" " + q) || t.contains(q + " ")) {
            return 2;
        }
        if (t.contains(q) || q.contains(t)) {
            return 1;
        }
        return 0;
    }

    /** 📸 Скриншоты с Шикимори — обычными фото одно за другим. */
    private static void sendShots(int account, int shikiId, int backAnilib) {
        KamiGramShikimori.screenshotsAsync(shikiId, (res, err) -> {
            if (err == null && res != null && !res.isEmpty()) {
                final List<KamiGramShikimori.Shot> shots =
                    res.size() > 4 ? res.subList(0, 4) : res;
                sendShotNext(account, shots, 0, new int[1], shikiId, backAnilib);
                return;
            }
            new Thread(() -> {
                List<String> extra = null;
                try {
                    extra = Shots.fetch(shikiId, 0);
                } catch (Throwable ignore) {
                }
                final List<KamiGramShikimori.Shot> fb = new ArrayList<>();
                if (extra != null) {
                    for (String u : extra) {
                        if (u == null || u.isEmpty() || fb.size() >= 4) break;
                        final KamiGramShikimori.Shot s = new KamiGramShikimori.Shot();
                        s.original = u;
                        s.preview = u;
                        fb.add(s);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (fb.isEmpty()) {
                        sayShotEmpty(account, shikiId, backAnilib);
                    } else {
                        sendShotNext(account, fb, 0, new int[1], shikiId, backAnilib);
                    }
                });
            }, "anime-shots").start();
        });
    }

    private static void sendShotNext(int account, List<KamiGramShikimori.Shot> shots,
                                     int idx, int[] done, int shikiId, int backAnilib) {
        if (idx >= shots.size()) {
            if (done[0] == 0) {
                sayShotEmpty(account, shikiId, backAnilib);
            }
            return;
        }
        final KamiGramShikimori.Shot shot = shots.get(idx);
        final String url = shot.preview.isEmpty() ? shot.original : shot.preview;
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            idx == 0 ? "📸 Скриншоты" : "");
        if (idx == 0 || idx == shots.size() - 1) {
            final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
            kb.add(row(KamiGramAnimeStore.Btn.cb("◀ Назад",
                    backAnilib > 0 ? "a" + backAnilib : "s" + shikiId),
                KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
            m.inline = kb;
        }
        if (url.isEmpty()) {
            sendShotNext(account, shots, idx + 1, done, shikiId, backAnilib);
            return;
        }
        KamiGramAnimePhoto.prepare(account, url, (sizes, err) -> {
            if (sizes != null && !sizes.isEmpty()) {
                m.photo = sizes;
                m.photoUrl = url;
                done[0]++;
                say(account, m);
            }
            sendShotNext(account, shots, idx + 1, done, shikiId, backAnilib);
        });
    }

    private static void sayShotEmpty(int account, int shikiId, int backAnilib) {
        final KamiGramAnimeStore.Msg m = newBotMsg(account, "📸 Скриншотов пока нет.");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ Назад",
                backAnilib > 0 ? "a" + backAnilib : "s" + shikiId),
            KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        say(account, m);
    }

    /** 🔗 Связанное с Шикимори: сиквелы, предыстории, манга. */
    private static void sendRelated(int account, int shikiId, int backAnilib) {
        KamiGramShikimori.relatedAsync(shikiId, (res, err) -> {
            if (err != null || res == null || res.isEmpty()) {
                final KamiGramAnimeStore.Msg m = newBotMsg(account,
                    "🔗 Связанного пока нет.");
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                kb.add(row(KamiGramAnimeStore.Btn.cb("◀ Назад",
                        backAnilib > 0 ? "a" + backAnilib : "s" + shikiId),
                    KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                m.inline = kb;
                say(account, m);
                return;
            }
            sendRelatedList(account, shikiId, backAnilib, res);
        });
    }

    private static void sendRelatedList(int account, int shikiId, int backAnilib,
                                        List<KamiGramShikimori.RelEntry> res) {
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final StringBuilder manga = new StringBuilder();
        int n = 0;
        for (KamiGramShikimori.RelEntry e : res) {
            if (e == null) {
                continue;
            }
            if (e.anime == null) {
                if (!e.mangaName.isEmpty()) {
                    manga.append("\n📖 ").append(cut(e.mangaName, 40));
                    if (!e.relationRu.isEmpty()) {
                        manga.append(" — ").append(cut(e.relationRu, 24));
                    }
                }
                continue;
            }
            n++;
            String label = cut(e.anime.title(), 32);
            if (!e.relationRu.isEmpty()) {
                label = cut(e.anime.title(), 22) + " · " + cut(e.relationRu, 10);
            }
            kb.add(row(KamiGramAnimeStore.Btn.cb(label, "s" + e.anime.id)));
        }
        if (n == 0 && manga.length() == 0) {
            final KamiGramAnimeStore.Msg empty = newBotMsg(account,
                "🔗 Связанного пока нет.");
            final ArrayList<List<KamiGramAnimeStore.Btn>> kbEmpty = new ArrayList<>();
            kbEmpty.add(row(KamiGramAnimeStore.Btn.cb("◀ Назад",
                    backAnilib > 0 ? "a" + backAnilib : "s" + shikiId),
                KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
            empty.inline = kbEmpty;
            say(account, empty);
            return;
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ Назад",
                backAnilib > 0 ? "a" + backAnilib : "s" + shikiId),
            KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        final StringBuilder sb = new StringBuilder("🔗 Связанное");
        if (manga.length() > 0) {
            sb.append("\n").append(manga);
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        m.inline = kb;
        say(account, m);
    }

    // ------------------------------------------------------------ страница аниме

    private static String joinGenres(String[] genres) {
        if (genres == null || genres.length == 0) {
            return "—";
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < genres.length && i < 6; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(genres[i]);
        }
        return sb.toString();
    }

    private static void sendAnime(int account, int releaseId, int epPage, int tapMsgId) {
        if (isYani(releaseId)) {
            sendYaniAnime(account, releaseId, epPage, tapMsgId);
            return;
        }
        final KamiGramAnimeApi.Detail cached = detailCache.get(releaseId);
        if (cached != null) {
            showDetail(account, tapMsgId, animeMsg(account, cached, epPage),
                cached.release.posterUrl());
            return;
        }
        KamiGramAnimeApi.detailAsync(releaseId, (res, err) -> {
            if (err != null || res == null || res.release == null) {
                sayError(account, err);
                return;
            }
            cacheDetail(res);
            showDetail(account, tapMsgId, animeMsg(account, res, epPage),
                res.release.posterUrl());
        });
    }

    private static KamiGramAnimeStore.Msg animeMsg(int account, KamiGramAnimeApi.Detail d, int epPage) {
        final KamiGramAnimeApi.Release r = d.release;
        final StringBuilder head = new StringBuilder(r.title);
        if (!r.titleAlt.isEmpty()) {
            head.append("\n").append(cut(r.titleAlt, 80));
        }
        head.append("\n\n");
        final StringBuilder quote = new StringBuilder();
        quote.append("⭐ ").append(fmtRating(r.rating));
        if (r.year > 0) {
            quote.append(" · ").append(r.year);
        }
        if (!r.age.isEmpty()) {
            quote.append(" · ").append(r.age);
        }
        if (!r.type.isEmpty()) {
            quote.append(" · ").append(r.type);
        }
        if (r.ongoing) {
            quote.append("\n📼 Онгоинг");
            if (!r.publishDay.isEmpty()) {
                quote.append(" · ").append(r.publishDay);
            }
        } else if (!r.season.isEmpty() || r.year > 0) {
            quote.append("\n✅ Вышел");
            if (!r.season.isEmpty()) {
                quote.append(" · ").append(r.season);
            }
        }
        final String genreLine = joinGenres(r.genres);
        if (!genreLine.isEmpty() && !"—".equals(genreLine)) {
            quote.append("\n🎭 ").append(cut(genreLine, 120));
        }
        final int eps = d.episodes.isEmpty() ? r.episodesTotal : d.episodes.size();
        if (eps > 0) {
            quote.append("\n📺 Серий: ").append(eps);
            if (r.episodesTotal > eps) {
                quote.append(" из ").append(r.episodesTotal);
            }
        }
        final StringBuilder tail = new StringBuilder();
        final String dub = d.dubbers.isEmpty() ? "AniLibria" : d.dubbers;
        tail.append("\n\n🎙 Озвучка: ").append(cut(dub, 100));
        String qualities = "";
        for (KamiGramAnimeApi.Episode e : d.episodes) {
            final String q = e.qualityLabel();
            if (q.length() > qualities.length()) {
                qualities = q;
            }
        }
        if (qualities.isEmpty() && !d.episodes.isEmpty()) {
            qualities = "480p, 720p, 1080p";
        }
        if (!qualities.isEmpty()) {
            tail.append("\n📼 Качество: ").append(qualities);
        }
        if (r.watching > 0) {
            tail.append("\n👀 Смотрят: ").append(r.watching);
        }
        if (!r.description.isEmpty()) {
            tail.append("\n\n").append(cut(r.description.replace("\r", ""), 500));
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            head.toString() + quote.toString() + tail.toString());
        m.quotes.add(new KamiGramAnimeStore.Quote(head.length(), quote.length()));
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final boolean inFav = KamiGramAnimeStore.inList(account, "fav", r.id);
        kb.add(row(KamiGramAnimeStore.Btn.cb((inFav ? "✅ " : "❤️ ") + "В избранное", "f" + r.id)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🎧 Сменить озвучку", "dub" + r.id)));
        // ряд качества — смотрит продолжаемую серию
        final KamiGramAnimeStore.Entry cont = KamiGramAnimeStore.continueEntry(account, r.id);
        final int curEp = cont != null && cont.episode > 0 ? cont.episode : 1;
        if (!d.episodes.isEmpty()) {
            kb.add(row(KamiGramAnimeStore.Btn.cb("📺 480", "q" + r.id + ":" + curEp + ":480"),
                KamiGramAnimeStore.Btn.cb("📺 720", "q" + r.id + ":" + curEp + ":720"),
                KamiGramAnimeStore.Btn.cb("📺 1080", "q" + r.id + ":" + curEp + ":1080")));
            // сетка серий
            final int totalPages = Math.max(1,
                (d.episodes.size() + EP_PER_PAGE - 1) / EP_PER_PAGE);
            final int pg = Math.min(Math.max(1, epPage), totalPages);
            ArrayList<KamiGramAnimeStore.Btn> erow = null;
            for (int i = (pg - 1) * EP_PER_PAGE;
                 i < Math.min(d.episodes.size(), pg * EP_PER_PAGE); i++) {
                if (erow == null) {
                    erow = new ArrayList<>();
                }
                final int ord = d.episodes.get(i).ordinal;
                final boolean sel = cont != null && cont.episode == ord;
                erow.add(KamiGramAnimeStore.Btn.cb((sel ? "▶" : "") + ord,
                    "e" + r.id + ":" + ord));
                if (erow.size() == 3) {
                    kb.add(erow);
                    erow = null;
                }
            }
            if (erow != null) {
                kb.add(erow);
            }
            if (totalPages > 1) {
                final ArrayList<KamiGramAnimeStore.Btn> nav = new ArrayList<>();
                if (pg > 1) {
                    nav.add(KamiGramAnimeStore.Btn.cb("◀", "a" + r.id + ":" + (pg - 1)));
                }
                nav.add(KamiGramAnimeStore.Btn.cb(pg + "/" + totalPages, "a" + r.id + ":" + pg));
                if (pg < totalPages) {
                    nav.add(KamiGramAnimeStore.Btn.cb("▶", "a" + r.id + ":" + (pg + 1)));
                }
                kb.add(nav);
            }
            kb.add(row(KamiGramAnimeStore.Btn.cb("🔢 Перейти к серии", "goto" + r.id)));
        }
        if (r.shikimoriId > 0) {
            kb.add(row(KamiGramAnimeStore.Btn.cb("📸 Скриншоты",
                    "ss" + r.shikimoriId + ":a" + r.id),
                KamiGramAnimeStore.Btn.cb("🔗 Связанное",
                    "sr" + r.shikimoriId + ":a" + r.id)));
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    // ------------------------------------------------------------ серии и просмотр

    private static KamiGramAnimeApi.Episode findEpisode(KamiGramAnimeApi.Detail d, int ord) {
        if (d == null) {
            return null;
        }
        for (KamiGramAnimeApi.Episode e : d.episodes) {
            if (e.ordinal == ord) {
                return e;
            }
        }
        if (!d.episodes.isEmpty() && ord >= 1 && ord <= d.episodes.size()) {
            return d.episodes.get(ord - 1);
        }
        return null;
    }

    private static void sendEpisode(int account, ChatActivity parent, int releaseId, int ord,
                                      int tapMsgId, int epPage) {
        if (isYani(releaseId)) {
            sendYaniEpisode(account, parent, releaseId, ord, tapMsgId, epPage);
            return;
        }
        final KamiGramAnimeApi.Detail cached = detailCache.get(releaseId);
        if (cached != null) {
            sayEpisode(account, cached, ord, tapMsgId, epPage);
            return;
        }
        KamiGramAnimeApi.detailAsync(releaseId, (res, err) -> {
            if (err != null || res == null || res.release == null) {
                sayError(account, err);
                return;
            }
            cacheDetail(res);
            sayEpisode(account, res, ord, tapMsgId, epPage);
        });
    }

    private static void sayEpisode(int account, KamiGramAnimeApi.Detail d, int ord,
                                     int tapMsgId, int epPage) {
        final KamiGramAnimeApi.Episode e = findEpisode(d, ord);
        if (e == null) {
            say(account, animeMsg(account, d, 1));
            return;
        }
        final KamiGramAnimeApi.Release r = d.release;
        KamiGramAnimeStore.markContinue(account, r.id, r.title, e.ordinal,
            Math.max(d.episodes.size(), r.episodesTotal));
        final StringBuilder sb = new StringBuilder(r.title);
        sb.append("\n▶ ").append(e.ordinal).append(" серия");
        if (!e.name.isEmpty() && !e.name.equals(String.valueOf(e.ordinal))) {
            sb.append(" «").append(cut(e.name, 60)).append("»");
        }
        if (e.durationSec() > 0) {
            sb.append("\n\n⏱ ").append(Math.round(e.durationSec() / 60.0)).append(" мин");
        }
        final String q = e.qualityLabel();
        if (!q.isEmpty()) {
            sb.append("\n📼 ").append(q);
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        // r141: видео прикреплено сразу — ряд качества и сетка серий
        // переключают это же видео на месте, выбранная видна (▶/●)
        final String pref = KamiGramAnimeStore.quality(account);
        final String curUrl = e.bestHls(pref);
        final String effQ;
        if (!curUrl.isEmpty() && curUrl.equals(e.hls1080)) {
            effQ = "1080";
        } else if (!curUrl.isEmpty() && curUrl.equals(e.hls720)) {
            effQ = "720";
        } else if (!curUrl.isEmpty() && curUrl.equals(e.hls480)) {
            effQ = "480";
        } else {
            effQ = "";
        }
        final ArrayList<KamiGramAnimeStore.Btn> qrow = new ArrayList<>();
        if (!e.hls480.isEmpty()) {
            qrow.add(KamiGramAnimeStore.Btn.cb(("480".equals(effQ) ? "● " : "") + "480",
                "q" + r.id + ":" + e.ordinal + ":480"));
        }
        if (!e.hls720.isEmpty()) {
            qrow.add(KamiGramAnimeStore.Btn.cb(("720".equals(effQ) ? "● " : "") + "720",
                "q" + r.id + ":" + e.ordinal + ":720"));
        }
        if (!e.hls1080.isEmpty()) {
            qrow.add(KamiGramAnimeStore.Btn.cb(
                ("1080".equals(effQ) ? "● " : "") + "1080",
                "q" + r.id + ":" + e.ordinal + ":1080"));
        }
        if (!qrow.isEmpty()) {
            kb.add(qrow);
        }
        final int totalPages = Math.max(1,
            (d.episodes.size() + EP_PER_PAGE - 1) / EP_PER_PAGE);
        final int pg = epPage > 0 ? Math.min(epPage, totalPages)
            : epPageOf(d, e.ordinal);
        ArrayList<KamiGramAnimeStore.Btn> erow = null;
        for (int i = (pg - 1) * EP_PER_PAGE;
             i < Math.min(d.episodes.size(), pg * EP_PER_PAGE); i++) {
            if (erow == null) {
                erow = new ArrayList<>();
            }
            final int o = d.episodes.get(i).ordinal;
            erow.add(KamiGramAnimeStore.Btn.cb((o == e.ordinal ? "▶" : "") + o,
                "e" + r.id + ":" + o + ":" + pg));
            if (erow.size() == 3) {
                kb.add(erow);
                erow = null;
            }
        }
        if (erow != null) {
            kb.add(erow);
        }
        if (totalPages > 1) {
            final ArrayList<KamiGramAnimeStore.Btn> pager = new ArrayList<>();
            if (pg > 1) {
                pager.add(KamiGramAnimeStore.Btn.cb("◀",
                    "e" + r.id + ":" + e.ordinal + ":" + (pg - 1)));
            }
            pager.add(KamiGramAnimeStore.Btn.cb(pg + "/" + totalPages, "noop"));
            if (pg < totalPages) {
                pager.add(KamiGramAnimeStore.Btn.cb("▶",
                    "e" + r.id + ":" + e.ordinal + ":" + (pg + 1)));
            }
            kb.add(pager);
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("⬇ Скачать",
            "dl" + r.id + ":" + e.ordinal)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ К аниме",
            "a" + r.id + ":" + epPageOf(d, e.ordinal))));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        if (curUrl.isEmpty()) {
            m.text += "\n\n⏳ Видео этой серии ещё готовится — загляните позже.";
            sayRich(account, m, e.previewUrl());
            return;
        }
        final long docId = KamiGramAnimePlayer.docIdFor(r.id, e.ordinal);
        KamiGramAnimePlayer.register(docId, curUrl);
        KamiGramAnimePlayer.registerKind(docId, "hls");
        m.videoDoc = docId;
        m.videoOrd = e.ordinal;
        m.videoKind = "hls";
        m.videoW = 1280;
        m.videoH = 720;
        m.videoDur = (int) Math.round(e.durationSec());
        m.videoName = r.title + " — " + e.ordinal + " серия";
        m.videoUrl = curUrl;
        sayRichVideo(account, m, e.previewUrl(), r.posterUrl(), tapMsgId);
        warmSize(account, m.id, curUrl, "hls", "");
    }

    /** Серия — в родном видеоплеере Telegram. */
    private static void playHls(int account, ChatActivity parent, int releaseId, int ord,
                                String quality) {
        final KamiGramAnimeApi.Detail cached = detailCache.get(releaseId);
        if (cached != null) {
            playHlsReady(account, parent, cached, ord, quality);
            return;
        }
        toast(parent, "⏳ Загружаю серию…");
        KamiGramAnimeApi.detailAsync(releaseId, (res, err) -> {
            if (err != null || res == null) {
                toast(parent, err != null ? err : "не получилось загрузить");
                return;
            }
            cacheDetail(res);
            playHlsReady(account, parent, res, ord, quality);
        });
    }

    private static void playHlsReady(int account, ChatActivity parent,
                                     KamiGramAnimeApi.Detail d, int ord, String quality) {
        final KamiGramAnimeApi.Episode e = findEpisode(d, ord);
        if (e == null || !e.hasVideo()) {
            toast(parent, "У этой серии пока нет видео");
            return;
        }
        final String url = e.bestHls(quality);
        if (url.isEmpty()) {
            toast(parent, "Нет потока в этом качестве");
            return;
        }
        KamiGramAnimeStore.markContinue(account, d.release.id, d.release.title, e.ordinal,
            Math.max(d.episodes.size(), d.release.episodesTotal));
        KamiGramAnimePlayer.open(account, parent, d, e, url);
    }

    // ------------------------------------------------------------ большой каталог

    private interface YaniCb {
        void run(JSONObject full, String error);
    }

    /** Деталка большого каталога в фоне. */
    private static void fetchYaniDetail(int animeId, YaniCb cb) {
        new Thread(() -> {
            try {
                cb.run(Yani.anime(String.valueOf(animeId)), null);
            } catch (Throwable e) {
                cb.run(null, "не получилось загрузить");
            }
        }, "anime-yani").start();
    }

    /** Что мы знаем об аниме — по этому ищутся озвучки во всех источниках. */
    private static Lookup lookupOf(JSONObject full) {
        final Lookup l = new Lookup();
        if (full == null) {
            return l;
        }
        l.title = J.str(full, "title");
        final String orig = J.str(full, "original");
        l.original = orig.isEmpty() ? null : orig;
        l.year = J.intOf(full, "year");
        l.sourceId = J.intOf(full, "anime_id");
        final JSONObject remote = J.obj(full, "remote_ids");
        l.shikimoriId = J.intOf(remote, "shikimori_id");
        l.malId = J.intOf(remote, "myanimelist_id");
        l.kpId = J.intOf(remote, "kp_id");
        final String alias = J.str(remote, "anilibria_alias");
        l.extAlias = alias.isEmpty() ? null : alias;
        for (JSONObject g : J.list(full, "genres")) {
            final String gt = J.str(g, "title");
            if (!gt.isEmpty()) {
                l.genres.add(gt);
            }
        }
        return l;
    }

    private static double yaniRating(JSONObject o) {
        if (o == null) {
            return 0;
        }
        final JSONObject r = J.obj(o, "rating");
        double best = r.optDouble("average", 0);
        best = Math.max(best, r.optDouble("kp_rating", 0));
        best = Math.max(best, r.optDouble("myanimelist_rating", 0));
        best = Math.max(best, r.optDouble("shikimori_rating", 0));
        return best;
    }

    /** Сколько серий вышло (не может превышать общее число). */
    private static int yaniEpTotal(JSONObject full) {
        final JSONObject e = J.obj(full, "episodes");
        final int count = J.intOf(e, "count");
        final int aired = J.intOf(e, "aired");
        if (aired > 0 && count > 0) {
            return Math.min(aired, count);
        }
        if (aired > 0) {
            return aired;
        }
        return count;
    }

    private static String yaniDubKey(int account, int sid) {
        return account + ":" + sid;
    }

    private static int yaniDubIdx(int account, int sid, int size) {
        if (size <= 0) {
            return 0;
        }
        final Integer v = yaniDub.get(yaniDubKey(account, sid));
        if (v == null || v < 0 || v >= size) {
            return 0;
        }
        return v;
    }

    /** Серии выбранной озвучки (у них точно есть видео). */
    private static List<Integer> yaniEpList(JSONObject full, List<Track> tracks, int dubIdx) {
        final List<Integer> out = new ArrayList<>();
        if (tracks != null && dubIdx >= 0 && dubIdx < tracks.size()) {
            final Track tr = tracks.get(dubIdx);
            if (tr != null && tr.episodes != null && !tr.episodes.isEmpty()) {
                out.addAll(tr.episodes);
                return out;
            }
            int total = tr == null ? 0 : tr.total;
            if (total <= 0) {
                total = yaniEpTotal(full);
            }
            for (int i = 1; i <= total; i++) {
                out.add(i);
            }
            return out;
        }
        final int total = yaniEpTotal(full);
        for (int i = 1; i <= total; i++) {
            out.add(i);
        }
        return out;
    }

    private static void sendYaniAnime(int account, int sid, int epPage, int tapMsgId) {
        final JSONObject cached = yaniCache.get(sid);
        final List<Track> cachedTracks = yaniTracks.get(sid);
        if (cached != null && cachedTracks != null) {
            showDetail(account, tapMsgId, yaniAnimeMsg(account, cached, cachedTracks, sid, epPage),
                Fmt.posterUrl(cached));
            return;
        }
        new Thread(() -> {
            try {
                final JSONObject full = cached != null ? cached
                    : Yani.anime(String.valueOf(sid - YANI_SID));
                if (yaniCache.size() > 200) {
                    yaniCache.clear();
                }
                yaniCache.put(sid, full);
                List<Track> tracks = yaniTracks.get(sid);
                if (tracks == null) {
                    tracks = SourceEngine.tracks(lookupOf(full));
                    if (tracks == null) {
                        tracks = new ArrayList<>();
                    }
                    if (yaniTracks.size() > 200) {
                        yaniTracks.clear();
                    }
                    yaniTracks.put(sid, tracks);
                }
                showDetail(account, tapMsgId, yaniAnimeMsg(account, full, tracks, sid, epPage),
                    Fmt.posterUrl(full));
            } catch (Throwable e) {
                sayError(account, "не получилось загрузить");
            }
        }, "anime-yani").start();
    }

    private static KamiGramAnimeStore.Msg yaniAnimeMsg(int account, JSONObject full,
                                                      List<Track> tracks, int sid, int epPage) {
        final StringBuilder head = new StringBuilder(J.str(full, "title"));
        final String orig = J.str(full, "original");
        if (!orig.isEmpty()) {
            head.append("\n").append(cut(orig, 80));
        }
        head.append("\n\n");
        final StringBuilder quote = new StringBuilder();
        final double rating = yaniRating(full);
        if (rating > 0) {
            quote.append("⭐ ").append(fmtRating(rating));
        }
        final int year = J.intOf(full, "year");
        if (year > 0) {
            if (quote.length() > 0) {
                quote.append(" · ");
            }
            quote.append(year);
        }
        final String age = J.str(J.obj(full, "min_age"), "title");
        if (!age.isEmpty()) {
            if (quote.length() > 0) {
                quote.append(" · ");
            }
            quote.append(age);
        }
        final JSONObject type = J.obj(full, "type");
        String typeName = J.str(type, "name");
        if (typeName.isEmpty()) {
            typeName = J.str(type, "shortname");
        }
        if (!typeName.isEmpty()) {
            if (quote.length() > 0) {
                quote.append(" · ");
            }
            quote.append(typeName);
        }
        final JSONObject status = J.obj(full, "anime_status");
        final String statusAlias = J.str(status, "alias");
        final String statusTitle = J.str(status, "title");
        final int season = J.intOf(full, "season");
        String seasonName = "";
        if (season >= 1 && season < Fmt.SEASONS.length) {
            seasonName = Fmt.SEASONS[season];
        }
        if ("ongoing".equals(statusAlias)) {
            quote.append("\n📼 Онгоинг");
        } else if (!statusTitle.isEmpty() || !seasonName.isEmpty() || year > 0) {
            quote.append("\n✅ ").append(statusTitle.isEmpty() ? "Вышел" : statusTitle);
            if (!seasonName.isEmpty()) {
                quote.append(" · ").append(seasonName);
            }
        }
        final StringBuilder genres = new StringBuilder();
        for (JSONObject g : J.list(full, "genres")) {
            final String gt = J.str(g, "title");
            if (gt.isEmpty()) {
                continue;
            }
            if (genres.length() > 0) {
                genres.append(", ");
            }
            genres.append(gt);
        }
        if (genres.length() > 0) {
            quote.append("\n🎭 ").append(cut(genres.toString(), 120));
        }
        final int dubIdx = yaniDubIdx(account, sid, tracks == null ? 0 : tracks.size());
        final List<Integer> allEps = yaniEpList(full, tracks, dubIdx);
        final int have = allEps.size();
        final int totalCount = J.intOf(J.obj(full, "episodes"), "count");
        final int show = have > 0 ? have : totalCount;
        if (show > 0) {
            quote.append("\n📺 Серий: ").append(show);
            if (totalCount > show) {
                quote.append(" из ").append(totalCount);
            }
        }
        final StringBuilder tail = new StringBuilder();
        if (tracks != null && !tracks.isEmpty()) {
            final Track cur = tracks.get(dubIdx);
            final String voice = cur == null || cur.voice.isEmpty() ? "Без названия" : cur.voice;
            tail.append("\n\n🎙 Озвучка: ").append(cut(voice, 60));
            if (tracks.size() > 1) {
                tail.append(" · всего: ").append(tracks.size());
            }
        } else {
            tail.append("\n\n🎙 Озвучка: скоро");
        }
        final int views = J.intOf(full, "views");
        if (views > 0) {
            tail.append("\n👀 Смотрят: ").append(Fmt.formatViews(views));
        }
        final String desc = Fmt.cleanDescription(J.str(full, "description"));
        if (!desc.isEmpty()) {
            tail.append("\n\n").append(cut(desc, 500));
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            head.toString() + quote.toString() + tail.toString());
        m.quotes.add(new KamiGramAnimeStore.Quote(head.length(), quote.length()));
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final boolean inFav = KamiGramAnimeStore.inList(account, "fav", sid);
        kb.add(row(KamiGramAnimeStore.Btn.cb((inFav ? "✅ " : "❤️ ") + "В избранное", "f" + sid)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🎧 Сменить озвучку", "dub" + sid)));
        final KamiGramAnimeStore.Entry cont = KamiGramAnimeStore.continueEntry(account, sid);
        if (!allEps.isEmpty()) {
            final int totalPages = Math.max(1,
                (allEps.size() + EP_PER_PAGE - 1) / EP_PER_PAGE);
            final int pg = Math.min(Math.max(1, epPage), totalPages);
            ArrayList<KamiGramAnimeStore.Btn> erow = null;
            for (int i = (pg - 1) * EP_PER_PAGE;
                 i < Math.min(allEps.size(), pg * EP_PER_PAGE); i++) {
                if (erow == null) {
                    erow = new ArrayList<>();
                }
                final int ord = allEps.get(i);
                final boolean sel = cont != null && cont.episode == ord;
                erow.add(KamiGramAnimeStore.Btn.cb((sel ? "▶" : "") + ord,
                    "e" + sid + ":" + ord));
                if (erow.size() == 3) {
                    kb.add(erow);
                    erow = null;
                }
            }
            if (erow != null) {
                kb.add(erow);
            }
            if (totalPages > 1) {
                final ArrayList<KamiGramAnimeStore.Btn> nav = new ArrayList<>();
                if (pg > 1) {
                    nav.add(KamiGramAnimeStore.Btn.cb("◀", "a" + sid + ":" + (pg - 1)));
                }
                nav.add(KamiGramAnimeStore.Btn.cb(pg + "/" + totalPages, "a" + sid + ":" + pg));
                if (pg < totalPages) {
                    nav.add(KamiGramAnimeStore.Btn.cb("▶", "a" + sid + ":" + (pg + 1)));
                }
                kb.add(nav);
            }
            kb.add(row(KamiGramAnimeStore.Btn.cb("🔢 Перейти к серии", "goto" + sid)));
        }
        final int shiki = J.intOf(J.obj(full, "remote_ids"), "shikimori_id");
        if (shiki > 0) {
            kb.add(row(KamiGramAnimeStore.Btn.cb("📸 Скриншоты",
                    "ss" + shiki + ":a" + sid),
                KamiGramAnimeStore.Btn.cb("🔗 Связанное",
                    "sr" + shiki + ":a" + sid)));
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static void sendYaniEpisode(int account, ChatActivity parent, int sid, int ord,
                                        int tapMsgId, int epPage) {
        // потоки резолвятся только в фоне: сеть на потоке кнопки запрещена
        toast(parent, "⏳ Загружаю серию…");
        new Thread(() -> {
            try {
                JSONObject f = yaniCache.get(sid);
                if (f == null) {
                    f = Yani.anime(String.valueOf(sid - YANI_SID));
                    if (yaniCache.size() > 200) {
                        yaniCache.clear();
                    }
                    yaniCache.put(sid, f);
                }
                List<Track> tr = yaniTracks.get(sid);
                if (tr == null) {
                    tr = SourceEngine.tracks(lookupOf(f));
                    if (tr == null) {
                        tr = new ArrayList<>();
                    }
                    if (yaniTracks.size() > 200) {
                        yaniTracks.clear();
                    }
                    yaniTracks.put(sid, tr);
                }
                if (tr.isEmpty()) {
                    sayYaniNoTracks(account, sid);
                    return;
                }
                yaniEpisodeReady(account, f, tr, sid, ord, tapMsgId, epPage);
            } catch (Throwable e) {
                sayError(account, "не получилось загрузить");
            }
        }, "anime-yani").start();
    }

    private static void sayYaniNoTracks(int account, int sid) {
        final JSONObject full = yaniCache.get(sid);
        final String title = full == null ? "" : J.str(full, "title");
        final KamiGramAnimeStore.Msg m = newBotMsg(account,
            "😔 К «" + cut(title.isEmpty() ? "этому аниме" : title, 50)
                + "» пока нет серий с озвучкой.\n\nЗагляните позже — каталог пополняется.");
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ К аниме", "a" + sid)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        say(account, m);
    }

    /** Поток под выбор: точное качество, иначе ближайшее (как в приложении). */
    private static StreamSource pickStream(List<StreamSource> streams, String pref) {
        StreamSource best = streams.get(0);
        int want = 0;
        try {
            want = Integer.parseInt(pref);
        } catch (Throwable ignore) {
        }
        for (StreamSource s : streams) {
            if (s == null) {
                continue;
            }
            if (s.quality == want) {
                return s;
            }
            if (Math.abs(s.quality - want) < Math.abs(best.quality - want)) {
                best = s;
            }
        }
        return best;
    }

    private static int yaniDuration(JSONObject full, int ord) {
        try {
            for (JSONObject v : J.list(full, "videos")) {
                if (Fmt.numberIn(J.str(v, "number"), -1) == ord) {
                    return (int) Math.round(v.optDouble("duration", 0));
                }
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    /** Серия большого каталога: видео прикреплено сразу. Вызывать с фона. */
    private static void yaniEpisodeReady(int account, JSONObject full, List<Track> tracks,
                                         int sid, int ord, int tapMsgId, int epPage) {
        final int dubIdx = yaniDubIdx(account, sid, tracks.size());
        final Track t = tracks.get(dubIdx);
        final List<Integer> eps = yaniEpList(full, tracks, dubIdx);
        int effOrd = ord;
        if (!eps.contains(effOrd)) {
            effOrd = eps.isEmpty() ? ord : eps.get(0);
        }
        List<StreamSource> streams = null;
        try {
            streams = SourceEngine.streams(t.id, effOrd);
        } catch (Throwable ignore) {
        }
        if (streams == null || streams.isEmpty()) {
            try {
                streams = SourceEngine.streams(t.id, effOrd, true);
            } catch (Throwable ignore) {
            }
        }
        if (streams == null || streams.isEmpty()) {
            sayError(account, "не получилось загрузить поток");
            return;
        }
        final String pref = KamiGramAnimeStore.quality(account);
        final StreamSource best = pickStream(streams, pref);
        final String title = J.str(full, "title");
        KamiGramAnimeStore.markContinue(account, sid, title, effOrd,
            Math.max(eps.size(), yaniEpTotal(full)));
        final StringBuilder sb = new StringBuilder(title);
        sb.append("\n▶ ").append(effOrd).append(" серия");
        sb.append(" · 🎙 ").append(cut(t.voice.isEmpty() ? "Без названия" : t.voice, 40));
        final int dur = yaniDuration(full, effOrd);
        if (dur > 0) {
            sb.append("\n\n⏱ ").append(Math.round(dur / 60.0)).append(" мин");
        }
        final StringBuilder qline = new StringBuilder();
        for (StreamSource s : streams) {
            if (s == null || s.quality <= 0) {
                continue;
            }
            if (qline.length() > 0) {
                qline.append(" ");
            }
            qline.append(s.quality).append("p");
        }
        if (qline.length() > 0) {
            sb.append("\n📼 ").append(qline);
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        final ArrayList<KamiGramAnimeStore.Btn> qrow = new ArrayList<>();
        for (StreamSource s : streams) {
            if (s == null) {
                continue;
            }
            final String label = s.quality > 0 ? String.valueOf(s.quality)
                : (s.label.isEmpty() ? "HD" : cut(s.label, 8));
            final String q = s.quality > 0 ? String.valueOf(s.quality) : "max";
            qrow.add(KamiGramAnimeStore.Btn.cb(
                (s == best ? "● " : "") + label, "q" + sid + ":" + effOrd + ":" + q));
            if (qrow.size() == 4) {
                kb.add(new ArrayList<>(qrow));
                qrow.clear();
            }
        }
        if (!qrow.isEmpty()) {
            kb.add(new ArrayList<>(qrow));
        }
        int pos = eps.indexOf(effOrd);
        if (pos < 0) {
            pos = 0;
        }
        final int totalPages = Math.max(1,
            (eps.size() + EP_PER_PAGE - 1) / EP_PER_PAGE);
        final int pg = epPage > 0 ? Math.min(epPage, totalPages) : pos / EP_PER_PAGE + 1;
        ArrayList<KamiGramAnimeStore.Btn> erow = null;
        for (int i = (pg - 1) * EP_PER_PAGE;
             i < Math.min(eps.size(), pg * EP_PER_PAGE); i++) {
            if (erow == null) {
                erow = new ArrayList<>();
            }
            final int o = eps.get(i);
            erow.add(KamiGramAnimeStore.Btn.cb((o == effOrd ? "▶" : "") + o,
                "e" + sid + ":" + o + ":" + pg));
            if (erow.size() == 3) {
                kb.add(erow);
                erow = null;
            }
        }
        if (erow != null) {
            kb.add(erow);
        }
        if (totalPages > 1) {
            final ArrayList<KamiGramAnimeStore.Btn> pager = new ArrayList<>();
            if (pg > 1) {
                pager.add(KamiGramAnimeStore.Btn.cb("◀",
                    "e" + sid + ":" + effOrd + ":" + (pg - 1)));
            }
            pager.add(KamiGramAnimeStore.Btn.cb(pg + "/" + totalPages, "noop"));
            if (pg < totalPages) {
                pager.add(KamiGramAnimeStore.Btn.cb("▶",
                    "e" + sid + ":" + effOrd + ":" + (pg + 1)));
            }
            kb.add(pager);
        }
        final String voice = t.voice.isEmpty() ? "Без названия" : t.voice;
        kb.add(row(KamiGramAnimeStore.Btn.cb("🎙 " + cut(voice, 24) + " · сменить",
            "dub" + sid)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("⬇ Скачать", "dl" + sid + ":" + effOrd)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ К аниме", "a" + sid + ":" + pg)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        final long docId = KamiGramAnimePlayer.docIdFor(sid, effOrd);
        KamiGramAnimePlayer.register(docId, best.url, best.referer);
        KamiGramAnimePlayer.registerKind(docId, best.kind);
        m.videoDoc = docId;
        m.videoOrd = effOrd;
        m.videoKind = best.kind == null ? "" : best.kind;
        m.videoReferer = best.referer == null ? "" : best.referer;
        m.videoW = 1280;
        m.videoH = 720;
        m.videoDur = dur;
        m.videoName = title + " — " + effOrd + " серия";
        m.videoUrl = best.url;
        sayRichVideo(account, m, "", Fmt.posterUrl(full), tapMsgId);
        warmSize(account, m.id, best.url, best.kind, best.referer);
    }

    private static void sendDubPicker(int account, int sid, int tapMsgId) {
        if (!isYani(sid)) {
            final KamiGramAnimeApi.Detail d = detailCache.get(sid);
            final String title = d != null && d.release != null ? d.release.title : "Аниме";
            final KamiGramAnimeStore.Msg m = newBotMsg(account,
                "🎙 Озвучка — " + cut(title, 60) + "\n\n● AniLibria");
            final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
            kb.add(row(KamiGramAnimeStore.Btn.cb("◀ К аниме", "a" + sid)));
            kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
            m.inline = kb;
            showText(account, tapMsgId, m);
            return;
        }
        final List<Track> tracks = yaniTracks.get(sid);
        if (tracks != null) {
            showText(account, tapMsgId, yaniDubMsg(account, sid, tracks));
            return;
        }
        new Thread(() -> {
            try {
                JSONObject full = yaniCache.get(sid);
                if (full == null) {
                    full = Yani.anime(String.valueOf(sid - YANI_SID));
                    if (yaniCache.size() > 200) {
                        yaniCache.clear();
                    }
                    yaniCache.put(sid, full);
                }
                List<Track> tr = SourceEngine.tracks(lookupOf(full));
                if (tr == null) {
                    tr = new ArrayList<>();
                }
                if (yaniTracks.size() > 200) {
                    yaniTracks.clear();
                }
                yaniTracks.put(sid, tr);
                showText(account, tapMsgId, yaniDubMsg(account, sid, tr));
            } catch (Throwable e) {
                sayError(account, "не получилось загрузить");
            }
        }, "anime-yani").start();
    }

    private static KamiGramAnimeStore.Msg yaniDubMsg(int account, int sid, List<Track> tracks) {
        final JSONObject full = yaniCache.get(sid);
        final String title = full == null ? "" : J.str(full, "title");
        final KamiGramAnimeStore.Msg m;
        if (tracks == null || tracks.isEmpty()) {
            m = newBotMsg(account, "🎙 К «" + cut(title, 50) + "» озвучек пока нет.");
        } else {
            m = newBotMsg(account,
                "🎙 Озвучка — " + cut(title, 50) + "\n\nВыберите озвучку:");
        }
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        if (tracks != null) {
            final int cur = yaniDubIdx(account, sid, tracks.size());
            final int show = Math.min(tracks.size(), 12);
            for (int i = 0; i < show; i++) {
                final Track tr = tracks.get(i);
                if (tr == null) {
                    continue;
                }
                final String voice = tr.voice.isEmpty() ? "Без названия" : tr.voice;
                final int eps = tr.episodes != null ? tr.episodes.size() : tr.total;
                kb.add(row(KamiGramAnimeStore.Btn.cb(
                    (i == cur ? "● " : "") + cut(voice, 26) + " · " + eps + " эп.",
                    "dub" + sid + ":" + i)));
            }
        }
        kb.add(row(KamiGramAnimeStore.Btn.cb("◀ К аниме", "a" + sid)));
        kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
        m.inline = kb;
        return m;
    }

    private static void setYaniDub(int account, ChatActivity parent, int sid, int idx, int tapMsgId) {
        if (!isYani(sid)) {
            sendAnime(account, sid, 1, tapMsgId);
            return;
        }
        final List<Track> tracks = yaniTracks.get(sid);
        if (tracks == null || idx < 0 || idx >= tracks.size()) {
            sendAnime(account, sid, 1, tapMsgId);
            return;
        }
        yaniDub.put(yaniDubKey(account, sid), idx);
        final Track tr = tracks.get(idx);
        toast(parent, "🎙 Озвучка: " + (tr == null || tr.voice.isEmpty()
            ? "Без названия" : tr.voice));
        sendAnime(account, sid, 1, tapMsgId);
    }

    /** Связка Шикимори→большой каталог: точное совпадение по shikimori_id. С фона. */
    private static int resolveYani(int shikiId, KamiGramShikimori.Details d) {
        if (d == null || d.card == null) {
            return 0;
        }
        final String[] queries = {d.card.russian, d.card.name};
        for (String q : queries) {
            if (q == null || q.trim().isEmpty()) {
                continue;
            }
            try {
                final List<JSONObject> items = Yani.search(q.trim(), 6);
                if (items == null) {
                    continue;
                }
                for (JSONObject o : items) {
                    if (o == null) {
                        continue;
                    }
                    final int got = J.intOf(J.obj(o, "remote_ids"), "shikimori_id");
                    if (shikiId > 0 && got == shikiId) {
                        final int aid = J.intOf(o, "anime_id");
                        if (aid > 0) {
                            return YANI_SID + aid;
                        }
                    }
                }
            } catch (Throwable ignore) {
            }
        }
        return 0;
    }

    private static void toggleUserList(int account, ChatActivity parent, String list, int releaseId,
                                       int tapMsgId) {
        String name = "";
        int total = 0;
        final KamiGramAnimeApi.Detail d = detailCache.get(releaseId);
        if (d != null && d.release != null) {
            name = d.release.title;
            total = Math.max(d.episodes.size(), d.release.episodesTotal);
        } else {
            final KamiGramAnimeApi.Release r = releaseCache.get(releaseId);
            if (r != null) {
                name = r.title;
                total = r.episodesTotal;
            }
        }
        if (name.isEmpty() && isYani(releaseId)) {
            final JSONObject y = yaniCache.get(releaseId);
            if (y != null) {
                name = J.str(y, "title");
                total = yaniEpTotal(y);
            }
        }
        if (name.isEmpty() && isYani(releaseId)) {
            toast(parent, "⏳ Загружаю…");
            fetchYaniDetail(releaseId - YANI_SID, (full, terr) -> {
                if (terr != null || full == null) {
                    toast(parent, terr != null ? terr : "не получилось загрузить");
                    return;
                }
                yaniCache.put(releaseId, full);
                toggleUserList(account, parent, list, releaseId, tapMsgId);
            });
            return;
        }
        if (name.isEmpty()) {
            toast(parent, "⏳ Загружаю…");
            KamiGramAnimeApi.detailAsync(releaseId, (res, err) -> {
                if (err != null || res == null || res.release == null) {
                    toast(parent, err != null ? err : "не получилось загрузить");
                    return;
                }
                cacheDetail(res);
                toggleUserList(account, parent, list, releaseId, tapMsgId);
            });
            return;
        }
        final boolean now = KamiGramAnimeStore.toggleList(account, list, releaseId, name, total);
        final String title = "watching".equals(list) ? "«Смотрю»"
            : ("planned".equals(list) ? "«В планах»" : "«Отложено»");
        toast(parent, now ? "Добавлено в " + title : "Убрано из " + title);
        // обновлённая страница с актуальными галочками
        sendAnime(account, releaseId, 1, tapMsgId);
    }

    // ------------------------------------------------------------ избранное

    /** Сколько серий вышло: максимум по карточке (как в приложении). */
    private static int maxOrdinal(KamiGramAnimeApi.Detail d) {
        int max = 0;
        if (d != null) {
            for (KamiGramAnimeApi.Episode e : d.episodes) {
                if (e != null && e.ordinal > max) {
                    max = e.ordinal;
                }
            }
            if (max <= 0) {
                max = d.episodes.size();
            }
        }
        return max;
    }

    private static int maxTrackEp(List<Track> tracks) {
        int max = 0;
        if (tracks != null) {
            for (Track tr : tracks) {
                if (tr == null || tr.episodes == null) {
                    continue;
                }
                for (Integer n : tr.episodes) {
                    if (n != null && n > max) {
                        max = n;
                    }
                }
            }
        }
        return max;
    }

    /** Свежее число вышедших серий (сеть, вызывать в фоне). */
    private static int favFreshAired(int id) {
        try {
            if (isYani(id)) {
                JSONObject full = yaniCache.get(id);
                if (full == null) {
                    full = Yani.anime(String.valueOf(id - YANI_SID));
                    if (full != null) {
                        yaniCache.put(id, full);
                    }
                }
                if (full == null) {
                    return 0;
                }
                List<Track> tracks = yaniTracks.get(id);
                if (tracks == null) {
                    tracks = SourceEngine.tracks(lookupOf(full));
                    if (tracks != null) {
                        yaniTracks.put(id, tracks);
                    }
                }
                return maxTrackEp(tracks);
            }
            KamiGramAnimeApi.Detail d = detailCache.get(id);
            if (d == null) {
                d = KamiGramAnimeApi.detail(id);
                if (d != null) {
                    cacheDetail(d);
                }
            }
            return maxOrdinal(d);
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static void toggleFavList(int account, ChatActivity parent, int id, int tapMsgId) {
        if (KamiGramAnimeStore.inList(account, "fav", id)) {
            KamiGramAnimeStore.removeFromList(account, "fav", id);
            toast(parent, "Убрано из избранного");
            sendAnime(account, id, 1, tapMsgId);
            return;
        }
        toast(parent, "⏳ Добавляю в избранное…");
        new Thread(() -> {
            try {
                String title = "";
                String season = "";
                int total = 0;
                int aired = 0;
                if (isYani(id)) {
                    JSONObject full = yaniCache.get(id);
                    if (full == null) {
                        full = Yani.anime(String.valueOf(id - YANI_SID));
                        if (full != null) {
                            yaniCache.put(id, full);
                        }
                    }
                    if (full == null) {
                        return;
                    }
                    title = J.str(full, "title");
                    final JSONObject eps = J.obj(full, "episodes");
                    total = J.intOf(eps, "count");
                    List<Track> tracks = yaniTracks.get(id);
                    if (tracks == null) {
                        tracks = SourceEngine.tracks(lookupOf(full));
                        if (tracks != null) {
                            yaniTracks.put(id, tracks);
                        }
                    }
                    aired = maxTrackEp(tracks);
                } else {
                    KamiGramAnimeApi.Detail d = detailCache.get(id);
                    if (d == null) {
                        d = KamiGramAnimeApi.detail(id);
                        if (d != null) {
                            cacheDetail(d);
                        }
                    }
                    if (d == null || d.release == null) {
                        return;
                    }
                    title = d.release.title;
                    season = d.release.season;
                    total = d.release.episodesTotal;
                    aired = maxOrdinal(d);
                }
                if (title == null || title.isEmpty()) {
                    title = "Аниме";
                }
                KamiGramAnimeStore.addFav(account, id, title, season, total, aired);
                toast(parent, "❤️ В избранном — сообщим о новых сериях");
                AndroidUtilities.runOnUIThread(() -> sendAnime(account, id, 1, tapMsgId));
            } catch (Throwable e) {
                KamiGramLog.e(e);
            }
        }).start();
    }

    /** 🆕 Новые серии — только по избранному. */
    private static void sendFavNews(int account, ChatActivity parent, int tapMsgId) {
        toast(parent, "⏳ Проверяю серии…");
        new Thread(() -> {
            try {
                final List<KamiGramAnimeStore.Entry> favs =
                    KamiGramAnimeStore.listEntries(account, "fav");
                final ArrayList<KamiGramAnimeStore.Entry> news = new ArrayList<>();
                for (KamiGramAnimeStore.Entry e : favs) {
                    if (e == null) {
                        continue;
                    }
                    final int fresh;
                    try {
                        fresh = favFreshAired(e.id);
                    } catch (Throwable ignore) {
                        continue;
                    }
                    if (fresh <= 0) {
                        continue;
                    }
                    if (fresh > e.episode) {
                        e.episode = fresh;
                        news.add(e);
                    }
                    KamiGramAnimeStore.updateFavState(account, e.id,
                        Math.max(fresh, e.episode), 0);
                }
                final KamiGramAnimeStore.Msg m;
                final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
                if (favs.isEmpty()) {
                    m = newBotMsg(account, "🆕 Новые серии\n\n❤️ Избранное пусто — "
                        + "откройте любое аниме и нажмите «В избранное».");
                } else if (news.isEmpty()) {
                    m = newBotMsg(account, "🆕 Новые серии\n\nНовых серий пока нет — "
                        + "вы всё посмотрели 👀");
                } else {
                    final StringBuilder sb = new StringBuilder("🆕 Новые серии\n");
                    for (KamiGramAnimeStore.Entry e : news) {
                        sb.append("\n«").append(e.name).append("» — вышла ")
                            .append(e.episode).append(" серия");
                    }
                    m = newBotMsg(account, sb.toString());
                    final int show = Math.min(news.size(), 10);
                    for (int i = 0; i < show; i++) {
                        final KamiGramAnimeStore.Entry e = news.get(i);
                        kb.add(row(KamiGramAnimeStore.Btn.cb(cut(e.name, 34), "a" + e.id)));
                    }
                }
                kb.add(row(KamiGramAnimeStore.Btn.cb("🏠 Главная", "m")));
                m.inline = kb;
                AndroidUtilities.runOnUIThread(() -> showText(account, tapMsgId, m));
            } catch (Throwable e) {
                KamiGramLog.e(e);
            }
        }).start();
    }

    private static KamiGramAnimeStore.Msg newEpMsg(int account, KamiGramAnimeStore.Entry e,
                                                  int from, int to) {
        final StringBuilder sb = new StringBuilder();
        if (to > from) {
            sb.append("🔔 Вышли новые серии\n\n");
        } else {
            sb.append("🔔 Вышла новая серия\n\n");
        }
        sb.append("«").append(e.name == null || e.name.isEmpty() ? "Аниме" : e.name).append("»");
        final boolean hasSeason = e.season != null && !e.season.isEmpty();
        if (to > from) {
            sb.append(hasSeason ? " — " + e.season + ", серии " : " — серии ")
                .append(from).append("–").append(to);
        } else if (hasSeason) {
            sb.append(" — ").append(e.season).append(", ").append(to).append(" серия");
        } else {
            sb.append(" — ").append(to).append(" серия");
        }
        final KamiGramAnimeStore.Msg m = newBotMsg(account, sb.toString());
        final ArrayList<List<KamiGramAnimeStore.Btn>> kb = new ArrayList<>();
        kb.add(row(KamiGramAnimeStore.Btn.cb("📖 Открыть карточку", "a" + e.id)));
        m.inline = kb;
        return m;
    }

    /** Проверка избранного (фон): новые серии → сообщение в чат. */
    private static void checkFavNotify(int account) {
        final List<KamiGramAnimeStore.Entry> favs =
            KamiGramAnimeStore.listEntries(account, "fav");
        for (KamiGramAnimeStore.Entry e : favs) {
            if (e == null || e.notify == 0) {
                continue;
            }
            final int fresh;
            try {
                fresh = favFreshAired(e.id);
            } catch (Throwable ignore) {
                continue;
            }
            if (fresh <= 0) {
                continue;
            }
            KamiGramAnimeStore.updateFavState(account, e.id, Math.max(fresh, e.episode), 0);
            if (e.episode > 0 && fresh > e.episode && fresh - e.episode <= 2) {
                say(account, newEpMsg(account, e, e.episode + 1, fresh));
            }
        }
    }

    private static volatile boolean favWatcherStarted;
    private static volatile long favLastCheck;

    /** Раз в час проверяем избранное, пока приложение открыто. */
    private static void startFavWatcher(int account) {
        if (!favWatcherStarted) {
            synchronized (KamiGramAnimeBot.class) {
                if (!favWatcherStarted) {
                    favWatcherStarted = true;
                    final int acc = account;
                    new Thread(() -> {
                        try {
                            Thread.sleep(60_000);
                        } catch (Throwable ignore) {
                        }
                        while (true) {
                            try {
                                checkFavNotify(acc);
                            } catch (Throwable ignore) {
                            }
                            try {
                                Thread.sleep(3600_000);
                            } catch (Throwable ignore) {
                                return;
                            }
                        }
                    }, "anime-fav").start();
                }
            }
        }
        final long now = System.currentTimeMillis();
        if (now - favLastCheck > 900_000) {
            favLastCheck = now;
            final int acc = account;
            new Thread(() -> {
                try {
                    checkFavNotify(acc);
                } catch (Throwable ignore) {
                }
            }).start();
        }
    }

    /** Отсчёт до выхода серии: через сколько дней/часов/минут. */
    private static String countdown(long ms) {
        if (ms <= 0) {
            return "";
        }
        long m = ms / 60000;
        final long d = m / 1440;
        m %= 1440;
        final long h = m / 60;
        m %= 60;
        if (d > 0) {
            return "через " + d + " дн " + h + " ч";
        }
        if (h > 0) {
            return "через " + h + " ч " + m + " мин";
        }
        if (m > 0) {
            return "через " + m + " мин";
        }
        return "совсем скоро";
    }

    // ------------------------------------------------------------ удаление сообщений

    /** Локальное удаление сообщений бота (перехват deleteMessages). */
    public static void deleteBotMessages(int account, ArrayList<Integer> messages) {
        try {
            if (messages == null || messages.isEmpty()) {
                return;
            }
            KamiGramAnimeStore.deleteIds(account, messages);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    final MessagesController mc = MessagesController.getInstance(account);
                    if (mc != null) {
                        // освежаем топ диалога и превью
                        final List<KamiGramAnimeStore.Msg> hist =
                            KamiGramAnimeStore.history(account);
                        final TLRPC.Dialog d = mc.dialogs_dict.get(BOT_ID);
                        if (!hist.isEmpty()) {
                            final KamiGramAnimeStore.Msg last = hist.get(hist.size() - 1);
                            if (d != null) {
                                d.top_message = last.id;
                                d.last_message_date = last.date;
                            }
                            final MessageObject prev = buildMessage(account, last, false);
                            if (prev != null) {
                                final ArrayList<MessageObject> preview = new ArrayList<>(1);
                                preview.add(prev);
                                mc.dialogMessage.put(BOT_ID, preview);
                            }
                        } else {
                            if (d != null) {
                                d.top_message = 0;
                            }
                            mc.dialogMessage.remove(BOT_ID);
                        }
                    }
                    NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.messagesDeleted, new ArrayList<>(messages),
                        0L, false, false, false, 0);
                    NotificationCenter.getInstance(account)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                }
            });
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------ клавиатура бота

    /**
     * Нижняя клавиатура «Профиль / Каталог / Главная» (перехват
     * MediaDataController.loadBotKeyboard — база Telegram о боте не знает,
     * поэтому отвечаем сами).
     */
    public static void postBotKeyboard(int account,
                                       org.telegram.messenger.MessagesStorage.TopicKey topicKey) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                final KamiGramAnimeStore.Msg m = new KamiGramAnimeStore.Msg();
                m.id = Integer.MAX_VALUE;
                m.out = false;
                m.date = now();
                m.text = "";
                m.reply = mainReplyKeyboard();
                final TLRPC.TL_message tl = buildTlMessage(account, m);
                if (tl == null) {
                    return;
                }
                NotificationCenter.getInstance(account).postNotificationName(
                    NotificationCenter.botKeyboardDidLoad, tl, topicKey);
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
        });
    }

    // ------------------------------------------------------------ глобальный поиск

    /**
     * Подмешиваем бота в серверную выдачу (SearchAdapterHelper):
     * по запросу «аниме» он появляется первым — как настоящий бот.
     */
    public static void maybeInjectSearch(int account, String query,
                                         ArrayList<TLObject> globalSearch,
                                         androidx.collection.LongSparseArray<TLObject> globalSearchMap) {
        try {
            if (query == null || globalSearch == null || globalSearchMap == null) {
                return;
            }
            final String q = query.trim().toLowerCase();
            if (q.isEmpty()) {
                return;
            }
            final boolean match = q.contains("аниме") || q.contains("anime")
                || "аним".equals(q) || "@anime".equals(q);
            if (!match) {
                return;
            }
            if (globalSearchMap.get(BOT_ID) != null) {
                return;
            }
            final TLRPC.User bot = getBotUser();
            if (bot == null) {
                return;
            }
            globalSearch.add(0, bot);
            globalSearchMap.put(BOT_ID, bot);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------ сетевой перехват

    private static long peerUserId(TLRPC.InputPeer peer) {
        try {
            if (peer instanceof TLRPC.TL_inputPeerUser) {
                return peer.user_id;
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private static long dialogPeerUserId(TLRPC.InputDialogPeer peer) {
        try {
            if (peer instanceof TLRPC.TL_inputDialogPeer) {
                return peerUserId(((TLRPC.TL_inputDialogPeer) peer).peer);
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private static long inputUserId(TLRPC.InputUser user) {
        try {
            if (user instanceof TLRPC.TL_inputUser) {
                return user.user_id;
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private static void answer(RequestDelegate onComplete, TLObject response) {
        if (onComplete == null) {
            return;
        }
        try {
            onComplete.run(response, null);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    // ------------------------------------------------------------ инлайн-поиск: r141

    /**
     * Тап по результату инлайн-поиска @anime. Вместо отправки в чужой чат
     * открываем бота: продолжение смотрения — сразу видео, новое — страница
     * тайтла. true — тап наш, дальше не отправлять.
     */
    public static boolean handleInlineTap(BaseFragment fragment,
                                          AccountInstance accountInstance,
                                          TLRPC.BotInlineResult result,
                                          Map<String, String> params) {
        try {
            if (result == null || result.id == null || !result.id.startsWith("a")) {
                return false;
            }
            boolean ours = false;
            if (params != null) {
                try {
                    ours = Long.parseLong(params.get("bot")) == BOT_ID;
                } catch (Throwable ignore) {
                }
            }
            if (!ours) {
                try {
                    Integer.parseInt(result.id.substring(1));
                    ours = true;
                } catch (Throwable ignore) {
                    return false;
                }
            }
            if (accountInstance == null) {
                return true;
            }
            final int account = accountInstance.getCurrentAccount();
            final int aid = Integer.parseInt(result.id.substring(1));
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    openBotChat(fragment, account);
                    final KamiGramAnimeStore.Entry cont =
                        KamiGramAnimeStore.continueEntry(account, aid);
                    if (cont != null && cont.episode > 0) {
                        sendEpisode(account, null, aid, cont.episode, 0, 0);
                    } else {
                        sendAnime(account, aid, 1, 0);
                    }
                } catch (Throwable t) {
                    KamiGramLog.e(t);
                }
            });
            return true;
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return false;
        }
    }

    /** Инлайн-подсказки: поиск по AniLibria, пусто — популярное. */
    private static void answerInlineResults(TLRPC.TL_messages_getInlineBotResults req,
                                            RequestDelegate onComplete) {
        final String query = req.query == null ? "" : req.query.trim();
        new Thread(() -> {
            final TLRPC.TL_messages_botResults res = new TLRPC.TL_messages_botResults();
            try {
                res.query_id = System.currentTimeMillis() * 1000L
                    + (int) (Math.random() * 1000);
            } catch (Throwable ignore) {
                res.query_id = 1;
            }
            res.next_offset = "";
            res.cache_time = 0;
            res.gallery = false;
            try {
                if (query.isEmpty()) {
                    final Map<String, String> p = new LinkedHashMap<>();
                    p.put("sort", "top");
                    p.put("limit", "8");
                    for (JSONObject o : Yani.list(p)) {
                        if (o != null && J.intOf(o, "anime_id") > 0) {
                            res.results.add(inlineArticleYani(o));
                        }
                    }
                } else {
                    for (JSONObject o : Yani.search(query, 8)) {
                        if (o != null && J.intOf(o, "anime_id") > 0) {
                            res.results.add(inlineArticleYani(o));
                        }
                    }
                }
            } catch (Throwable ignore) {
            }
            try {
                final KamiGramAnimeApi.Page page;
                if (query.isEmpty()) {
                    page = KamiGramAnimeApi.catalog(
                        KamiGramAnimeApi.f("sorting", "RATING_DESC"), 1, 4);
                } else {
                    page = KamiGramAnimeApi.catalog(
                        KamiGramAnimeApi.f("search", query), 1, 4);
                }
                if (page != null && page.items != null) {
                    for (KamiGramAnimeApi.Release r : page.items) {
                        if (r == null || r.id == 0) {
                            continue;
                        }
                        cacheRelease(r);
                        res.results.add(inlineArticle(r));
                    }
                }
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
            answer(onComplete, res);
        }, "anime-inline").start();
    }

    private static TLRPC.TL_botInlineResult inlineArticle(KamiGramAnimeApi.Release r) {
        final TLRPC.TL_botInlineResult it = new TLRPC.TL_botInlineResult();
        it.id = "a" + r.id;
        it.type = "article";
        it.title = r.title == null || r.title.isEmpty() ? "Аниме" : r.title;
        final StringBuilder desc = new StringBuilder();
        if (r.rating > 0) {
            desc.append("⭐").append(fmtRating(r.rating));
        }
        if (r.year > 0) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append(r.year);
        }
        if (r.episodesTotal > 0) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append(r.episodesTotal).append(" эп.");
        }
        if (r.ongoing) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append("онгоинг");
        }
        it.description = desc.toString();
        final String poster = r.posterUrl();
        if (!poster.isEmpty()) {
            final TLRPC.TL_webDocumentNoProxy thumb = new TLRPC.TL_webDocumentNoProxy();
            thumb.url = poster;
            thumb.size = 0;
            thumb.mime_type = mimeForUrl(poster);
            it.thumb = thumb;
            final TLRPC.TL_webDocumentNoProxy content = new TLRPC.TL_webDocumentNoProxy();
            content.url = poster;
            content.size = 0;
            content.mime_type = thumb.mime_type;
            it.content = content;
        }
        final TLRPC.TL_botInlineMessageText msg = new TLRPC.TL_botInlineMessageText();
        msg.message = it.title;
        it.send_message = msg;
        return it;
    }

    private static TLRPC.TL_botInlineResult inlineArticleYani(JSONObject o) {
        final TLRPC.TL_botInlineResult it = new TLRPC.TL_botInlineResult();
        it.id = "a" + (YANI_SID + J.intOf(o, "anime_id"));
        it.type = "article";
        final String title = J.str(o, "title");
        it.title = title.isEmpty() ? "Аниме" : title;
        final StringBuilder desc = new StringBuilder();
        final double rating = yaniRating(o);
        if (rating > 0) {
            desc.append("⭐").append(fmtRating(rating));
        }
        final int year = J.intOf(o, "year");
        if (year > 0) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append(year);
        }
        final JSONObject eps = J.obj(o, "episodes");
        int ec = J.intOf(eps, "count");
        if (ec <= 0) {
            ec = J.intOf(eps, "aired");
        }
        if (ec > 0) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append(ec).append(" эп.");
        }
        if ("ongoing".equals(J.str(J.obj(o, "anime_status"), "alias"))) {
            if (desc.length() > 0) {
                desc.append(" · ");
            }
            desc.append("онгоинг");
        }
        it.description = desc.toString();
        final String poster = Fmt.posterUrl(o);
        if (!poster.isEmpty()) {
            final TLRPC.TL_webDocumentNoProxy thumb = new TLRPC.TL_webDocumentNoProxy();
            thumb.url = poster;
            thumb.size = 0;
            thumb.mime_type = mimeForUrl(poster);
            it.thumb = thumb;
            final TLRPC.TL_webDocumentNoProxy content = new TLRPC.TL_webDocumentNoProxy();
            content.url = poster;
            content.size = 0;
            content.mime_type = thumb.mime_type;
            it.content = content;
        }
        final TLRPC.TL_botInlineMessageText msg = new TLRPC.TL_botInlineMessageText();
        msg.message = it.title;
        it.send_message = msg;
        return it;
    }

    private static String mimeForUrl(String url) {
        if (url == null) {
            return "image/jpeg";
        }
        final String u = url.toLowerCase();
        if (u.contains(".png")) {
            return "image/png";
        }
        if (u.contains(".webp")) {
            return "image/webp";
        }
        if (u.contains(".gif")) {
            return "image/gif";
        }
        return "image/jpeg";
    }

    /**
     * Перехват запросов к боту в ConnectionsManager.sendRequestInternal.
     * Возвращает true, если запрос обработан локально и в сеть идти не нужно.
     */
    public static boolean interceptRequest(TLObject object, RequestDelegate onComplete) {
        try {
            if (object == null) {
                return false;
            }
            // @anime резолвится локально — настоящий серверный тёзка не нужен
            if (object instanceof TLRPC.TL_contacts_resolveUsername) {
                final String username = ((TLRPC.TL_contacts_resolveUsername) object).username;
                if (isAnimeUsername(username)) {
                    final TLRPC.TL_contacts_resolvedPeer res =
                        new TLRPC.TL_contacts_resolvedPeer();
                    final TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
                    peer.user_id = BOT_ID;
                    res.peer = peer;
                    res.users = new ArrayList<>();
                    res.users.add(getBotUser());
                    res.chats = new ArrayList<>();
                    answer(onComplete, res);
                    return true;
                }
                return false;
            }
            // r141: инлайн-поиск @anime — подсказки отвечаем сами
            if (object instanceof TLRPC.TL_messages_getInlineBotResults) {
                final TLRPC.TL_messages_getInlineBotResults req =
                    (TLRPC.TL_messages_getInlineBotResults) object;
                if (inputUserId(req.bot) == BOT_ID) {
                    answerInlineResults(req, onComplete);
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_users_getFullUser) {
                if (inputUserId(((TLRPC.TL_users_getFullUser) object).id) == BOT_ID) {
                    answer(onComplete, getBotFull());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_getCommonChats) {
                if (inputUserId(((TLRPC.TL_messages_getCommonChats) object).user_id) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_messages_chats());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_getHistory) {
                if (peerUserId(((TLRPC.TL_messages_getHistory) object).peer) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_messages_messages());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_readHistory) {
                if (peerUserId(((TLRPC.TL_messages_readHistory) object).peer) == BOT_ID) {
                    final TLRPC.TL_messages_affectedMessages fake =
                        new TLRPC.TL_messages_affectedMessages();
                    fake.pts = -1;
                    fake.pts_count = 0;
                    answer(onComplete, fake);
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_getPeerSettings) {
                if (peerUserId(((TLRPC.TL_messages_getPeerSettings) object).peer) == BOT_ID) {
                    final TLRPC.TL_messages_peerSettings res =
                        new TLRPC.TL_messages_peerSettings();
                    res.settings = new TLRPC.TL_peerSettings();
                    answer(onComplete, res);
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_getPeerDialogs) {
                final ArrayList<TLRPC.InputDialogPeer> peers =
                    ((TLRPC.TL_messages_getPeerDialogs) object).peers;
                if (peers != null && !peers.isEmpty()) {
                    boolean hasBot = false;
                    boolean hasOther = false;
                    for (TLRPC.InputDialogPeer p : peers) {
                        if (dialogPeerUserId(p) == BOT_ID) {
                            hasBot = true;
                        } else {
                            hasOther = true;
                        }
                    }
                    if (hasBot && !hasOther) {
                        answer(onComplete, new TLRPC.TL_messages_peerDialogs());
                        return true;
                    }
                    if (hasBot) {
                        for (int i = peers.size() - 1; i >= 0; i--) {
                            if (dialogPeerUserId(peers.get(i)) == BOT_ID) {
                                peers.remove(i);
                            }
                        }
                    }
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_toggleDialogPin) {
                if (dialogPeerUserId(((TLRPC.TL_messages_toggleDialogPin) object).peer) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_boolTrue());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_updatePinnedMessage) {
                if (peerUserId(((TLRPC.TL_messages_updatePinnedMessage) object).peer) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_updates());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_photos_getUserPhotos) {
                if (inputUserId(((TLRPC.TL_photos_getUserPhotos) object).user_id) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_photos_photos());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_contacts_block
                || object instanceof TLRPC.TL_contacts_unblock) {
                final TLRPC.InputPeer peer = object instanceof TLRPC.TL_contacts_block
                    ? ((TLRPC.TL_contacts_block) object).id
                    : ((TLRPC.TL_contacts_unblock) object).id;
                if (peerUserId(peer) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_boolTrue());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_folders_editPeerFolders) {
                final ArrayList<TLRPC.TL_inputFolderPeer> peers =
                    ((TLRPC.TL_folders_editPeerFolders) object).folder_peers;
                if (peers != null && !peers.isEmpty()) {
                    boolean hasBot = false;
                    boolean hasOther = false;
                    for (TLRPC.TL_inputFolderPeer p : peers) {
                        if (p != null && peerUserId(p.peer) == BOT_ID) {
                            hasBot = true;
                        } else {
                            hasOther = true;
                        }
                    }
                    if (hasBot && !hasOther) {
                        // одиночный перенос бота уже обработан локально в setFolder
                        answer(onComplete, new TLRPC.TL_updates());
                        return true;
                    }
                    if (hasBot) {
                        for (int i = peers.size() - 1; i >= 0; i--) {
                            final TLRPC.TL_inputFolderPeer p = peers.get(i);
                            if (p != null && peerUserId(p.peer) == BOT_ID) {
                                peers.remove(i);
                            }
                        }
                    }
                }
                return false;
            }
            if (object instanceof TL_account.updateNotifySettings) {
                final TLRPC.InputNotifyPeer peer =
                    ((TL_account.updateNotifySettings) object).peer;
                if (peer instanceof TLRPC.TL_inputNotifyPeer
                    && peerUserId(((TLRPC.TL_inputNotifyPeer) peer).peer) == BOT_ID) {
                    answer(onComplete, new TLRPC.TL_boolTrue());
                    return true;
                }
                return false;
            }
            if (object instanceof TLRPC.TL_messages_setTyping
                || object instanceof TLRPC.TL_messages_setEncryptedTyping) {
                final TLRPC.InputPeer peer = object instanceof TLRPC.TL_messages_setTyping
                    ? ((TLRPC.TL_messages_setTyping) object).peer
                    : null;
                if (peer != null && peerUserId(peer) == BOT_ID) {
                    return true;
                }
                return false;
            }
            return false;
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return false;
        }
    }
}
