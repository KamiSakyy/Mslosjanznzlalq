package org.telegram.messenger.kamigram;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;

/**
 * KAMIGRAM_FIREBASE_RTDB_R140 — транспорт сообщений вместо MTProto.
 *
 * Точка входа одна: {@link #intercept(int, TLObject, RequestDelegate)}. Она
 * вызывается из ConnectionsManager.sendRequestInternal ДО того, как запрос
 * уйдёт в датацентр Telegram:
 *
 *   messages.sendMessage      -> PUT  rooms/{комната}/m/{id}      (реалтайм)
 *   messages.editMessage      -> PATCH того же узла
 *   messages.deleteMessages   -> узел помечается удалённым
 *   messages.setTyping        -> rooms/{комната}/typing/{uid}
 *   messages.readHistory      -> rooms/{комната}/read/{uid}
 *   account.updateStatus      -> presence/{uid}
 *   updates.getDifference     -> пустой ответ локально (в сеть не идём)
 *   всё остальное             -> режется, если включён «убрать MTProto»
 *
 * Ответ запросу собирается такой же, какой пришёл бы от сервера Telegram
 * (TL_updateShortSentMessage, TL_boolTrue, TL_messages_affectedMessages),
 * поэтому SendMessagesHelper, список чатов, уведомления и галочки работают
 * ровно как в оригинале: интерфейс и поведение Telegram не меняются.
 */
public final class KamiGramFbTransport {

    /**
     * Id сообщений Firebase начинаются отсюда. Реальные id Telegram в этом же
     * диалоге всегда меньше, иначе локальная база перепутала бы два сообщения.
     */
    private static final int MIN_MESSAGE_ID = 1600000000;

    /** Кэш счётчиков комнат, чтобы не читать узел ctr на каждое сообщение. */
    private static final ConcurrentHashMap<String, Integer> COUNTERS = new ConcurrentHashMap<>();
    /** Комнаты, в которых мы уже отметились участником. */
    private static final ConcurrentHashMap<String, Boolean> JOINED = new ConcurrentHashMap<>();
    /** Кэш участников группы/канала: кому писать указатель в личный ящик. */
    private static final ConcurrentHashMap<String, ArrayList<String>> MEMBERS = new ConcurrentHashMap<>();

    private KamiGramFbTransport() {
    }

    private static void log(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: " + message);
        }
    }

    // ================================================================== вход

    /**
     * Перехват MTProto-запроса. true — запрос в сеть Telegram НЕ уходит,
     * ответ уже отдан (или будет отдан) транспортом Firebase.
     */
    public static boolean intercept(final int account, TLObject object, final RequestDelegate onComplete) {
        if (object == null || !KamiGramFirebase.enabled()) {
            return false;
        }
        try {
            if (object instanceof TLRPC.TL_messages_sendMessage) {
                return sendText(account, (TLRPC.TL_messages_sendMessage) object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_editMessage) {
                return editText(account, (TLRPC.TL_messages_editMessage) object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_deleteMessages) {
                return deleteIds(account, (TLRPC.TL_messages_deleteMessages) object, onComplete);
            }
            if (object instanceof TLRPC.TL_channels_deleteMessages) {
                return deleteChannel(account, (TLRPC.TL_channels_deleteMessages) object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_setTyping) {
                return typing(account, (TLRPC.TL_messages_setTyping) object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_readHistory) {
                return readHistory(account, (TLRPC.TL_messages_readHistory) object, onComplete);
            }
            if (object instanceof TLRPC.TL_channels_readHistory) {
                return readChannelHistory(account, (TLRPC.TL_channels_readHistory) object, onComplete);
            }
            if (object instanceof TL_account.updateStatus) {
                return presence(account, (TL_account.updateStatus) object, onComplete);
            }
            /* KAMIGRAM_FIREBASE_MEDIA_R140: фото, видео, голосовые и файлы идут
               base64-кусками прямо в базу реалтайма (Firebase Storage не используется). */
            if (object instanceof TLRPC.TL_upload_saveFilePart
                || object instanceof TLRPC.TL_upload_saveBigFilePart) {
                return KamiGramFbMedia.onUploadPart(object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_sendMedia) {
                return KamiGramFbMedia.sendMedia(account, (TLRPC.TL_messages_sendMedia) object, onComplete);
            }
            if (object instanceof TLRPC.TL_messages_sendMultiMedia) {
                return KamiGramFbMedia.sendMultiMedia(account, (TLRPC.TL_messages_sendMultiMedia) object, onComplete);
            }
            if (object instanceof TLRPC.TL_upload_getFile) {
                /* наш собственный файл: отдаём из записанного на диск медиа */
                if (KamiGramFbMedia.getFile(account, (TLRPC.TL_upload_getFile) object, onComplete)) {
                    return true;
                }
            }
            if (isDifferenceRequest(object)) {
                return answerDifference(account, object, onComplete);
            }
            if (isStateRequest(object)) {
                answer(onComplete, stateResponse(account));
                return true;
            }
            if (!KamiGramFirebase.killMtproto()) {
                return false;
            }
            if (allowed(account, object)) {
                return false;
            }
            deny(object, onComplete);
            return true;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return false;
        }
    }

    /** Что всё-таки пускаем в Telegram: вход, конфиг и push — без них нет аккаунта. */
    public static boolean allowed(int account, TLObject object) {
        try {
            if (!KamiGramFirebase.allowAuth()) {
                /* r141: вход по почте и паролю, номер телефона не используется -
                   поэтому auth.* и всё остальное к серверам Telegram не уходит
                   даже до появления локального профиля. */
                return false;
            }
            if (!UserConfig.getInstance(account).isClientActivated()) {
                // до входа в аккаунт Telegram работает целиком: иначе не залогиниться
                return true;
            }
            String name = object.getClass().getSimpleName();
            if (name.startsWith("TL_auth_") || "updateStatus".equals(name)) {
                return true;
            }
            return name.startsWith("TL_help_")
                || name.startsWith("TL_account_register")
                || name.startsWith("registerDevice")
                || name.startsWith("TL_account_unregister")
                || name.equals("TL_updates_getState")
                || name.equals("TL_account_updateUsername");
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return false;
        }
    }

    private static boolean isDifferenceRequest(TLObject object) {
        String name = object.getClass().getSimpleName();
        return name.contains("getDifference") || name.contains("GetDifference");
    }

    private static boolean isStateRequest(TLObject object) {
        String name = object.getClass().getSimpleName();
        return name.endsWith("getState") || name.endsWith("getDifferenceState");
    }

    // ================================================================== отправка

    /** Текст: пишем узел в базу и отвечаем как сервер Telegram. */
    private static boolean sendText(final int account, final TLRPC.TL_messages_sendMessage request,
                                    final RequestDelegate onComplete) {
        final long dialogId = dialogIdOf(request.peer);
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        if (dialogId == 0 || room == null) {
            deny(request, onComplete);
            return true;
        }
        if (request.schedule_date != 0) {
            // отложенные сообщения живут локально: в реалтайм их не шлём
            answerScheduled(request, onComplete);
            return true;
        }
        final String text = request.message == null ? "" : request.message;
        final int replyTo = request.reply_to != null ? request.reply_to.reply_to_msg_id : 0;
        final boolean silent = request.silent;
        final String entities = entitiesToJson(request.entities);
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                int messageId = 0;
                int date = (int) (System.currentTimeMillis() / 1000L);
                boolean ok = false;
                try {
                    joinRoom(account, room, dialogId);
                    messageId = nextMessageId(account, room, dialogId);
                    if (messageId > 0) {
                        JSONObject node = new JSONObject();
                        node.put("i", messageId);
                        node.put("f", KamiGramFirebase.myUid(account));
                        node.put("u", KamiGramFirebase.myUserId(account));
                        node.put("d", date);
                        node.put("x", text);
                        node.put("k", "text");
                        node.put("r", replyTo);
                        node.put("s", silent);
                        node.put("rid", request.random_id);
                        node.put("v", KamiGramFirebase.PROTOCOL);
                        if (entities != null) {
                            node.put("e", new JSONArray(entities));
                        }
                        ok = KamiGramRtdb.putBlocking(KamiGramFirebase.messagePath(room, messageId), node.toString());
                        if (ok) {
                            KamiGramFirebase.noteWrite();
                            COUNTERS.put(room, messageId);
                            touchInboxes(account, room, dialogId, messageId, date);
                        }
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
                if (ok) {
                    answerSent(onComplete, messageId, date, request.entities);
                    log("сообщение ушло в Firebase: комната " + room + ", id " + messageId);
                } else {
                    answerFailed(onComplete, "Firebase не принял сообщение");
                }
            }
        });
        return true;
    }

    /** Правка текста: тот же узел, поле x и метка времени правки. */
    private static boolean editText(final int account, final TLRPC.TL_messages_editMessage request,
                                    final RequestDelegate onComplete) {
        final long dialogId = dialogIdOf(request.peer);
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        if (dialogId == 0 || room == null || request.id == 0) {
            deny(request, onComplete);
            return true;
        }
        final String text = request.message == null ? "" : request.message;
        final String entities = entitiesToJson(request.entities);
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    JSONObject patch = new JSONObject();
                    patch.put("x", text);
                    patch.put("ed", (int) (System.currentTimeMillis() / 1000L));
                    if (entities != null) {
                        patch.put("e", new JSONArray(entities));
                    } else {
                        patch.put("e", JSONObject.NULL);
                    }
                    ok = KamiGramRtdb.patchBlocking(
                        KamiGramFirebase.messagePath(room, request.id), patch.toString());
                    if (ok) {
                        KamiGramFirebase.noteWrite();
                        KamiGramFbRealtime.applyLocalEdit(account, dialogId, request.id, text,
                            entitiesFromJson(entities), request.entities);
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
                if (ok) {
                    answer(onComplete, emptyUpdates());
                } else {
                    answerFailed(onComplete, "Firebase не принял правку");
                }
            }
        });
        return true;
    }

    private static boolean deleteIds(final int account, final TLRPC.TL_messages_deleteMessages request,
                                     final RequestDelegate onComplete) {
        markDeleted(account, request.id, onComplete);
        return true;
    }

    private static boolean deleteChannel(final int account, final TLRPC.TL_channels_deleteMessages request,
                                         final RequestDelegate onComplete) {
        markDeleted(account, request.id, onComplete);
        return true;
    }

    /** Удаление: узел сообщения помечается, реалтайм убирает его у собеседника. */
    private static void markDeleted(final int account, final ArrayList<Integer> ids, final RequestDelegate onComplete) {
        final ArrayList<Integer> copy = ids == null ? new ArrayList<Integer>() : new ArrayList<>(ids);
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    for (int a = 0; a < copy.size(); a++) {
                        Integer id = copy.get(a);
                        if (id == null || id <= 0) {
                            continue;
                        }
                        String room = KamiGramFbRealtime.roomOfMessage(account, id);
                        if (room == null) {
                            continue;
                        }
                        JSONObject patch = new JSONObject();
                        patch.put("del", 1);
                        patch.put("dt", (int) (System.currentTimeMillis() / 1000L));
                        if (KamiGramRtdb.patchBlocking(KamiGramFirebase.messagePath(room, id), patch.toString())) {
                            ok = true;
                        }
                    }
                    if (ok) {
                        KamiGramFirebase.noteWrite();
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
                answer(onComplete, affectedMessages());
            }
        });
    }

    /** «Печатает…» — узел с меткой времени, собеседник видит то же действие. */
    private static boolean typing(final int account, final TLRPC.TL_messages_setTyping request,
                                  final RequestDelegate onComplete) {
        final long dialogId = dialogIdOf(request.peer);
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        final String action = request.action == null ? "TL_sendMessageTypingAction"
            : request.action.getClass().getSimpleName();
        final boolean cancel = "TL_sendMessageCancelAction".equals(action);
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (dialogId == 0 || room == null) {
                        return;
                    }
                    String path = KamiGramFirebase.roomPath(room) + "/typing/" + KamiGramFirebase.myUid(account);
                    if (cancel) {
                        KamiGramRtdb.removeBlocking(path);
                        return;
                    }
                    JSONObject node = new JSONObject();
                    node.put("a", action);
                    node.put("t", System.currentTimeMillis());
                    if (request.action != null) {
                        node.put("p", request.action.progress);
                    }
                    if (KamiGramRtdb.putBlocking(path, node.toString())) {
                        KamiGramFirebase.noteWrite();
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
        answer(onComplete, boolTrue());
        return true;
    }

    /** Прочитано: максимум прочитанного уходит в комнату, собеседник видит галочки. */
    private static boolean readHistory(final int account, final TLRPC.TL_messages_readHistory request,
                                       final RequestDelegate onComplete) {
        publishRead(account, dialogIdOf(request.peer), request.max_id, onComplete);
        return true;
    }

    private static boolean readChannelHistory(final int account, final TLRPC.TL_channels_readHistory request,
                                              final RequestDelegate onComplete) {
        publishRead(account, request.channel != null ? -request.channel.channel_id : 0, request.max_id, onComplete);
        return true;
    }

    private static void publishRead(final int account, final long dialogId, final int maxId,
                                    final RequestDelegate onComplete) {
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (dialogId != 0 && room != null && maxId > 0) {
                        JSONObject node = new JSONObject();
                        node.put("i", maxId);
                        node.put("t", System.currentTimeMillis() / 1000L);
                        String path = KamiGramFirebase.roomPath(room) + "/read/" + KamiGramFirebase.myUid(account);
                        if (KamiGramRtdb.putBlocking(path, node.toString())) {
                            KamiGramFirebase.noteWrite();
                        }
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
            }
        });
        answer(onComplete, affectedMessages());
    }

    /** «В сети» / «был(а) в сети» — вместо account.updateStatus в Telegram. */
    private static boolean presence(final int account, final TL_account.updateStatus request,
                                    final RequestDelegate onComplete) {
        /* TL_account.updateStatus в этой версии Telegram несёт boolean offline,
           а не объект статуса: онлайн = !offline. */
        final boolean online = !request.offline;
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                KamiGramFirebase.publishPresence(account, online);
            }
        });
        answer(onComplete, boolTrue());
        return true;
    }

    /** Всё, что не относится к переписке, в сеть Telegram не уходит. */
    private static void deny(TLObject object, RequestDelegate onComplete) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB: запрос отрезан (Firebase вместо MTProto) "
                + object.getClass().getSimpleName());
        }
        answer(onComplete, null, error(400, "Firebase Realtime: запрос к серверам Telegram отключён"));
    }

    // ================================================================== ответы

    private static void answer(RequestDelegate onComplete, TLObject response) {
        answer(onComplete, response, (TLRPC.TL_error) null);
    }

    private static void answer(RequestDelegate onComplete, TLObject response, TLRPC.TL_error failure) {
        if (onComplete == null) {
            return;
        }
        try {
            onComplete.run(response, failure);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private static TLRPC.TL_error error(int code, String text) {
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = code;
        error.text = text;
        return error;
    }

    private static TLRPC.TL_boolTrue boolTrue() {
        return new TLRPC.TL_boolTrue();
    }

    /** pts = -1: Telegram не трогает счётчики апдейтов и не просит getDifference. */
    private static TLRPC.TL_messages_affectedMessages affectedMessages() {
        TLRPC.TL_messages_affectedMessages result = new TLRPC.TL_messages_affectedMessages();
        result.pts = -1;
        result.pts_count = 0;
        return result;
    }

    private static TLRPC.TL_updates emptyUpdates() {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = (int) (System.currentTimeMillis() / 1000L);
        updates.seq = 0;
        return updates;
    }

    /** Пустой ответ на getDifference: база реалтайма сама доставляет всё новое. */
    private static boolean answerDifference(int account, TLObject object, RequestDelegate onComplete) {
        String name = object.getClass().getSimpleName();
        if (name.contains("channel") || name.contains("Channel")) {
            TLRPC.TL_updates_channelDifferenceEmpty empty = new TLRPC.TL_updates_channelDifferenceEmpty();
            empty.isFinal = true;
            empty.pts = 1;
            empty.timeout = 60;
            answer(onComplete, empty, (TLRPC.TL_error) null);
        } else {
            TLRPC.TL_updates_differenceEmpty empty = new TLRPC.TL_updates_differenceEmpty();
            empty.date = (int) (System.currentTimeMillis() / 1000L);
            empty.seq = storageSeq(account);
            answer(onComplete, empty, (TLRPC.TL_error) null);
        }
        return true;
    }

    private static TLRPC.TL_updates_state stateResponse(int account) {
        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.date = (int) (System.currentTimeMillis() / 1000L);
        state.pts = storagePts(account);
        state.qts = storageQts(account);
        state.seq = storageSeq(account);
        state.unread_count = 0;
        return state;
    }

    /** Отложенное сообщение: id остаётся локальным, статус — как прислал бы сервер. */
    private static void answerScheduled(TLRPC.TL_messages_sendMessage request, RequestDelegate onComplete) {
        TLRPC.TL_updateShortSentMessage response = new TLRPC.TL_updateShortSentMessage();
        response.id = request.random_id != 0 ? (int) (request.random_id % Integer.MAX_VALUE) : 0;
        response.date = request.schedule_date;
        response.out = true;
        response.pts = -1;
        response.pts_count = 0;
        response.entities = request.entities == null ? new ArrayList<TLRPC.MessageEntity>()
            : new ArrayList<>(request.entities);
        answer(onComplete, response, (TLRPC.TL_error) null);
    }

    /**
     * Ответ на отправку текста — ровно тот объект, которым сервер Telegram
     * отвечает на messages.sendMessage. SendMessagesHelper подменяет им
     * локальный id сообщения, снимает «отправляется» и рисует галочку.
     */
    private static void answerSent(RequestDelegate onComplete, int messageId, int date,
                                   ArrayList<TLRPC.MessageEntity> entities) {
        TLRPC.TL_updateShortSentMessage response = new TLRPC.TL_updateShortSentMessage();
        response.id = messageId;
        response.date = date;
        response.out = true;
        response.flags = 2;
        response.pts = -1;
        response.pts_count = 0;
        response.entities = entities == null ? new ArrayList<TLRPC.MessageEntity>() : new ArrayList<>(entities);
        answer(onComplete, response, (TLRPC.TL_error) null);
    }

    private static void answerFailed(RequestDelegate onComplete, String reason) {
        answer(onComplete, null, error(500, reason));
    }

    // ================================================================== id и комнаты

    /** dialog_id Telegram из InputPeer: личка > 0, группа/канал < 0. */
    public static long dialogIdOf(TLRPC.InputPeer peer) {
        if (peer == null) {
            return 0L;
        }
        if (peer.user_id != 0) {
            return peer.user_id;
        }
        if (peer.chat_id != 0) {
            return -peer.chat_id;
        }
        if (peer.channel_id != 0) {
            return -peer.channel_id;
        }
        return 0L;
    }

    /**
     * Следующий id сообщения в комнате. Счётчик растёт условной записью
     * (ETag / if-match), поэтому два клиента не займут один id. Если база
     * не отдаёт ETag, работает страховка: занятый id просто пропускается.
     */
    static int nextMessageId(int account, String room, long dialogId) {
        String path = KamiGramFirebase.roomPath(room) + "/ctr";
        Integer cached = COUNTERS.get(room);
        int floor = Math.max(MIN_MESSAGE_ID, cached == null ? 0 : cached);
        floor = Math.max(floor, localTopMessage(account, dialogId));
        for (int attempt = 0; attempt < 6; attempt++) {
            KamiGramRtdb.Tagged tagged = KamiGramRtdb.getBlockingWithEtag(path);
            if (!tagged.ok) {
                break;
            }
            int current = KamiGramRtdb.intOf(tagged.body, 0);
            if (current < floor) {
                current = floor;
            }
            int next = current + 1;
            if (next <= 0 || next >= Integer.MAX_VALUE - 1) {
                break;
            }
            if (tagged.etag != null && tagged.etag.length() > 0) {
                if (KamiGramRtdb.putBlockingWithEtag(path, Integer.toString(next), tagged.etag)) {
                    COUNTERS.put(room, next);
                    return next;
                }
                continue;
            }
            // ETag недоступен: не занимаем id, если под ним уже лежит сообщение
            String existing = KamiGramRtdb.getBlocking(KamiGramFirebase.messagePath(room, next));
            if (existing != null && !"null".equals(existing.trim())) {
                floor = next;
                continue;
            }
            if (KamiGramRtdb.putBlocking(path, Integer.toString(next))) {
                COUNTERS.put(room, next);
                return next;
            }
        }
        // крайний случай: id из времени, он тоже уникален в пределах комнаты
        int fallback = (int) (System.currentTimeMillis() / 1000L % 400000000L) + MIN_MESSAGE_ID;
        COUNTERS.put(room, fallback);
        return fallback;
    }

    /** Участник комнаты и метаданные: пишутся один раз на комнату. */
    static void joinRoom(int account, String room, long dialogId) {
        if (Boolean.TRUE.equals(JOINED.get(room))) {
            return;
        }
        try {
            String base = KamiGramFirebase.roomPath(room);
            JSONObject meta = new JSONObject();
            meta.put("k", room.startsWith("dm_") ? "dm" : room.startsWith("c_") ? "channel" : "chat");
            meta.put("d", dialogId);
            meta.put("v", KamiGramFirebase.PROTOCOL);
            meta.put("t", System.currentTimeMillis() / 1000L);
            KamiGramRtdb.patchBlocking(base + "/meta", meta.toString());
            JSONObject member = new JSONObject();
            member.put("u", KamiGramFirebase.myUserId(account));
            member.put("t", System.currentTimeMillis() / 1000L);
            KamiGramRtdb.putBlocking(base + "/members/" + KamiGramFirebase.myUid(account), member.toString());
            String body = KamiGramRtdb.getBlocking(base + "/members");
            JSONObject members = KamiGramRtdb.objectOf(body);
            if (members != null) {
                ArrayList<String> list = new ArrayList<>();
                java.util.Iterator<String> keys = members.keys();
                while (keys.hasNext()) {
                    list.add(keys.next());
                }
                MEMBERS.put(room, list);
            }
            JOINED.put(room, Boolean.TRUE);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    /**
     * Указатели в личных ящиках: по ним собеседник узнаёт о комнате и
     * поднимает на неё реалтайм-поток. Личка — второму участнику,
     * группа/канал — всем известным участникам.
     */
    static void touchInboxes(int account, String room, long dialogId, int messageId, int date) {
        try {
            ArrayList<String> targets = new ArrayList<>();
            String me = KamiGramFirebase.myUid(account);
            targets.add(me);
            if (room.startsWith("dm_") && dialogId > 0) {
                targets.add(KamiGramFirebase.uidOfUser(dialogId));
            } else {
                ArrayList<String> members = MEMBERS.get(room);
                if (members != null) {
                    targets.addAll(members);
                }
            }
            JSONObject pointer = new JSONObject();
            pointer.put("i", messageId);
            pointer.put("t", date);
            pointer.put("d", dialogId);
            pointer.put("f", me);
            String json = pointer.toString();
            for (int a = 0; a < targets.size(); a++) {
                String uid = targets.get(a);
                if (TextUtils.isEmpty(uid)) {
                    continue;
                }
                KamiGramRtdb.putBlocking(KamiGramFirebase.ROOT_INBOX + "/" + uid + "/" + room, json);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    // ================================================================== форматирование

    /**
     * Форматирование текста (жирный, курсив, ссылки, код) переживает перелёт
     * через базу: сущности Telegram раскладываются в компактный JSON.
     */
    public static String entitiesToJson(ArrayList<TLRPC.MessageEntity> entities) {
        if (entities == null || entities.isEmpty()) {
            return null;
        }
        try {
            JSONArray array = new JSONArray();
            for (int a = 0; a < entities.size(); a++) {
                TLRPC.MessageEntity entity = entities.get(a);
                if (entity == null) {
                    continue;
                }
                JSONObject item = new JSONObject();
                item.put("t", entity.getClass().getSimpleName());
                item.put("o", entity.offset);
                item.put("l", entity.length);
                if (entity.url != null) {
                    item.put("u", entity.url);
                }
                if (entity.language != null) {
                    item.put("g", entity.language);
                }
                array.put(item);
            }
            return array.length() == 0 ? null : array.toString();
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    public static ArrayList<TLRPC.MessageEntity> entitiesFromJson(String json) {
        ArrayList<TLRPC.MessageEntity> result = new ArrayList<>();
        if (json == null) {
            return result;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int a = 0; a < array.length(); a++) {
                JSONObject item = array.optJSONObject(a);
                if (item == null) {
                    continue;
                }
                TLRPC.MessageEntity entity = entityOfType(item.optString("t", ""));
                if (entity == null) {
                    continue;
                }
                entity.offset = item.optInt("o", 0);
                entity.length = item.optInt("l", 0);
                entity.url = item.optString("u", null);
                entity.language = item.optString("g", null);
                result.add(entity);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        return result;
    }

    private static TLRPC.MessageEntity entityOfType(String type) {
        if (type == null) {
            return null;
        }
        if ("TL_messageEntityBold".equals(type)) {
            return new TLRPC.TL_messageEntityBold();
        }
        if ("TL_messageEntityItalic".equals(type)) {
            return new TLRPC.TL_messageEntityItalic();
        }
        if ("TL_messageEntityUnderline".equals(type)) {
            return new TLRPC.TL_messageEntityUnderline();
        }
        if ("TL_messageEntityStrike".equals(type)) {
            return new TLRPC.TL_messageEntityStrike();
        }
        if ("TL_messageEntityCode".equals(type)) {
            return new TLRPC.TL_messageEntityCode();
        }
        if ("TL_messageEntityPre".equals(type)) {
            return new TLRPC.TL_messageEntityPre();
        }
        if ("TL_messageEntityBlockquote".equals(type)) {
            return new TLRPC.TL_messageEntityBlockquote();
        }
        if ("TL_messageEntitySpoiler".equals(type)) {
            return new TLRPC.TL_messageEntitySpoiler();
        }
        if ("TL_messageEntityUrl".equals(type)) {
            return new TLRPC.TL_messageEntityUrl();
        }
        if ("TL_messageEntityTextUrl".equals(type)) {
            return new TLRPC.TL_messageEntityTextUrl();
        }
        if ("TL_messageEntityEmail".equals(type)) {
            return new TLRPC.TL_messageEntityEmail();
        }
        if ("TL_messageEntityPhone".equals(type)) {
            return new TLRPC.TL_messageEntityPhone();
        }
        if ("TL_messageEntityMention".equals(type)) {
            return new TLRPC.TL_messageEntityMention();
        }
        if ("TL_messageEntityHashtag".equals(type)) {
            return new TLRPC.TL_messageEntityHashtag();
        }
        if ("TL_messageEntityCashtag".equals(type)) {
            return new TLRPC.TL_messageEntityCashtag();
        }
        if ("TL_messageEntityBotCommand".equals(type)) {
            return new TLRPC.TL_messageEntityBotCommand();
        }
        return null;
    }

    // ================================================================== счётчики базы

    static int storagePts(int account) {
        try {
            return MessagesStorage.getInstance(account).getLastPtsValue();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    static int storageQts(int account) {
        try {
            return MessagesStorage.getInstance(account).getLastQtsValue();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    static int storageSeq(int account) {
        try {
            return MessagesStorage.getInstance(account).getLastSeqValue();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    static int storageDate(int account) {
        try {
            return MessagesStorage.getInstance(account).getLastDateValue();
        } catch (Throwable throwable) {
            return (int) (System.currentTimeMillis() / 1000L);
        }
    }

    /** Верхнее сообщение диалога — чтобы счётчик комнаты не залез в историю Telegram. */
    static int localTopMessage(int account, long dialogId) {
        try {
            TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(dialogId);
            return dialog == null ? 0 : dialog.top_message;
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /** Счётчик комнаты известен локально — реалтайм не читает ctr лишний раз. */
    static void noteCounter(String room, int messageId) {
        if (room == null || messageId <= 0) {
            return;
        }
        Integer known = COUNTERS.get(room);
        if (known == null || known < messageId) {
            COUNTERS.put(room, messageId);
        }
    }
}
