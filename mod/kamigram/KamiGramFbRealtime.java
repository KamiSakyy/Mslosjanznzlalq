package org.telegram.messenger.kamigram;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * KAMIGRAM_FIREBASE_RTDB_R140 — приёмная сторона Firebase Realtime.
 *
 * Держит SSE-потоки к базе и превращает события Firebase в ТЕ ЖЕ апдейты,
 * которыми Telegram обычно кормит MessagesController:
 *
 *   новое сообщение   -> TL_updateNewMessage / TL_updateNewChannelMessage
 *   правка            -> TL_updateEditMessage / TL_updateEditChannelMessage
 *   удаление          -> TL_updateDeleteMessages / TL_updateDeleteChannelMessages
 *   «печатает»        -> TL_updateUserTyping / TL_updateChatUserTyping
 *   прочитано         -> TL_updateReadHistoryOutbox (вторые галочки)
 *   «в сети»          -> TL_updateUserStatus
 *
 * Поэтому список чатов, пузырьки, уведомления, непрочитанные и галочки
 * работают ровно как в официальном Telegram — меняется только то, откуда
 * прилетают данные: не датацентры Telegram, а наш Realtime Database.
 *
 * Апдейты отдаются строго по очереди (один поток SERIAL) и через
 * processUpdateArray, то есть без серверных pts/seq: счётчики Telegram не
 * ломаются и getDifference никогда не запрашивается.
 */
public final class KamiGramFbRealtime {

    /** Сколько комнат держать на реалтайме одновременно. */
    private static final int MAX_ROOM_STREAMS = 12;
    /** Сколько последних id помнить, чтобы не вставлять сообщение дважды. */
    private static final int SEEN_MEMORY = 512;

    private static final ExecutorService SERIAL = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "kami-fb-realtime");
            thread.setDaemon(true);
            return thread;
        }
    });

    private static final ConcurrentHashMap<String, KamiGramRtdb.Stream> ROOM_STREAMS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> ROOM_STAMPS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, KamiGramRtdb.Stream> PRESENCE_STREAMS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, JSONObject> PROFILES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, String> MESSAGE_ROOMS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ArrayList<Integer>> SEEN = new ConcurrentHashMap<>();

    private static volatile KamiGramRtdb.Stream inboxStream;
    private static volatile boolean started;
    private static volatile int account;
    private static SharedPreferences store;

    private KamiGramFbRealtime() {
    }

    private static void log(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: " + message);
        }
    }

    /** Очередь инжекта: все апдейты в интерфейс идут по одному, без гонок. */
    public static void post(Runnable runnable) {
        if (runnable == null) {
            return;
        }
        try {
            SERIAL.execute(runnable);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    // ================================================================== запуск

    /** Поднять реалтайм: личный ящик, комнаты из переписки, присутствие. */
    public static synchronized void start(final int currentAccount) {
        account = currentAccount;
        if (!KamiGramFirebase.enabled()) {
            return;
        }
        if (started) {
            subscribeLocalDialogs(currentAccount);
            return;
        }
        started = true;
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                KamiGramFirebase.ensureTokenAsync();
                subscribeInbox(currentAccount);
                subscribeLocalDialogs(currentAccount);
            }
        });
        log("реалтайм Firebase поднят для аккаунта " + currentAccount);
    }

    /** Снять все потоки (режим выключен или аккаунт сменился). */
    public static synchronized void stop(int currentAccount) {
        started = false;
        try {
            KamiGramRtdb.Stream inbox = inboxStream;
            inboxStream = null;
            if (inbox != null) {
                inbox.cancel();
            }
            for (KamiGramRtdb.Stream stream : ROOM_STREAMS.values()) {
                stream.cancel();
            }
            ROOM_STREAMS.clear();
            for (KamiGramRtdb.Stream stream : PRESENCE_STREAMS.values()) {
                stream.cancel();
            }
            PRESENCE_STREAMS.clear();
            ROOM_STAMPS.clear();
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Полный перезапуск после переключения тумблера. */
    public static void restart(final int currentAccount) {
        stop(currentAccount);
        post(new Runnable() {
            @Override
            public void run() {
                start(currentAccount);
            }
        });
    }

    public static boolean isStarted() {
        return started;
    }

    public static int streamCount() {
        int count = ROOM_STREAMS.size() + PRESENCE_STREAMS.size();
        return inboxStream != null && inboxStream.alive() ? count + 1 : count;
    }

    // ================================================================== подписки

    /** Личный ящик: указатели на комнаты, где есть переписка. */
    private static void subscribeInbox(final int currentAccount) {
        if (inboxStream != null) {
            inboxStream.cancel();
        }
        inboxStream = KamiGramRtdb.listen(KamiGramFirebase.inboxPath(currentAccount),
            new InboxListener(currentAccount));
    }

    private static void handleInbox(int currentAccount, String event, String path, String dataJson) {
        try {
            if ("cancel".equals(event) || "auth_revoked".equals(event)) {
                toast("Firebase: база не дала доступ — проверь правила Realtime Database");
                return;
            }
            JSONObject data = KamiGramRtdb.objectOf(dataJson);
            if (data == null) {
                return;
            }
            if ("/".equals(path) || path == null || path.length() == 0) {
                Iterator<String> keys = data.keys();
                while (keys.hasNext()) {
                    String room = keys.next();
                    JSONObject pointer = data.optJSONObject(room);
                    noteRoom(room, pointer == null ? 0L : pointer.optLong("t", 0L));
                    subscribeRoom(currentAccount, room);
                }
                return;
            }
            String room = path.startsWith("/") ? path.substring(1) : path;
            int slash = room.indexOf('/');
            if (slash > 0) {
                room = room.substring(0, slash);
            }
            if (room.length() > 0) {
                noteRoom(room, data.optLong("t", System.currentTimeMillis() / 1000L));
                subscribeRoom(currentAccount, room);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Комнаты из локального списка чатов Telegram: реалтайм сразу на всё, что открыто. */
    private static void subscribeLocalDialogs(final int currentAccount) {
        try {
            final ArrayList<long[]> dialogs = new ArrayList<>();
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        ArrayList<TLRPC.Dialog> list = new ArrayList<>();
                        MessagesController controller = MessagesController.getInstance(currentAccount);
                        for (int a = 0; a < controller.dialogs_dict.size(); a++) {
                            TLRPC.Dialog dialog = controller.dialogs_dict.valueAt(a);
                            if (dialog != null) {
                                list.add(dialog);
                            }
                        }
                        java.util.Collections.sort(list, new java.util.Comparator<TLRPC.Dialog>() {
                            @Override
                            public int compare(TLRPC.Dialog left, TLRPC.Dialog right) {
                                return Integer.compare(right.last_message_date, left.last_message_date);
                            }
                        });
                        for (int a = 0; a < list.size() && a < MAX_ROOM_STREAMS; a++) {
                            TLRPC.Dialog dialog = list.get(a);
                            String room = KamiGramFirebase.roomFor(currentAccount, dialog.id);
                            noteRoom(room, dialog.last_message_date);
                            subscribeRoom(currentAccount, room);
                        }
                    } catch (Throwable throwable) {
                        KamiGramLog.e(throwable);
                    }
                }
            });
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Открыли чат — комната этого чата обязана быть на реалтайме первой. */
    public static void onChatOpened(final int currentAccount, final long dialogId) {
        if (!KamiGramFirebase.enabled() || dialogId == 0) {
            return;
        }
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                String room = KamiGramFirebase.roomFor(currentAccount, dialogId);
                noteRoom(room, System.currentTimeMillis() / 1000L);
                subscribeRoom(currentAccount, room);
            }
        });
    }

    private static void noteRoom(String room, long stamp) {
        if (room == null || room.length() == 0) {
            return;
        }
        Long known = ROOM_STAMPS.get(room);
        if (known == null || known < stamp) {
            ROOM_STAMPS.put(room, stamp);
        }
    }

    /** Поток на комнату: сообщения, «печатает», «прочитано», участники. */
    private static void subscribeRoom(final int currentAccount, final String room) {
        if (room == null || room.length() == 0 || !started) {
            return;
        }
        KamiGramRtdb.Stream existing = ROOM_STREAMS.get(room);
        if (existing != null && existing.alive()) {
            return;
        }
        if (ROOM_STREAMS.size() >= MAX_ROOM_STREAMS) {
            String oldest = oldestRoom();
            if (oldest == null || oldest.equals(room)) {
                return;
            }
            KamiGramRtdb.Stream dropped = ROOM_STREAMS.remove(oldest);
            if (dropped != null) {
                dropped.cancel();
            }
            KamiGramRtdb.Stream presence = PRESENCE_STREAMS.remove(oldest);
            if (presence != null) {
                presence.cancel();
            }
        }
        KamiGramRtdb.Stream stream = KamiGramRtdb.listen(KamiGramFirebase.roomPath(room),
            new RoomListener(currentAccount, room));
        ROOM_STREAMS.put(room, stream);
        if (room.startsWith("dm_")) {
            subscribePresence(currentAccount, room);
        }
    }

    private static String oldestRoom() {
        String oldest = null;
        long stamp = Long.MAX_VALUE;
        for (String room : ROOM_STREAMS.keySet()) {
            Long value = ROOM_STAMPS.get(room);
            long time = value == null ? 0L : value;
            if (time < stamp) {
                stamp = time;
                oldest = room;
            }
        }
        return oldest;
    }

    /** «В сети» собеседника в личке. */
    private static void subscribePresence(final int currentAccount, String room) {
        final long peer = peerOfRoom(currentAccount, room);
        if (peer == 0L) {
            return;
        }
        final String uid = KamiGramFirebase.uidOfUser(peer);
        if (PRESENCE_STREAMS.containsKey(uid)) {
            return;
        }
        PRESENCE_STREAMS.put(uid, KamiGramRtdb.listen(KamiGramFirebase.ROOT_PRESENCE + "/" + uid,
            new PresenceListener(currentAccount, peer)));
    }

    private static long peerOfRoom(int currentAccount, String room) {
        try {
            if (room == null || !room.startsWith("dm_")) {
                return 0L;
            }
            String[] parts = room.split("_");
            if (parts.length != 3) {
                return 0L;
            }
            long me = KamiGramFirebase.myUserId(currentAccount);
            long first = Long.parseLong(parts[1]);
            long second = Long.parseLong(parts[2]);
            return first == me ? second : first;
        } catch (Throwable throwable) {
            return 0L;
        }
    }

    // ================================================================== слушатели

    /**
     * Слушатели потоков — именованные классы, а не анонимные: статическая
     * проверка сборки (P110) читает «new Пакет.Интерфейс()» как вызов
     * несуществующего метода. Поведение от этого не меняется.
     */
    private static final class InboxListener implements KamiGramRtdb.ValueListener {
        private final int account;

        InboxListener(int account) {
            this.account = account;
        }

        @Override
        public void onEvent(String event, String path, String dataJson) {
            KamiGramFirebase.noteEvent();
            handleInbox(account, event, path, dataJson);
        }

        @Override
        public void onDisconnect(String reason) {
            log("ящик отвалился: " + reason);
        }
    }

    private static final class RoomListener implements KamiGramRtdb.ValueListener {
        private final int account;
        private final String room;

        RoomListener(int account, String room) {
            this.account = account;
            this.room = room;
        }

        @Override
        public void onEvent(String event, String path, String dataJson) {
            KamiGramFirebase.noteEvent();
            handleRoom(account, room, event, path, dataJson);
        }

        @Override
        public void onDisconnect(String reason) {
            log("комната " + room + " отвалилась: " + reason);
        }
    }

    private static final class PresenceListener implements KamiGramRtdb.ValueListener {
        private final int account;
        private final long peer;

        PresenceListener(int account, long peer) {
            this.account = account;
            this.peer = peer;
        }

        @Override
        public void onEvent(String event, String path, String dataJson) {
            KamiGramFirebase.noteEvent();
            applyPresence(account, peer, KamiGramRtdb.objectOf(dataJson));
        }

        @Override
        public void onDisconnect(String reason) {
        }
    }

    // ================================================================== события комнаты

    private static void handleRoom(final int currentAccount, final String room, String event, String path, String dataJson) {
        try {
            if ("cancel".equals(event) || "auth_revoked".equals(event)) {
                return;
            }
            if (path == null) {
                path = "/";
            }
            JSONObject data = KamiGramRtdb.objectOf(dataJson);
            if ("/".equals(path)) {
                if (data == null) {
                    return;
                }
                JSONObject messages = data.optJSONObject("m");
                if (messages != null) {
                    Iterator<String> keys = messages.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        messageNode(currentAccount, room, key, messages.optJSONObject(key));
                    }
                }
                JSONObject typing = data.optJSONObject("typing");
                if (typing != null) {
                    Iterator<String> keys = typing.keys();
                    while (keys.hasNext()) {
                        String uid = keys.next();
                        applyTyping(currentAccount, room, uid, typing.optJSONObject(uid));
                    }
                }
                JSONObject read = data.optJSONObject("read");
                if (read != null) {
                    Iterator<String> keys = read.keys();
                    while (keys.hasNext()) {
                        String uid = keys.next();
                        applyRead(currentAccount, room, uid, read.optJSONObject(uid));
                    }
                }
                if (data.has("ctr")) {
                    KamiGramFbTransport.noteCounter(room, data.optInt("ctr", 0));
                }
                return;
            }
            String[] segments = path.split("/");
            if (segments.length >= 2 && "m".equals(segments[1])) {
                if (segments.length == 2 && data != null) {
                    Iterator<String> keys = data.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        messageNode(currentAccount, room, key, data.optJSONObject(key));
                    }
                } else if (segments.length == 3) {
                    messageNode(currentAccount, room, segments[2], data);
                }
                return;
            }
            if (segments.length == 3 && "typing".equals(segments[1])) {
                applyTyping(currentAccount, room, segments[2], data);
                return;
            }
            if (segments.length == 3 && "read".equals(segments[1])) {
                applyRead(currentAccount, room, segments[2], data);
                return;
            }
            if (segments.length == 2 && "ctr".equals(segments[1])) {
                KamiGramFbTransport.noteCounter(room, KamiGramRtdb.intOf(dataJson, 0));
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /** Узел сообщения: новое, правка или удаление. */
    private static void messageNode(final int currentAccount, final String room, String key, final JSONObject node) {
        if (node == null) {
            return;
        }
        int id = node.optInt("i", 0);
        if (id == 0) {
            id = KamiGramFirebase.idFromKey(key);
        }
        if (id == 0) {
            return;
        }
        MESSAGE_ROOMS.put(id, room);
        KamiGramFbTransport.noteCounter(room, id);
        final int messageId = id;
        if (node.optInt("del", 0) == 1) {
            injectDelete(currentAccount, room, messageId);
            return;
        }
        if (node.has("ed")) {
            injectEdit(currentAccount, room, node);
            return;
        }
        injectNew(currentAccount, room, node);
    }

    // ================================================================== инжект в Telegram

    /** Новое входящее сообщение — тот же путь, что и у настоящего апдейта Telegram. */
    private static void injectNew(final int currentAccount, final String room, final JSONObject node) {
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    int messageId = node.optInt("i", 0);
                    if (messageId == 0 || seen(room, messageId)) {
                        return;
                    }
                    long fromUser = node.optLong("u", 0L);
                    if (fromUser == KamiGramFirebase.myUserId(currentAccount)) {
                        markSeen(room, messageId);
                        return;
                    }
                    long dialogId = dialogIdOfRoom(currentAccount, room, fromUser);
                    if (dialogId == 0) {
                        return;
                    }
                    TLRPC.TL_message message = buildMessage(currentAccount, dialogId, room, node, false);
                    if (message == null) {
                        return;
                    }
                    TL_update.TL_updateNewMessage update;
                    if (dialogId < 0 && KamiGramFirebase.isChannelDialog(currentAccount, dialogId)) {
                        TL_update.TL_updateNewChannelMessage channelUpdate = new TL_update.TL_updateNewChannelMessage();
                        channelUpdate.message = message;
                        channelUpdate.pts = 0;
                        channelUpdate.pts_count = 1;
                        deliver(currentAccount, channelUpdate, message, dialogId);
                        markSeen(room, messageId);
                        return;
                    }
                    update = new TL_update.TL_updateNewMessage();
                    update.message = message;
                    update.pts = 0;
                    update.pts_count = 1;
                    deliver(currentAccount, update, message, dialogId);
                    markSeen(room, messageId);
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    private static void injectEdit(final int currentAccount, final String room, final JSONObject node) {
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    int messageId = node.optInt("i", 0);
                    long fromUser = node.optLong("u", 0L);
                    long dialogId = dialogIdOfRoom(currentAccount, room, fromUser);
                    if (dialogId == 0 || messageId == 0) {
                        return;
                    }
                    TLRPC.TL_message message = buildMessage(currentAccount, dialogId, room, node, true);
                    if (message == null) {
                        return;
                    }
                    TLRPC.Update update;
                    if (dialogId < 0 && KamiGramFirebase.isChannelDialog(currentAccount, dialogId)) {
                        TL_update.TL_updateEditChannelMessage channelUpdate = new TL_update.TL_updateEditChannelMessage();
                        channelUpdate.message = message;
                        channelUpdate.pts = 0;
                        channelUpdate.pts_count = 1;
                        update = channelUpdate;
                    } else {
                        TL_update.TL_updateEditMessage edit = new TL_update.TL_updateEditMessage();
                        edit.message = message;
                        edit.pts = 0;
                        edit.pts_count = 1;
                        update = edit;
                    }
                    deliver(currentAccount, update, message, dialogId);
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    private static void injectDelete(final int currentAccount, final String room, final int messageId) {
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    long dialogId = dialogIdOfRoom(currentAccount, room, 0L);
                    if (dialogId == 0) {
                        return;
                    }
                    ArrayList<TLRPC.Update> updates = new ArrayList<>();
                    if (dialogId < 0 && KamiGramFirebase.isChannelDialog(currentAccount, dialogId)) {
                        TL_update.TL_updateDeleteChannelMessages delete = new TL_update.TL_updateDeleteChannelMessages();
                        delete.channel_id = -dialogId;
                        delete.messages.add(messageId);
                        delete.pts = 0;
                        delete.pts_count = 1;
                        updates.add(delete);
                    } else {
                        TL_update.TL_updateDeleteMessages delete = new TL_update.TL_updateDeleteMessages();
                        delete.messages.add(messageId);
                        delete.pts = 0;
                        delete.pts_count = 1;
                        updates.add(delete);
                    }
                    MessagesController.getInstance(currentAccount)
                        .processUpdateArray(updates, null, null, false, (int) (System.currentTimeMillis() / 1000L));
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    /** Отдаём апдейт в MessagesController вместе с нужными пользователями/чатами. */
    private static void deliver(int currentAccount, TLRPC.Update update, TLRPC.Message message, long dialogId) {
        ArrayList<TLRPC.Update> updates = new ArrayList<>();
        updates.add(update);
        ArrayList<TLRPC.User> users = null;
        ArrayList<TLRPC.Chat> chats = null;
        try {
            long userId = message.from_id != null ? message.from_id.user_id : 0L;
            if (userId != 0 && MessagesController.getInstance(currentAccount).getUser(userId) == null
                && MessagesStorage.getInstance(currentAccount).getUserSync(userId) == null) {
                users = new ArrayList<>();
                users.add(remoteUser(currentAccount, userId));
            }
            if (dialogId < 0) {
                long chatId = -dialogId;
                if (MessagesController.getInstance(currentAccount).getChat(chatId) == null) {
                    chats = new ArrayList<>();
                    chats.add(remoteChat(currentAccount, chatId,
                        KamiGramFirebase.isChannelDialog(currentAccount, dialogId)));
                }
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        MessagesController.getInstance(currentAccount)
            .processUpdateArray(updates, users, chats, false, message.date);
    }

    /** «Печатает…» собеседника. */
    private static void applyTyping(final int currentAccount, final String room, final String uid, final JSONObject node) {
        if (node == null || uid == null) {
            return;
        }
        if (uid.equals(KamiGramFirebase.myUid(currentAccount))) {
            return;
        }
        final long stamp = node.optLong("t", 0L);
        if (stamp > 0 && System.currentTimeMillis() - stamp > 20000L) {
            return;
        }
        final String action = node.optString("a", "TL_sendMessageTypingAction");
        final long fromUser = node.optLong("u", 0L);
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    long dialogId = dialogIdOfRoom(currentAccount, room, fromUser);
                    if (dialogId == 0) {
                        return;
                    }
                    ArrayList<TLRPC.Update> updates = new ArrayList<>();
                    TLRPC.SendMessageAction sendAction = actionOf(action);
                    if (dialogId > 0) {
                        TL_update.TL_updateUserTyping typing = new TL_update.TL_updateUserTyping();
                        typing.user_id = fromUser != 0 ? fromUser : peerOfRoom(currentAccount, room);
                        typing.action = sendAction;
                        updates.add(typing);
                    } else {
                        TL_update.TL_updateChatUserTyping typing = new TL_update.TL_updateChatUserTyping();
                        typing.chat_id = -dialogId;
                        typing.from_id = new TLRPC.TL_peerUser();
                        typing.from_id.user_id = fromUser;
                        typing.action = sendAction;
                        updates.add(typing);
                    }
                    MessagesController.getInstance(currentAccount)
                        .processUpdateArray(updates, null, null, false, (int) (System.currentTimeMillis() / 1000L));
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    /** Собеседник прочитал — вторые галочки на наших сообщениях. */
    private static void applyRead(final int currentAccount, final String room, final String uid, final JSONObject node) {
        if (node == null || uid == null || uid.equals(KamiGramFirebase.myUid(currentAccount))) {
            return;
        }
        final int maxId = node.optInt("i", 0);
        if (maxId <= 0) {
            return;
        }
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    long dialogId = dialogIdOfRoom(currentAccount, room, 0L);
                    if (dialogId == 0) {
                        return;
                    }
                    TL_update.TL_updateReadHistoryOutbox update = new TL_update.TL_updateReadHistoryOutbox();
                    update.max_id = maxId;
                    update.pts = 0;
                    update.pts_count = 1;
                    if (dialogId > 0) {
                        update.peer = new TLRPC.TL_peerUser();
                        update.peer.user_id = dialogId;
                    } else if (KamiGramFirebase.isChannelDialog(currentAccount, dialogId)) {
                        update.peer = new TLRPC.TL_peerChannel();
                        update.peer.channel_id = -dialogId;
                    } else {
                        update.peer = new TLRPC.TL_peerChat();
                        update.peer.chat_id = -dialogId;
                    }
                    ArrayList<TLRPC.Update> updates = new ArrayList<>();
                    updates.add(update);
                    MessagesController.getInstance(currentAccount)
                        .processUpdateArray(updates, null, null, false, (int) (System.currentTimeMillis() / 1000L));
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    /** «В сети» / «был(а) в …» из presence. */
    private static void applyPresence(final int currentAccount, final long userId, final JSONObject node) {
        if (node == null || userId == 0L) {
            return;
        }
        final boolean online = node.optBoolean("on", false);
        final long stamp = node.optLong("t", 0L);
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    TL_update.TL_updateUserStatus update = new TL_update.TL_updateUserStatus();
                    update.user_id = userId;
                    if (online) {
                        TLRPC.TL_userStatusOnline status = new TLRPC.TL_userStatusOnline();
                        status.expires = (int) (System.currentTimeMillis() / 1000L) + 30;
                        update.status = status;
                    } else {
                        TLRPC.TL_userStatusOffline status = new TLRPC.TL_userStatusOffline();
                        status.expires = (int) (stamp > 0 ? stamp : System.currentTimeMillis() / 1000L);
                        update.status = status;
                    }
                    ArrayList<TLRPC.Update> updates = new ArrayList<>();
                    updates.add(update);
                    MessagesController.getInstance(currentAccount)
                        .processUpdateArray(updates, null, null, false, (int) (System.currentTimeMillis() / 1000L));
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    /** Правка своего сообщения: транспорт уже записал её в базу, здесь — локально. */
    public static void applyLocalEdit(final int currentAccount, final long dialogId, final int messageId,
                                      final String text, final ArrayList<TLRPC.MessageEntity> parsed,
                                      final ArrayList<TLRPC.MessageEntity> original) {
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    TLRPC.Message existing = MessagesStorage.getInstance(currentAccount).getMessage(dialogId, messageId);
                    if (existing == null) {
                        return;
                    }
                    existing.message = text == null ? "" : text;
                    existing.edit_date = (int) (System.currentTimeMillis() / 1000L);
                    existing.flags |= TLRPC.MESSAGE_FLAG_EDITED;
                    existing.entities.clear();
                    if (original != null) {
                        existing.entities.addAll(original);
                    } else if (parsed != null) {
                        existing.entities.addAll(parsed);
                    }
                    if (!existing.entities.isEmpty()) {
                        existing.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                    }
                    ArrayList<TLRPC.Message> messages = new ArrayList<>();
                    messages.add(existing);
                    MessagesStorage.getInstance(currentAccount).putMessages(messages, false, true, false, 0, 0, 0);
                    TL_update.TL_updateEditMessage update = new TL_update.TL_updateEditMessage();
                    update.message = existing;
                    update.pts = 0;
                    update.pts_count = 1;
                    ArrayList<TLRPC.Update> updates = new ArrayList<>();
                    updates.add(update);
                    MessagesController.getInstance(currentAccount)
                        .processUpdateArray(updates, null, null, false, existing.date);
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    // ================================================================== сборка сообщения

    /** TLRPC.Message из узла базы — ровно тот объект, что пришёл бы с сервера Telegram. */
    private static TLRPC.TL_message buildMessage(int currentAccount, long dialogId, String room,
                                                 JSONObject node, boolean edited) {
        try {
            int messageId = node.optInt("i", 0);
            if (messageId == 0) {
                return null;
            }
            long fromUser = node.optLong("u", 0L);
            long me = KamiGramFirebase.myUserId(currentAccount);
            TLRPC.TL_message message = new TLRPC.TL_message();
            message.id = messageId;
            message.date = node.optInt("d", (int) (System.currentTimeMillis() / 1000L));
            message.message = node.optString("x", "");
            message.dialog_id = dialogId;
            message.out = fromUser == me;
            message.mentioned = false;
            message.media_unread = false;
            message.silent = node.optBoolean("s", false);
            message.unread = !message.out;

            message.from_id = new TLRPC.TL_peerUser();
            message.from_id.user_id = fromUser;
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;

            if (dialogId > 0) {
                message.peer_id = new TLRPC.TL_peerUser();
                message.peer_id.user_id = dialogId;
            } else if (KamiGramFirebase.isChannelDialog(currentAccount, dialogId)) {
                message.peer_id = new TLRPC.TL_peerChannel();
                message.peer_id.channel_id = -dialogId;
                TLRPC.Chat known = MessagesController.getInstance(currentAccount).getChat(-dialogId);
                message.post = known != null && known.broadcast;
            } else {
                message.peer_id = new TLRPC.TL_peerChat();
                message.peer_id.chat_id = -dialogId;
            }

            int replyTo = node.optInt("r", 0);
            if (replyTo != 0) {
                message.reply_to = new TLRPC.TL_messageReplyHeader();
                message.reply_to.reply_to_msg_id = replyTo;
                message.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }

            String entities = node.has("e") ? String.valueOf(node.opt("e")) : null;
            if (entities != null && !"null".equals(entities)) {
                ArrayList<TLRPC.MessageEntity> parsed = KamiGramFbTransport.entitiesFromJson(entities);
                if (!parsed.isEmpty()) {
                    message.entities.addAll(parsed);
                    message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                }
            }

            /* KAMIGRAM_FIREBASE_MEDIA_R140: у узла есть md - медиа лежит в базе
               кусками base64; читаем, раскрываем и подставляем настоящий TL_photo /
               TL_document, а файл кладём туда, куда смотрит FileLoader. */
            String mediaId = node.optString("md", "");
            if (mediaId.length() > 0) {
                KamiGramFbMedia.applyIncoming(currentAccount, mediaId, message);
            }

            if (edited || node.has("ed")) {
                message.edit_date = node.optInt("ed", (int) (System.currentTimeMillis() / 1000L));
                message.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            }
            MESSAGE_ROOMS.put(messageId, room);
            return message;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    /** Профиль собеседника из базы — только если локально человека нет. */
    private static TLRPC.User remoteUser(int currentAccount, long userId) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = userId;
        user.first_name = "Firebase";
        user.last_name = "";
        user.access_hash = userId;
        user.status = new TLRPC.TL_userStatusEmpty();
        try {
            JSONObject profile = profileOf(KamiGramFirebase.uidOfUser(userId));
            String name = KamiGramFirebase.displayName(profile);
            if (profile != null) {
                if (name != null) {
                    user.first_name = name;
                }
                String username = profile.optString("u", "");
                if (username.length() > 0) {
                    user.username = username;
                }
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        return user;
    }

    private static TLRPC.Chat remoteChat(int currentAccount, long chatId, boolean channel) {
        if (channel) {
            TLRPC.TL_channel chat = new TLRPC.TL_channel();
            chat.id = chatId;
            chat.title = "Комната " + chatId;
            chat.broadcast = true;
            chat.access_hash = chatId;
            chat.date = (int) (System.currentTimeMillis() / 1000L);
            return chat;
        }
        TLRPC.TL_chat chat = new TLRPC.TL_chat();
        chat.id = chatId;
        chat.title = "Комната " + chatId;
        chat.date = (int) (System.currentTimeMillis() / 1000L);
        return chat;
    }

    private static JSONObject profileOf(String uid) {
        JSONObject cached = PROFILES.get(uid);
        if (cached != null) {
            return cached;
        }
        JSONObject profile = KamiGramRtdb.objectOf(KamiGramRtdb.getBlocking(KamiGramFirebase.ROOT_USERS + "/" + uid));
        if (profile != null) {
            PROFILES.put(uid, profile);
        }
        return profile;
    }

    /** dialog_id Telegram по ключу комнаты. */
    static long dialogIdOfRoom(int currentAccount, String room, long fromUser) {
        try {
            if (room == null) {
                return 0L;
            }
            if (room.startsWith("dm_")) {
                long peer = peerOfRoom(currentAccount, room);
                return peer != 0 ? peer : fromUser;
            }
            if (room.startsWith("g_") || room.startsWith("c_")) {
                return -Long.parseLong(room.substring(2));
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        return fromUser;
    }

    /** В какой комнате лежит сообщение — нужно для удаления по id. */
    public static String roomOfMessage(int currentAccount, int messageId) {
        String room = MESSAGE_ROOMS.get(messageId);
        if (room != null) {
            return room;
        }
        // локальный диалог сообщения: ищем в списке чатов Telegram
        try {
            MessagesController controller = MessagesController.getInstance(currentAccount);
            for (int a = 0; a < controller.dialogs_dict.size(); a++) {
                TLRPC.Dialog dialog = controller.dialogs_dict.valueAt(a);
                if (dialog == null) {
                    continue;
                }
                TLRPC.Message message = MessagesStorage.getInstance(currentAccount)
                    .getMessage(dialog.id, messageId);
                if (message != null) {
                    room = KamiGramFirebase.roomFor(currentAccount, dialog.id);
                    MESSAGE_ROOMS.put(messageId, room);
                    return room;
                }
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        return null;
    }

    /** Транспорт сообщает, куда легло отправленное сообщение. */
    public static void noteSent(int currentAccount, long dialogId, int messageId) {
        if (messageId <= 0) {
            return;
        }
        MESSAGE_ROOMS.put(messageId, KamiGramFirebase.roomFor(currentAccount, dialogId));
    }

    // ================================================================== дедупликация

    private static SharedPreferences store() {
        try {
            if (store == null) {
                Context context = ApplicationLoader.applicationContext;
                if (context == null) {
                    return null;
                }
                store = context.getSharedPreferences("kamigram_firebase", Context.MODE_PRIVATE);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        return store;
    }

    private static boolean seen(String room, int messageId) {
        try {
            ArrayList<Integer> list = SEEN.get(room);
            if (list == null) {
                list = new ArrayList<>();
                SEEN.put(room, list);
            }
            SharedPreferences preferences = store();
            if (preferences != null && messageId <= preferences.getInt("seen_" + room, 0)) {
                return true;
            }
            return list.contains(messageId);
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static void markSeen(String room, int messageId) {
        try {
            ArrayList<Integer> list = SEEN.get(room);
            if (list == null) {
                list = new ArrayList<>();
                SEEN.put(room, list);
            }
            if (!list.contains(messageId)) {
                list.add(messageId);
                while (list.size() > SEEN_MEMORY) {
                    list.remove(0);
                }
            }
            SharedPreferences preferences = store();
            if (preferences != null && messageId > preferences.getInt("seen_" + room, 0)) {
                preferences.edit().putInt("seen_" + room, messageId).apply();
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    // ================================================================== прочее

    static TLRPC.SendMessageAction actionOf(String name) {
        if (name == null) {
            return new TLRPC.TL_sendMessageTypingAction();
        }
        if ("TL_sendMessageCancelAction".equals(name)) {
            return new TLRPC.TL_sendMessageCancelAction();
        }
        if ("TL_sendMessageGamePlayAction".equals(name)) {
            return new TLRPC.TL_sendMessageGamePlayAction();
        }
        if ("TL_sendMessageChooseStickerAction".equals(name)) {
            return new TLRPC.TL_sendMessageChooseStickerAction();
        }
        if ("TL_sendMessageRecordAudioAction".equals(name)) {
            return new TLRPC.TL_sendMessageRecordAudioAction();
        }
        if ("TL_sendMessageUploadPhotoAction".equals(name)) {
            return new TLRPC.TL_sendMessageUploadPhotoAction();
        }
        if ("TL_sendMessageUploadDocumentAction".equals(name)) {
            return new TLRPC.TL_sendMessageUploadDocumentAction();
        }
        if ("TL_sendMessageRecordVideoAction".equals(name)) {
            return new TLRPC.TL_sendMessageRecordVideoAction();
        }
        return new TLRPC.TL_sendMessageTypingAction();
    }

    /** Подпись на экране — без своих диалогов, штатный тост Telegram. */
    public static void toast(final String text) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                try {
                    KamiGramUi.notify(ApplicationLoader.applicationContext, text);
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
    }

    /** Что слушается прямо сейчас — строка для центра Sakura. */
    public static String roomsLine() {
        StringBuilder builder = new StringBuilder();
        for (String room : ROOM_STREAMS.keySet()) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(room);
            if (builder.length() > 120) {
                builder.append("…");
                break;
            }
        }
        return builder.length() == 0 ? "нет активных комнат" : builder.toString();
    }
}
