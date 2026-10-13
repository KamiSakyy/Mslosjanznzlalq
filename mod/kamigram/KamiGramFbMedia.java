/*
 * KAMIGRAM_FIREBASE_MEDIA_R140 - ФОТО, ВИДЕО, ГОЛОСОВЫЕ И ФАЙЛЫ ЧЕРЕЗ FIREBASE RTDB.
 *
 * Firebase Storage НЕ ИСПОЛЬЗУЕТСЯ ВООБЩЕ: байты уходят в саму базу реалтайма
 * кусками в base64 (лимит одной записи RTDB - 10 МБ, поэтому режем):
 *
 *   media/{mediaId}/i.json      {"t":"photo","n":"IMG_1.jpg","s":812345,"m":"image/jpeg",
 *                                "w":1080,"h":1920,"d":0,"c":2,"o":"u123","v":1}
 *   media/{mediaId}/c/0.json    "<base64 первого куска>"
 *   media/{mediaId}/c/1.json    "<base64 второго куска>"
 *
 * Исходящее:
 *   1. Telegram режет файл на части и шлёт upload.saveFilePart / saveBigFilePart -
 *      части НЕ уходят в MTProto, они копятся в памяти и сразу получают TL_boolTrue,
 *      так что штатный прогресс отправки в интерфейсе продолжает работать;
 *   2. messages.sendMedia / sendMultiMedia - из накопленных частей собирается файл,
 *      кладётся в RTDB, пишется узел сообщения (поле md = mediaId) и отправителю
 *      приходит TL_updateShortSentMessage с новым id: SendMessagesHelper сам меняет
 *      local_id на id, снимает «отправляется» и рисует галочку.
 *
 * Входящее:
 *   3. у узла сообщения есть md - куски читаются, base64 раскрывается, файл кладётся
 *      ровно туда, куда смотрит Telegram (FileLoader.getPathToAttach), и в сообщение
 *      подставляется настоящий TL_photo / TL_document. Дальше интерфейс Telegram
 *      работает как обычно: файл уже на диске, загрузка не требуется;
 *   4. на всякий случай upload.getFile для наших id отдаётся из локального файла.
 *
 * Дизайн и поведение Telegram не меняются: меняются только пути доставки байтов.
 */
package org.telegram.messenger.kamigram;

import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class KamiGramFbMedia {

    /** Вид медиа в узле сообщения и в info-узле. */
    public static final String KIND_PHOTO = "photo";
    public static final String KIND_VIDEO = "video";
    public static final String KIND_AUDIO = "audio";
    public static final String KIND_VOICE = "voice";
    public static final String KIND_FILE = "file";

    /** Размер одного куска в байтах до base64 (после base64 ~1 МБ на запись). */
    private static final int RAW_CHUNK = 768 * 1024;
    /** Жёсткий потолок одного файла в RTDB (по умолчанию, см. fb_media_max_mb). */
    private static final int DEFAULT_MAX_MB = 16;
    /** Сколько частей загрузки держим в памяти одновременно. */
    private static final int MAX_BUFFERED_FILES = 4;
    /** Часть старше этого - мусор (отправка сорвалась). */
    private static final long BUFFER_TTL_MS = 10 * 60 * 1000L;

    /** Накопленные части upload.saveFilePart по file_id. */
    private static final ConcurrentHashMap<Long, PartBuffer> BUFFERS = new ConcurrentHashMap<>();
    /** Наш mediaId -> локальный файл (для upload.getFile и повторных обращений). */
    private static final ConcurrentHashMap<Long, String> LOCAL_FILES = new ConcurrentHashMap<>();
    /** Ключ конфига: mediaId -> путь к скачанному файлу. */
    private static final String KEY_LOCAL = "fb_media_local_";
    private static final AtomicLong MEDIA_SEQUENCE = new AtomicLong(0L);
    private static long lastToast = 0L;

    private KamiGramFbMedia() {
    }

    private static void log(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("KamiGram/FB-media: " + message);
        }
    }

    private static int maxBytes() {
        int mb = KamiGramConfig.intValue("fb_media_max_mb", DEFAULT_MAX_MB);
        if (mb < 1) {
            mb = DEFAULT_MAX_MB;
        }
        return mb * 1024 * 1024;
    }

    // ================================================================== исходящее

    /**
     * upload.saveFilePart / saveBigFilePart: часть файла копится в памяти и сразу
     * подтверждается, будто её принял сервер. В MTProto она не уходит.
     */
    public static boolean onUploadPart(TLObject object, RequestDelegate onComplete) {
        try {
            long fileId;
            int filePart;
            int totalParts;
            byte[] bytes;
            if (object instanceof TLRPC.TL_upload_saveFilePart) {
                TLRPC.TL_upload_saveFilePart part = (TLRPC.TL_upload_saveFilePart) object;
                fileId = part.file_id;
                filePart = part.file_part;
                totalParts = 0;
                bytes = toBytes(part.bytes);
            } else if (object instanceof TLRPC.TL_upload_saveBigFilePart) {
                TLRPC.TL_upload_saveBigFilePart part = (TLRPC.TL_upload_saveBigFilePart) object;
                fileId = part.file_id;
                filePart = part.file_part;
                /* у потоковой загрузки Telegram присылает -1: частей заранее не знает */
                totalParts = part.file_total_parts;
                bytes = toBytes(part.bytes);
            } else {
                return false;
            }
            if (bytes == null) {
                bytes = new byte[0];
            }
            PartBuffer buffer = BUFFERS.get(fileId);
            if (buffer == null) {
                dropStale();
                if (BUFFERS.size() >= MAX_BUFFERED_FILES) {
                    dropOldest();
                }
                buffer = new PartBuffer(fileId);
                BUFFERS.put(fileId, buffer);
            }
            buffer.put(filePart, bytes, totalParts);
            buffer.touch();
            if (buffer.size > maxBytes()) {
                BUFFERS.remove(fileId);
                toast("Файл больше " + maxBytes() / (1024 * 1024) + " МБ - через RTDB не отправляется");
                answer(onComplete, null, error(400, "Firebase Realtime: файл слишком большой для базы"));
                return true;
            }
            answer(onComplete, new TLRPC.TL_boolTrue());
            return true;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return false;
        }
    }

    /** messages.sendMedia: собрать файл из частей, положить в RTDB, ответить как сервер. */
    public static boolean sendMedia(final int account, final TLRPC.TL_messages_sendMedia request,
                                    final RequestDelegate onComplete) {
        final MediaSource source = describe(request.media);
        if (source == null) {
            toast("Это медиа через Firebase Realtime не отправляется");
            answer(onComplete, null, error(400, "Firebase Realtime: неподдерживаемое медиа"));
            return true;
        }
        source.bytes = take(request.media);
        if (source.bytes == null || source.bytes.length == 0) {
            toast("Файл не найден среди загруженных частей");
            answer(onComplete, null, error(400, "Firebase Realtime: нет данных файла"));
            return true;
        }
        if (source.bytes.length > maxBytes()) {
            toast("Файл больше " + maxBytes() / (1024 * 1024) + " МБ - через RTDB не отправляется");
            answer(onComplete, null, error(400, "Firebase Realtime: файл слишком большой"));
            return true;
        }
        final long dialogId = KamiGramFbTransport.dialogIdOf(request.peer);
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        if (dialogId == 0 || room == null) {
            answer(onComplete, null, error(400, "Firebase Realtime: неизвестный диалог"));
            return true;
        }
        if (request.schedule_date != 0) {
            int localId = request.random_id != 0 ? (int) (request.random_id % Integer.MAX_VALUE) : 0;
            answerSent(onComplete, localId, request.schedule_date, request.entities);
            return true;
        }
        final String caption = request.message == null ? "" : request.message;
        final int replyTo = request.reply_to != null ? request.reply_to.reply_to_msg_id : 0;
        final boolean silent = request.silent;
        final String entities = KamiGramFbTransport.entitiesToJson(request.entities);
        final long randomId = request.random_id;
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                int messageId = 0;
                int date = (int) (System.currentTimeMillis() / 1000L);
                String mediaId = null;
                boolean ok = false;
                try {
                    KamiGramFbTransport.joinRoom(account, room, dialogId);
                    messageId = KamiGramFbTransport.nextMessageId(account, room, dialogId);
                    if (messageId > 0) {
                        mediaId = publish(source);
                        ok = mediaId != null;
                        if (ok) {
                            JSONObject node = new JSONObject();
                            node.put("i", messageId);
                            node.put("f", KamiGramFirebase.myUid(account));
                            node.put("u", KamiGramFirebase.myUserId(account));
                            node.put("d", date);
                            node.put("x", caption);
                            node.put("k", source.kind);
                            node.put("r", replyTo);
                            node.put("s", silent);
                            node.put("rid", randomId);
                            node.put("v", KamiGramFirebase.PROTOCOL);
                            node.put("md", mediaId);
                            if (entities != null) {
                                node.put("e", new org.json.JSONArray(entities));
                            }
                            ok = KamiGramRtdb.putBlocking(KamiGramFirebase.messagePath(room, messageId), node.toString());
                            if (ok) {
                                KamiGramFirebase.noteWrite();
                                KamiGramFbTransport.noteCounter(room, messageId);
                                KamiGramFbTransport.touchInboxes(account, room, dialogId, messageId, date);
                            }
                        }
                    }
                } catch (Throwable throwable) {
                    KamiGramLog.e(throwable);
                }
                if (ok) {
                    answerSent(onComplete, messageId, date, request.entities);
                    log("медиа ушло в Firebase: комната " + room + ", id " + messageId
                            + ", " + source.bytes.length + " байт, mediaId " + mediaId);
                } else {
                    answer(onComplete, null, error(500, "Firebase не принял медиа"));
                }
            }
        });
        return true;
    }

    /** messages.sendMultiMedia: альбом - каждое медиа своим сообщением, ответ как у сервера. */
    public static boolean sendMultiMedia(final int account, final TLRPC.TL_messages_sendMultiMedia request,
                                         final RequestDelegate onComplete) {
        final ArrayList<TLRPC.TL_inputSingleMedia> items = request.multi_media;
        if (items == null || items.isEmpty()) {
            answer(onComplete, null, error(400, "Firebase Realtime: пустой альбом"));
            return true;
        }
        final long dialogId = KamiGramFbTransport.dialogIdOf(request.peer);
        final String room = KamiGramFirebase.roomFor(account, dialogId);
        if (dialogId == 0 || room == null) {
            answer(onComplete, null, error(400, "Firebase Realtime: неизвестный диалог"));
            return true;
        }
        KamiGramRtdb.post(new Runnable() {
            @Override
            public void run() {
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                updates.date = (int) (System.currentTimeMillis() / 1000L);
                updates.seq = 0;
                int done = 0;
                for (int i = 0; i < items.size(); i++) {
                    TLRPC.TL_inputSingleMedia item = items.get(i);
                    TLRPC.TL_messages_sendMedia single = new TLRPC.TL_messages_sendMedia();
                    single.peer = request.peer;
                    single.media = item.media;
                    single.message = item.message;
                    single.random_id = item.random_id;
                    single.entities = item.entities;
                    single.silent = request.silent;
                    single.reply_to = request.reply_to;
                    int sentId = sendMediaBlocking(account, single, room, dialogId);
                    if (sentId > 0) {
                        TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
                        id.random_id = item.random_id;
                        id.id = sentId;
                        updates.updates.add(id);
                        /* Telegram сверяет альбом по двум спискам: random_id -> id и
                           id -> сообщение. Без второго кадра альбом считается
                           неотправленным, поэтому добавляем и само сообщение. */
                        addAlbumMessage(account, updates, dialogId, sentId,
                                item.message == null ? "" : item.message);
                        done++;
                    }
                }
                if (done > 0) {
                    answer(onComplete, updates);
                } else {
                    answer(onComplete, null, error(500, "Firebase не принял альбом"));
                }
            }
        });
        return true;
    }

    /**
     * Синхронная отправка одного медиа из альбома (мы уже в фоновом потоке RTDB).
     * Возвращает id сообщения в базе или 0, если медиа не ушло.
     */
    private static int sendMediaBlocking(int account, TLRPC.TL_messages_sendMedia request,
                                         String room, long dialogId) {
        try {
            MediaSource source = describe(request.media);
            if (source == null) {
                return 0;
            }
            source.bytes = take(request.media);
            if (source.bytes == null || source.bytes.length == 0 || source.bytes.length > maxBytes()) {
                return 0;
            }
            int messageId = KamiGramFbTransport.nextMessageId(account, room, dialogId);
            if (messageId <= 0) {
                return 0;
            }
            String mediaId = publish(source);
            if (mediaId == null) {
                return 0;
            }
            int date = (int) (System.currentTimeMillis() / 1000L);
            JSONObject node = new JSONObject();
            node.put("i", messageId);
            node.put("f", KamiGramFirebase.myUid(account));
            node.put("u", KamiGramFirebase.myUserId(account));
            node.put("d", date);
            node.put("x", request.message == null ? "" : request.message);
            node.put("k", source.kind);
            node.put("r", request.reply_to != null ? request.reply_to.reply_to_msg_id : 0);
            node.put("s", request.silent);
            node.put("rid", request.random_id);
            node.put("v", KamiGramFirebase.PROTOCOL);
            node.put("md", mediaId);
            if (!KamiGramRtdb.putBlocking(KamiGramFirebase.messagePath(room, messageId), node.toString())) {
                return 0;
            }
            KamiGramFirebase.noteWrite();
            KamiGramFbTransport.noteCounter(room, messageId);
            KamiGramFbTransport.touchInboxes(account, room, dialogId, messageId, date);
            return messageId;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return 0;
        }
    }

    /** Кадр альбома для ответа: то же, что сервер кладёт в updateNewMessage. */
    private static void addAlbumMessage(int account, TLRPC.TL_updates updates, long dialogId,
                                        int messageId, String caption) {
        try {
            TLRPC.TL_message message = new TLRPC.TL_message();
            message.id = messageId;
            message.date = (int) (System.currentTimeMillis() / 1000L);
            message.dialog_id = dialogId;
            message.out = true;
            message.unread = false;
            message.mentioned = false;
            message.media_unread = false;
            message.message = caption;
            message.params = new java.util.HashMap<>();
            message.from_id = new TLRPC.TL_peerUser();
            message.from_id.user_id = KamiGramFirebase.myUserId(account);
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            if (dialogId > 0) {
                message.peer_id = new TLRPC.TL_peerUser();
                message.peer_id.user_id = dialogId;
            } else if (KamiGramFirebase.isChannelDialog(account, dialogId)) {
                message.peer_id = new TLRPC.TL_peerChannel();
                message.peer_id.channel_id = -dialogId;
            } else {
                message.peer_id = new TLRPC.TL_peerChat();
                message.peer_id.chat_id = -dialogId;
            }
            if (message.peer_id instanceof TLRPC.TL_peerChannel) {
                TL_update.TL_updateNewChannelMessage update = new TL_update.TL_updateNewChannelMessage();
                update.message = message;
                update.pts = 0;
                update.pts_count = 1;
                updates.updates.add(update);
            } else {
                TL_update.TL_updateNewMessage update = new TL_update.TL_updateNewMessage();
                update.message = message;
                update.pts = 0;
                update.pts_count = 1;
                updates.updates.add(update);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    // ================================================================== входящее

    /**
     * У входящего узла сообщения есть md: читаем куски из RTDB, кладём файл туда,
     * куда смотрит FileLoader, и подставляем настоящий TL_photo / TL_document.
     * Вызывается из фонового потока реалтайма - блокирующие чтения допустимы.
     */
    public static void applyIncoming(int account, String mediaId, TLRPC.TL_message message) {
        if (TextUtils.isEmpty(mediaId) || message == null) {
            return;
        }
        try {
            JSONObject info = KamiGramRtdb.objectOf(KamiGramRtdb.getBlocking(mediaPath(mediaId) + "/i"));
            if (info == null) {
                log("инфо медиа не найдено: " + mediaId);
                return;
            }
            byte[] data = readChunks(mediaId, info);
            if (data == null || data.length == 0) {
                log("медиа пустое: " + mediaId);
                return;
            }
            String kind = info.optString("t", KIND_FILE);
            if (KIND_PHOTO.equals(kind)) {
                applyPhoto(account, mediaId, message, info, data);
            } else {
                applyDocument(account, mediaId, message, info, data, kind);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private static void applyPhoto(int account, String mediaId, TLRPC.TL_message message,
                                   JSONObject info, byte[] data) {
        long hash = stableHash(mediaId);
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = hash;
        photo.access_hash = stableHash(mediaId + "#a");
        photo.date = message.date > 0 ? message.date : (int) (System.currentTimeMillis() / 1000L);
        photo.dc_id = 1;
        photo.file_reference = new byte[0];
        photo.has_stickers = false;

        TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
        size.type = "c";
        size.w = info.optInt("w", 0);
        size.h = info.optInt("h", 0);
        size.size = data.length;
        TLRPC.TL_fileLocation_layer97 location = new TLRPC.TL_fileLocation_layer97();
        location.dc_id = 1;
        location.volume_id = hash;
        location.local_id = (int) (hash & 0x7fffffffL);
        location.secret = 0L;
        size.location = location;
        photo.sizes.add(size);

        message.media = new TLRPC.TL_messageMediaPhoto();
        message.media.photo = photo;
        message.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        File written = writeToTelegramCache(account, size, data);
        if (written != null) {
            rememberLocal(hash, written.getAbsolutePath());
        }
    }

    private static void applyDocument(int account, String mediaId, TLRPC.TL_message message,
                                      JSONObject info, byte[] data, String kind) {
        long hash = stableHash(mediaId);
        String name = info.optString("n", "file");
        String mime = info.optString("m", "application/octet-stream");
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = hash;
        document.access_hash = stableHash(mediaId + "#a");
        document.date = message.date > 0 ? message.date : (int) (System.currentTimeMillis() / 1000L);
        document.dc_id = 1;
        document.mime_type = mime;
        document.size = data.length;
        document.file_name = name;
        document.file_reference = new byte[0];
        document.key = new byte[0];
        document.iv = new byte[0];
        document.version = 0;

        TLRPC.TL_documentAttributeFilename fileName = new TLRPC.TL_documentAttributeFilename();
        fileName.file_name = name;
        document.attributes.add(fileName);
        int width = info.optInt("w", 0);
        int height = info.optInt("h", 0);
        double duration = info.optDouble("dur", 0d);
        if (KIND_VIDEO.equals(kind) || info.optBoolean("vd", false)) {
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.duration = duration;
            video.w = width;
            video.h = height;
            video.round_message = info.optBoolean("rd", false);
            video.supports_streaming = true;
            document.attributes.add(video);
        } else if (KIND_AUDIO.equals(kind) || KIND_VOICE.equals(kind)) {
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.duration = duration;
            audio.voice = KIND_VOICE.equals(kind);
            audio.title = info.optString("ti", "");
            audio.performer = info.optString("pe", "");
            document.attributes.add(audio);
        } else if (width > 0 && height > 0) {
            TLRPC.TL_documentAttributeImageSize imageSize = new TLRPC.TL_documentAttributeImageSize();
            imageSize.w = width;
            imageSize.h = height;
            document.attributes.add(imageSize);
        }

        message.media = new TLRPC.TL_messageMediaDocument();
        message.media.document = document;
        message.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        File written = writeToTelegramCache(account, document, data);
        if (written != null) {
            rememberLocal(hash, written.getAbsolutePath());
        }
    }

    /**
     * Кладём байты туда, откуда Telegram сам возьмёт их для показа: путь считает
     * FileLoader, поэтому имена совпадают с его ожиданиями и докачка не нужна.
     */
    private static File writeToTelegramCache(int account, TLObject attach, byte[] data) {
        File file = null;
        OutputStream out = null;
        try {
            file = FileLoader.getInstance(account).getPathToAttach(attach);
            if (file == null) {
                return null;
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            out = new FileOutputStream(file);
            out.write(data);
            out.flush();
            log("файл медиа записан: " + file.getAbsolutePath() + " (" + data.length + " байт)");
            return file;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            if (file != null) {
                try {
                    file.delete();
                } catch (Throwable ignore) {
                }
            }
            return null;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** upload.getFile для наших фото/документов: отдаём из уже записанного файла. */
    public static boolean getFile(int account, TLRPC.TL_upload_getFile request, RequestDelegate onComplete) {
        try {
            if (request == null || request.location == null) {
                return false;
            }
            long id = request.location.id;
            if (id == 0) {
                return false;
            }
            String path = localPath(id);
            if (path == null) {
                return false;
            }
            File file = new File(path);
            if (!file.exists()) {
                return false;
            }
            long offset = Math.max(0L, request.offset);
            int limit = request.limit > 0 ? request.limit : 512 * 1024;
            byte[] chunk = readRange(file, offset, limit);
            if (chunk == null || chunk.length == 0) {
                return false;
            }
            TLRPC.TL_upload_file answer = new TLRPC.TL_upload_file();
            answer.type = storageType(request.location instanceof TLRPC.TL_inputDocumentFileLocation
                    ? mimeOf(path) : "image/jpeg");
            answer.mtime = (int) (file.lastModified() / 1000L);
            answer.bytes = toBuffer(chunk);
            answer(onComplete, answer);
            return true;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return false;
        }
    }

    // ================================================================== запись в RTDB

    /** info + куски base64. Возвращает mediaId или null при ошибке. */
    private static String publish(MediaSource source) {
        String mediaId = newMediaId();
        try {
            int chunks = (source.bytes.length + RAW_CHUNK - 1) / RAW_CHUNK;
            if (chunks < 1) {
                chunks = 1;
            }
            if (source.width <= 0 || source.height <= 0) {
                measure(source);
            }
            JSONObject info = new JSONObject();
            info.put("t", source.kind);
            info.put("n", source.name);
            info.put("s", source.bytes.length);
            info.put("m", source.mime);
            info.put("w", source.width);
            info.put("h", source.height);
            info.put("dur", source.duration);
            info.put("vd", source.video);
            info.put("rd", source.round);
            info.put("ti", source.title);
            info.put("pe", source.performer);
            info.put("c", chunks);
            info.put("o", KamiGramFbAuth.uid());
            info.put("v", KamiGramFirebase.PROTOCOL);
            if (!KamiGramRtdb.putBlocking(mediaPath(mediaId) + "/i", info.toString())) {
                return null;
            }
            int sent = 0;
            for (int i = 0; i < chunks; i++) {
                int from = i * RAW_CHUNK;
                int to = Math.min(source.bytes.length, from + RAW_CHUNK);
                byte[] piece = Arrays.copyOfRange(source.bytes, from, to);
                String base64 = Base64.encodeToString(piece, Base64.NO_WRAP);
                if (!KamiGramRtdb.putBlocking(mediaPath(mediaId) + "/c/" + i,
                        JSONObject.quote(base64))) {
                    return null;
                }
                sent++;
            }
            KamiGramFirebase.noteWrite();
            log("медиа записано в RTDB: " + mediaId + ", кусков " + sent + " из " + chunks);
            return mediaId;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    /**
     * Размеры картинки: у upload.saveFilePart их нет, а Telegram рисует пузырь
     * по w/h - поэтому читаем заголовок изображения, не декодируя его целиком.
     */
    private static void measure(MediaSource source) {
        if (source == null || source.bytes == null || source.bytes.length == 0) {
            return;
        }
        try {
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(source.bytes, 0, source.bytes.length, options);
            if (options.outWidth > 0 && options.outHeight > 0) {
                source.width = options.outWidth;
                source.height = options.outHeight;
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private static byte[] readChunks(String mediaId, JSONObject info) {
        try {
            int chunks = info.optInt("c", 0);
            int total = info.optInt("s", 0);
            if (chunks <= 0) {
                return null;
            }
            byte[] data = total > 0 ? new byte[total] : null;
            ArrayList<byte[]> pieces = new ArrayList<>();
            int filled = 0;
            for (int i = 0; i < chunks; i++) {
                String raw = KamiGramRtdb.getBlocking(mediaPath(mediaId) + "/c/" + i);
                String base64 = KamiGramRtdb.stringOf(raw);
                if (TextUtils.isEmpty(base64)) {
                    return null;
                }
                byte[] piece = Base64.decode(base64, Base64.NO_WRAP);
                if (data != null && filled + piece.length <= data.length) {
                    System.arraycopy(piece, 0, data, filled, piece.length);
                    filled += piece.length;
                } else {
                    pieces.add(piece);
                }
            }
            if (data != null && filled == data.length) {
                return data;
            }
            int size = 0;
            for (int i = 0; i < pieces.size(); i++) {
                size += pieces.get(i).length;
            }
            byte[] joined = new byte[size];
            int pos = 0;
            for (int i = 0; i < pieces.size(); i++) {
                byte[] piece = pieces.get(i);
                System.arraycopy(piece, 0, joined, pos, piece.length);
                pos += piece.length;
            }
            return joined.length > 0 ? joined : null;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    public static String mediaPath(String mediaId) {
        return "media/" + mediaId;
    }

    private static String newMediaId() {
        long random = System.currentTimeMillis() * 1000L + MEDIA_SEQUENCE.incrementAndGet();
        return "m" + Long.toHexString(random) + Long.toHexString((long) (Math.random() * 0xffffL));
    }

    // ================================================================== разбор запроса

    private static final class MediaSource {
        String kind = KIND_FILE;
        String name = "file";
        String mime = "application/octet-stream";
        int width;
        int height;
        double duration;
        boolean video;
        boolean round;
        String title = "";
        String performer = "";
        long fileId;
        byte[] bytes;
    }

    /** Что именно отправляет Telegram: загруженное фото, видео, голос или файл. */
    private static MediaSource describe(TLRPC.InputMedia media) {
        if (media instanceof TLRPC.TL_inputMediaUploadedPhoto) {
            TLRPC.TL_inputMediaUploadedPhoto uploaded = (TLRPC.TL_inputMediaUploadedPhoto) media;
            MediaSource source = new MediaSource();
            source.kind = KIND_PHOTO;
            source.mime = mimeOf(uploaded.file != null ? uploaded.file.name : "");
            if (uploaded.file != null) {
                source.name = TextUtils.isEmpty(uploaded.file.name) ? "photo.jpg" : uploaded.file.name;
                source.fileId = uploaded.file.id;
            }
            return source;
        }
        if (media instanceof TLRPC.TL_inputMediaUploadedDocument) {
            TLRPC.TL_inputMediaUploadedDocument uploaded = (TLRPC.TL_inputMediaUploadedDocument) media;
            MediaSource source = new MediaSource();
            source.kind = KIND_FILE;
            if (uploaded.file != null) {
                source.name = TextUtils.isEmpty(uploaded.file.name) ? "file" : uploaded.file.name;
                source.fileId = uploaded.file.id;
            }
            source.mime = TextUtils.isEmpty(uploaded.mime_type) ? mimeOf(source.name) : uploaded.mime_type;
            if (uploaded.attributes != null) {
                for (int i = 0; i < uploaded.attributes.size(); i++) {
                    TLRPC.DocumentAttribute attribute = uploaded.attributes.get(i);
                    if (attribute instanceof TLRPC.TL_documentAttributeFilename) {
                        source.name = ((TLRPC.TL_documentAttributeFilename) attribute).file_name;
                    } else if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                        TLRPC.TL_documentAttributeVideo video = (TLRPC.TL_documentAttributeVideo) attribute;
                        source.kind = KIND_VIDEO;
                        source.video = true;
                        source.duration = video.duration;
                        source.width = video.w;
                        source.height = video.h;
                        source.round = video.round_message;
                    } else if (attribute instanceof TLRPC.TL_documentAttributeAudio) {
                        TLRPC.TL_documentAttributeAudio audio = (TLRPC.TL_documentAttributeAudio) attribute;
                        source.kind = audio.voice ? KIND_VOICE : KIND_AUDIO;
                        source.duration = audio.duration;
                        source.title = audio.title == null ? "" : audio.title;
                        source.performer = audio.performer == null ? "" : audio.performer;
                    } else if (attribute instanceof TLRPC.TL_documentAttributeImageSize) {
                        TLRPC.TL_documentAttributeImageSize size = (TLRPC.TL_documentAttributeImageSize) attribute;
                        source.width = size.w;
                        source.height = size.h;
                    } else if (attribute instanceof TLRPC.TL_documentAttributeAnimated) {
                        source.kind = KIND_FILE;
                    }
                }
            }
            if (KIND_FILE.equals(source.kind) && source.mime != null && source.mime.startsWith("image/")) {
                source.kind = KIND_FILE;
            }
            return source;
        }
        return null;
    }

    /** Байты файла: из накопленных частей загрузки. */
    private static byte[] take(TLRPC.InputMedia media) {
        long fileId = 0L;
        if (media instanceof TLRPC.TL_inputMediaUploadedPhoto) {
            TLRPC.InputFile file = ((TLRPC.TL_inputMediaUploadedPhoto) media).file;
            fileId = file != null ? file.id : 0L;
        } else if (media instanceof TLRPC.TL_inputMediaUploadedDocument) {
            TLRPC.InputFile file = ((TLRPC.TL_inputMediaUploadedDocument) media).file;
            fileId = file != null ? file.id : 0L;
        }
        if (fileId == 0L) {
            return null;
        }
        PartBuffer buffer = BUFFERS.remove(fileId);
        return buffer == null ? null : buffer.join();
    }

    /** Накопленные части одного file_id. */
    private static final class PartBuffer {

        private final long fileId;
        private final ArrayList<byte[]> parts = new ArrayList<>();
        private int total;
        private long size;
        private long touched;

        PartBuffer(long fileId) {
            this.fileId = fileId;
            this.touched = System.currentTimeMillis();
        }

        synchronized void put(int index, byte[] bytes, int totalParts) {
            while (parts.size() <= index) {
                parts.add(null);
            }
            byte[] previous = parts.set(index, bytes);
            size += bytes.length - (previous == null ? 0 : previous.length);
            if (totalParts > 0) {
                total = totalParts;
            }
        }

        synchronized byte[] join() {
            int count = total > 0 ? total : parts.size();
            int length = 0;
            for (int i = 0; i < parts.size(); i++) {
                byte[] part = parts.get(i);
                if (part != null) {
                    length += part.length;
                }
            }
            byte[] data = new byte[length];
            int pos = 0;
            for (int i = 0; i < count && i < parts.size(); i++) {
                byte[] part = parts.get(i);
                if (part == null) {
                    return null;
                }
                System.arraycopy(part, 0, data, pos, part.length);
                pos += part.length;
            }
            return pos == data.length ? data : null;
        }

        synchronized void touch() {
            touched = System.currentTimeMillis();
        }

        long age() {
            return System.currentTimeMillis() - touched;
        }

        long id() {
            return fileId;
        }
    }

    private static void dropStale() {
        for (PartBuffer buffer : BUFFERS.values()) {
            if (buffer.age() > BUFFER_TTL_MS) {
                BUFFERS.remove(buffer.id());
            }
        }
    }

    private static void dropOldest() {
        PartBuffer oldest = null;
        for (PartBuffer buffer : BUFFERS.values()) {
            if (oldest == null || buffer.age() > oldest.age()) {
                oldest = buffer;
            }
        }
        if (oldest != null) {
            BUFFERS.remove(oldest.id());
        }
    }

    // ================================================================== служебное

    private static String localPath(long id) {
        String path = LOCAL_FILES.get(id);
        if (TextUtils.isEmpty(path)) {
            path = KamiGramConfig.getStringValue(KEY_LOCAL + id, "");
        }
        return TextUtils.isEmpty(path) ? null : path;
    }

    private static void rememberLocal(long id, String path) {
        LOCAL_FILES.put(id, path);
        KamiGramConfig.setStringValue(KEY_LOCAL + id, path);
    }

    private static byte[] readRange(File file, long offset, int limit) {
        FileInputStream in = null;
        try {
            long length = file.length();
            if (offset >= length) {
                return new byte[0];
            }
            int size = (int) Math.min((long) limit, length - offset);
            byte[] data = new byte[size];
            in = new FileInputStream(file);
            long skipped = in.skip(offset);
            if (skipped != offset) {
                return null;
            }
            int read = 0;
            while (read < size) {
                int got = in.read(data, read, size - read);
                if (got <= 0) {
                    break;
                }
                read += got;
            }
            return read == size ? data : Arrays.copyOf(data, read);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Часть загрузки Telegram держит не массивом, а нативным буфером
     * (FileUploadOperation пишет в него кусок файла и отдаёт в запрос). Копируем
     * байты сразу: как только мы подтвердим часть, Telegram вернёт буфер в пул.
     */
    private static byte[] toBytes(NativeByteBuffer buffer) {
        if (buffer == null) {
            return new byte[0];
        }
        try {
            int size = buffer.limit();
            if (size <= 0) {
                size = buffer.capacity();
            }
            if (size <= 0) {
                return new byte[0];
            }
            byte[] data = new byte[size];
            buffer.rewind();
            buffer.readBytes(data, false);
            buffer.rewind();
            return data;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return new byte[0];
        }
    }

    /**
     * Обратная сборка: TL_upload_file.bytes тоже нативный буфер, и Telegram ждёт
     * его в том же виде, что после разбора ответа сервера (position = 0, limit = размеру).
     */
    private static NativeByteBuffer toBuffer(byte[] data) throws Exception {
        NativeByteBuffer buffer = new NativeByteBuffer(data.length);
        buffer.writeBytes(data);
        buffer.rewind();
        return buffer;
    }

    private static long stableHash(String text) {
        long hash = 1125899906842597L;
        if (text != null) {
            for (int i = 0; i < text.length(); i++) {
                hash = 31 * hash + text.charAt(i);
            }
        }
        if (hash < 0) {
            hash = -hash;
        }
        return hash == 0 ? 1L : hash;
    }

    public static String mimeOf(String name) {
        String lower = name == null ? "" : name.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (lower.endsWith(".mov")) {
            return "video/quicktime";
        }
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".ogg") || lower.endsWith(".oga")) {
            return "audio/ogg";
        }
        if (lower.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".zip")) {
            return "application/zip";
        }
        return "application/octet-stream";
    }

    private static TLRPC.storage_FileType storageType(String mime) {
        if (mime == null) {
            return new TLRPC.TL_storage_fileUnknown();
        }
        if (mime.equals("image/jpeg")) {
            return new TLRPC.TL_storage_fileJpeg();
        }
        if (mime.equals("image/png")) {
            return new TLRPC.TL_storage_filePng();
        }
        if (mime.equals("image/webp")) {
            return new TLRPC.TL_storage_fileWebp();
        }
        if (mime.equals("image/gif")) {
            return new TLRPC.TL_storage_fileGif();
        }
        if (mime.equals("video/mp4")) {
            return new TLRPC.TL_storage_fileMp4();
        }
        if (mime.equals("video/quicktime")) {
            return new TLRPC.TL_storage_fileMov();
        }
        if (mime.equals("audio/mpeg")) {
            return new TLRPC.TL_storage_fileMp3();
        }
        if (mime.equals("application/pdf")) {
            return new TLRPC.TL_storage_filePdf();
        }
        return new TLRPC.TL_storage_fileUnknown();
    }

    private static void answer(RequestDelegate onComplete, TLObject response) {
        answer(onComplete, response, null);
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
        answer(onComplete, response, null);
    }

    private static TLRPC.TL_error error(int code, String text) {
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = code;
        error.text = text;
        return error;
    }

    private static void toast(String text) {
        long now = System.currentTimeMillis();
        if (now - lastToast < 4000L) {
            return;
        }
        lastToast = now;
        KamiGramFbRealtime.toast(text);
    }
}
