package org.telegram.messenger.kamigram;

import android.net.Uri;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.PhotoViewer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * r139: серии аниме — в родном видеоплеере Telegram.
 *
 * Никакого своего плеера: тот же PhotoViewer и тот же ExoPlayer, что играют
 * любое видео в любом чате, — со всей родной обвязкой (полноэкранка, жесткость,
 * скорость, запоминание позиции, картинка-в-картинке). Отличие одно: ссылку на
 * поток плеер берёт не с серверов Telegram, а из Anilibria (обычный HLS).
 *
 * Как устроено: на нажатие «Смотреть» строится временное видео-сообщение бота
 * (в историю чата оно не попадает), PhotoViewer открывается им как обычным
 * видео. Две строчки в PhotoViewer (R139) подменяют источник: вместо загрузки
 * файла с сервера подставляется HLS-ссылка серии, тип потока — «hls».
 */
public final class KamiGramAnimePlayer {

    /** Метка в document.id: старшие 16 бит наших временных видео. */
    private static final long DOC_MAGIC = 0xA111L << 48;

    /** Ожидающий открытия поток: ставится прямо перед openPhoto. */
    private static long pendingDocId;
    private static String pendingHls;
    /**
     * r141: реестр потоков прикреплённых видео. Сообщение серии в чате —
     * обычное видео; тап по нему открывает плеер напрямую, без кнопки.
     * Плеер забирает ссылку отсюда по document.id (ставится при показе).
     */
    private static final Map<Long, String> hlsRegistry = new HashMap<>();

    private KamiGramAnimePlayer() {
    }

    public static long docIdFor(int releaseId, int ordinal) {
        return DOC_MAGIC | (((long) releaseId) << 16) | (ordinal & 0xFFFFL);
    }

    /** Наше временное видео (проверка только по метке — без статиков). */
    public static boolean isAnime(MessageObject message) {
        try {
            if (message == null || message.messageOwner == null
                || message.messageOwner.media == null) {
                return false;
            }
            final TLRPC.Document doc = message.messageOwner.media.document;
            return doc != null && (doc.id >>> 48) == 0xA111L;
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** r141: запомнить поток прикреплённого видео (показ серии). */
    public static void register(long docId, String hlsUrl) {
        if (hlsUrl == null || hlsUrl.isEmpty()) {
            return;
        }
        try {
            synchronized (hlsRegistry) {
                if (hlsRegistry.size() > 200) {
                    hlsRegistry.clear();
                }
                hlsRegistry.put(docId, hlsUrl);
            }
        } catch (Throwable ignore) {
        }
    }

    /**
     * HLS-ссылка серии для сообщения (null — чужое сообщение). Сначала
     * реестр прикреплённых видео, потом ожидающий открытия — совпадение
     * document.id исключает подмену чужих видео.
     */
    public static Uri hlsFor(MessageObject message) {
        try {
            if (!isAnime(message)) {
                return null;
            }
            final TLRPC.Document doc = message.messageOwner.media.document;
            if (doc == null) {
                return null;
            }
            String url = null;
            synchronized (hlsRegistry) {
                url = hlsRegistry.get(doc.id);
            }
            if ((url == null || url.isEmpty()) && doc.id == pendingDocId) {
                url = pendingHls;
            }
            if (url == null || url.isEmpty()) {
                return null;
            }
            return Uri.parse(url);
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Открыть серию в родном плеере Telegram. Безопасно с любого потока. */
    public static void open(int account, ChatActivity parent,
                            KamiGramAnimeApi.Detail d,
                            KamiGramAnimeApi.Episode e, String hlsUrl) {
        if (d == null || d.release == null || e == null
            || hlsUrl == null || hlsUrl.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                if (parent == null) {
                    return;
                }
                final MessageObject mo = buildVideoMessage(account, d, e);
                if (mo == null || mo.messageOwner == null
                    || mo.messageOwner.media == null
                    || mo.messageOwner.media.document == null) {
                    return;
                }
                pendingDocId = mo.messageOwner.media.document.id;
                pendingHls = hlsUrl;
                register(pendingDocId, hlsUrl);
                final PhotoViewer pv = PhotoViewer.getInstance();
                pv.setParentActivity(parent);
                pv.openPhoto(mo, parent, KamiGramAnimeBot.BOT_ID, 0, 0,
                    new PhotoViewer.EmptyPhotoViewerProvider());
            } catch (Throwable t) {
                KamiGramLog.e(t);
            }
        });
    }

    /** Временное видео-сообщение: в историю не пишется, живёт для плеера. */
    private static MessageObject buildVideoMessage(int account,
                                                   KamiGramAnimeApi.Detail d,
                                                   KamiGramAnimeApi.Episode e) {
        try {
            final TLRPC.TL_message m = new TLRPC.TL_message();
            m.id = -(1000000 + d.release.id * 1000 + Math.max(0, e.ordinal));
            m.date = (int) (System.currentTimeMillis() / 1000L);
            m.message = "";
            m.media = new TLRPC.TL_messageMediaDocument();
            m.media.document = buildDocument(d, e);
            m.media.alt_documents = new ArrayList<>();
            final TLRPC.TL_peerUser bot = new TLRPC.TL_peerUser();
            bot.user_id = KamiGramAnimeBot.BOT_ID;
            m.from_id = bot;
            m.peer_id = bot;
            m.out = false;
            m.unread = false;
            m.dialog_id = KamiGramAnimeBot.BOT_ID;
            return new MessageObject(account, m, false, false);
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return null;
        }
    }

    /**
     * r141: документ прикреплённого видео серии для чата. Превью — готовыми
     * размерами (файлы уже в родном хранилище), поток плеер возьмёт
     * из реестра по document.id.
     */
    public static TLRPC.TL_document buildChatDocument(long docId,
                                                     List<TLRPC.PhotoSize> thumbs,
                                                     int w, int h, int durationSec,
                                                     String fileName) {
        final TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = docId;
        doc.access_hash = 0;
        doc.date = (int) (System.currentTimeMillis() / 1000L);
        doc.mime_type = "video/mp4";
        doc.size = 0;
        doc.dc_id = 0;
        doc.thumbs = new ArrayList<>();
        if (thumbs != null) {
            for (TLRPC.PhotoSize t : thumbs) {
                if (t != null && t.w > 0 && t.h > 0) {
                    doc.thumbs.add(t);
                }
            }
        }
        doc.attributes = new ArrayList<>();
        final TLRPC.TL_documentAttributeVideo v =
            new TLRPC.TL_documentAttributeVideo();
        v.duration = Math.max(0, durationSec);
        v.w = w > 0 ? w : 1280;
        v.h = h > 0 ? h : 720;
        v.round_message = false;
        v.supports_streaming = true;
        doc.attributes.add(v);
        final TLRPC.TL_documentAttributeFilename n =
            new TLRPC.TL_documentAttributeFilename();
        n.file_name = (fileName == null || fileName.isEmpty()
            ? "anime" : fileName) + ".mp4";
        doc.attributes.add(n);
        doc.file_name = n.file_name;
        return doc;
    }

    private static TLRPC.TL_document buildDocument(KamiGramAnimeApi.Detail d,
                                                   KamiGramAnimeApi.Episode e) {
        final TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = docIdFor(d.release.id, e.ordinal);
        doc.access_hash = 0;
        doc.date = (int) (System.currentTimeMillis() / 1000L);
        doc.mime_type = "video/mp4";
        doc.size = 0;
        doc.dc_id = 0;
        doc.thumbs = new ArrayList<>();
        doc.attributes = new ArrayList<>();
        final TLRPC.TL_documentAttributeVideo v =
            new TLRPC.TL_documentAttributeVideo();
        v.duration = e.durationSec() > 0 ? (int) Math.round(e.durationSec()) : 0;
        v.w = 1280;
        v.h = 720;
        v.round_message = false;
        v.supports_streaming = true;
        doc.attributes.add(v);
        final String name = d.release.title + " — " + e.ordinal + " серия";
        final TLRPC.TL_documentAttributeFilename n =
            new TLRPC.TL_documentAttributeFilename();
        n.file_name = name + ".mp4";
        doc.attributes.add(n);
        doc.file_name = n.file_name;
        return doc;
    }
}
