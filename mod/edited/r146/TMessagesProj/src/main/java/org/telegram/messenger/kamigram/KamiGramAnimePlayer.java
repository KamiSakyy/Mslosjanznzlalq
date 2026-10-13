package org.telegram.messenger.kamigram;

import android.net.Uri;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.kamigram.src.Net;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.PhotoViewer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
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
    /**
     * Заголовок источника по хосту потока: ставится при выборе серии,
     * плеер подставляет его в запросы чанков (иначе часть источников
     * отдаёт плейлист, но режет сегменты).
     */
    private static final Map<String, String> refererByHost = new HashMap<>();

    /** Тип потока прикреплённого видео: hls, mp4 или dash. */
    private static final Map<Long, String> kindRegistry = new HashMap<>();

    private KamiGramAnimePlayer() {
    }

    public static void registerKind(long docId, String kind) {
        try {
            synchronized (kindRegistry) {
                if (kindRegistry.size() > 200) {
                    kindRegistry.clear();
                }
                kindRegistry.put(docId, "mp4".equals(kind) ? "other"
                    : ("dash".equals(kind) ? "dash" : "hls"));
            }
        } catch (Throwable ignore) {
        }
    }

    /** Тип потока для плеера: нашим видео — их тип, остальному — как раньше. */
    public static String streamKind(MessageObject message) {
        try {
            if (isAnime(message) && message.messageOwner != null
                && message.messageOwner.media != null
                && message.messageOwner.media.document != null) {
                final String local = localFile(message);
                if (local != null) {
                    return local.endsWith(".m3u8") ? "hls" : "other";
                }
                synchronized (kindRegistry) {
                    final String k = kindRegistry.get(message.messageOwner.media.document.id);
                    if ("other".equals(k) || "dash".equals(k)) {
                        return k;
                    }
                }
                return "hls";
            }
        } catch (Throwable ignore) {
        }
        return "other";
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
        register(docId, hlsUrl, null);
    }

    /** Тот же реестр + заголовок источника для чанков потока. */
    public static void register(long docId, String hlsUrl, String referer) {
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
            if (referer != null && !referer.isEmpty()) {
                final String host = hostOf(hlsUrl);
                if (!host.isEmpty()) {
                    synchronized (refererByHost) {
                        if (refererByHost.size() > 200) {
                            refererByHost.clear();
                        }
                        refererByHost.put(host, referer);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private static String hostOf(String url) {
        try {
            final String host = Uri.parse(url).getHost();
            return host == null ? "" : host.toLowerCase();
        } catch (Throwable ignore) {
            return "";
        }
    }

    /** Заголовки потока как в приложении: UA + источник + его начало. */
    public static String streamUa() {
        try {
            return Net.CHROME;
        } catch (Throwable ignore) {
            return "Mozilla/5.0";
        }
    }

    public static String originOf(String referer) {
        try {
            if (referer == null) {
                return "";
            }
            int i = referer.indexOf("://");
            if (i < 0) {
                return "";
            }
            int j = referer.indexOf('/', i + 3);
            return j < 0 ? referer : referer.substring(0, j);
        } catch (Throwable ignore) {
            return "";
        }
    }

    /** Скачанный файл серии (память Telegram) — играть его, а не сеть. */
    private static String localFile(MessageObject message) {
        try {
            if (message == null || message.messageOwner == null) {
                return null;
            }
            final String path = message.messageOwner.attachPath;
            if (path == null || path.isEmpty()) {
                return null;
            }
            final File f = new File(path);
            if (!f.exists() || f.length() <= 0) {
                return null;
            }
            return path;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Известный вес потоков (адрес → байты). */
    private static final Map<String, Long> sizeCache = new HashMap<>();

    /** Вес из памяти (без сети, можно с любого потока). */
    public static long cachedSize(String url) {
        try {
            synchronized (sizeCache) {
                final Long v = sizeCache.get(url);
                return v == null ? 0 : Math.max(0, v);
            }
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static void fillHeaders(HttpURLConnection c, String referer) {
        try {
            c.setRequestProperty("User-Agent", streamUa());
            if (referer != null && !referer.isEmpty()) {
                c.setRequestProperty("Referer", referer);
                c.setRequestProperty("Origin", originOf(referer));
            }
        } catch (Throwable ignore) {
        }
    }

    /** Вес серии в байтах (сеть, вызывать в фоне). */
    public static long probeSize(String url, String kind, String referer) {
        if (url == null || url.isEmpty()) {
            return 0;
        }
        try {
            final long known = cachedSize(url);
            if (known > 0) {
                return known;
            }
            long size = 0;
            if ("mp4".equals(kind) || "other".equals(kind)) {
                size = headLength(url, referer);
            } else if ("hls".equals(kind)) {
                size = hlsEstimate(url, referer);
            }
            synchronized (sizeCache) {
                if (sizeCache.size() > 200) {
                    sizeCache.clear();
                }
                sizeCache.put(url, Math.max(0, size));
            }
            return Math.max(0, size);
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static long headLength(String url, String referer) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestMethod("HEAD");
            fillHeaders(c, referer);
            c.connect();
            final int code = c.getResponseCode();
            if (code >= 200 && code < 400) {
                return Math.max(0, c.getContentLengthLong());
            }
        } catch (Throwable ignore) {
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignore) {
                }
            }
        }
        return 0;
    }

    private static String httpText(String url, String referer) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            fillHeaders(c, referer);
            c.connect();
            final int code = c.getResponseCode();
            if (code < 200 || code >= 400) {
                return "";
            }
            final InputStream in = c.getInputStream();
            final StringBuilder sb = new StringBuilder();
            final byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 2 * 1024 * 1024) {
                    break;
                }
                sb.append(new String(buf, 0, n, "UTF-8"));
            }
            try {
                in.close();
            } catch (Throwable ignore) {
            }
            return sb.toString();
        } catch (Throwable ignore) {
            return "";
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** Оценка веса HLS: число кусков × вес первого. */
    private static long hlsEstimate(String playlistUrl, String referer) {
        try {
            final String pl = httpText(playlistUrl, referer);
            if (pl.isEmpty()) {
                return 0;
            }
            final String base = playlistUrl.substring(0, playlistUrl.lastIndexOf('/') + 1);
            int count = 0;
            String first = null;
            for (String line : pl.split("\n")) {
                if (line == null) {
                    continue;
                }
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                count++;
                if (first == null) {
                    first = line.startsWith("http") ? line : base + line;
                }
            }
            if (count <= 0 || first == null) {
                return 0;
            }
            final long one = headLength(first, referer);
            if (one <= 0) {
                return 0;
            }
            return one * count;
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static boolean httpGet(String url, String referer, File dst) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            fillHeaders(c, referer);
            c.connect();
            final int code = c.getResponseCode();
            if (code < 200 || code >= 400) {
                return false;
            }
            final InputStream in = c.getInputStream();
            final FileOutputStream out = new FileOutputStream(dst);
            final byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.close();
            try {
                in.close();
            } catch (Throwable ignore) {
            }
            return dst.exists() && dst.length() > 0;
        } catch (Throwable ignore) {
            return false;
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Скачать серию в память Telegram (тот же кэш, что у обычных видео).
     * Возвращает путь к файлу или пусто. Вызывать в фоне.
     */
    public static String downloadToCache(int account, long docId, String url, String kind,
                                        String referer, String fileName) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            final TLRPC.TL_document probe =
                buildChatDocument(docId, null, 0, 0, 0, 0, fileName);
            final File target = FileLoader.getInstance(account).getPathToAttach(probe, true);
            if (target == null) {
                return "";
            }
            try {
                target.delete();
            } catch (Throwable ignore) {
            }
            if ("mp4".equals(kind) || "other".equals(kind)) {
                final File tmp = new File(target.getAbsolutePath() + ".part");
                try {
                    tmp.delete();
                } catch (Throwable ignore) {
                }
                if (!httpGet(url, referer, tmp)) {
                    return "";
                }
                try {
                    tmp.renameTo(target);
                } catch (Throwable ignore) {
                }
                return target.exists() && target.length() > 0 ? target.getAbsolutePath() : "";
            }
            if ("hls".equals(kind)) {
                return downloadHls(docId, url, referer, target);
            }
            return "";
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return "";
        }
    }

    private static String downloadHls(long docId, String playlistUrl, String referer,
                                      File target) {
        try {
            final String pl = httpText(playlistUrl, referer);
            if (pl.isEmpty()) {
                return "";
            }
            final String base = playlistUrl.substring(0, playlistUrl.lastIndexOf('/') + 1);
            final boolean keyed = pl.contains("#EXT-X-KEY");
            final ArrayList<String> segs = new ArrayList<>();
            for (String line : pl.split("\n")) {
                if (line == null) {
                    continue;
                }
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                segs.add(line.startsWith("http") ? line : base + line);
            }
            if (segs.isEmpty()) {
                return "";
            }
            final File dir = target.getParentFile();
            final String tag = "a" + docId + "_";
            if (keyed) {
                // шифрованные куски не склеить — кладём рядом и правим список
                final StringBuilder out = new StringBuilder();
                int n = 0;
                for (String line : pl.split("\n")) {
                    if (line == null) {
                        out.append("\n");
                        continue;
                    }
                    final String tm = line.trim();
                    if (!tm.isEmpty() && !tm.startsWith("#") && n < segs.size()) {
                        final File sf = new File(dir, tag + n + ".ts");
                        if (!httpGet(segs.get(n), referer, sf)) {
                            return "";
                        }
                        out.append(sf.getName()).append("\n");
                        n++;
                    } else if (tm.startsWith("#EXT-X-KEY") && tm.contains("URI=\"")) {
                        try {
                            final int a = tm.indexOf("URI=\"") + 5;
                            final int b = tm.indexOf('"', a);
                            final String keyUrl = tm.substring(a, b);
                            final String abs = keyUrl.startsWith("http") ? keyUrl
                                : base + keyUrl;
                            final File kf = new File(dir, tag + "key.bin");
                            if (httpGet(abs, referer, kf)) {
                                out.append(tm, 0, a).append(kf.getName())
                                    .append(tm.substring(b)).append("\n");
                            } else {
                                out.append(line).append("\n");
                            }
                        } catch (Throwable ignore) {
                            out.append(line).append("\n");
                        }
                    } else {
                        out.append(line).append("\n");
                    }
                }
                final File tmp = new File(target.getAbsolutePath() + ".part");
                final FileOutputStream fo = new FileOutputStream(tmp);
                fo.write(out.toString().getBytes("UTF-8"));
                fo.close();
                try {
                    tmp.renameTo(target);
                } catch (Throwable ignore) {
                }
                return target.exists() ? target.getAbsolutePath() : "";
            }
            // обычные куски — склеиваем в один файл
            final File tmp = new File(target.getAbsolutePath() + ".part");
            final FileOutputStream out = new FileOutputStream(tmp);
            final byte[] buf = new byte[65536];
            for (String seg : segs) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(seg).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(60000);
                    fillHeaders(c, referer);
                    c.connect();
                    final int code = c.getResponseCode();
                    if (code < 200 || code >= 400) {
                        try {
                            out.close();
                        } catch (Throwable ignore) {
                        }
                        return "";
                    }
                    final InputStream in = c.getInputStream();
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    try {
                        in.close();
                    } catch (Throwable ignore) {
                    }
                } finally {
                    if (c != null) {
                        try {
                            c.disconnect();
                        } catch (Throwable ignore) {
                        }
                    }
                }
            }
            out.close();
            try {
                tmp.renameTo(target);
            } catch (Throwable ignore) {
            }
            return target.exists() && target.length() > 0 ? target.getAbsolutePath() : "";
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return "";
        }
    }

    /** Заголовок источника для адреса (пусто — обычный запрос без него). */
    public static String refererFor(String url) {
        try {
            final String host = hostOf(url);
            if (host.isEmpty()) {
                return "";
            }
            synchronized (refererByHost) {
                final String ref = refererByHost.get(host);
                return ref == null ? "" : ref;
            }
        } catch (Throwable ignore) {
            return "";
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
            final String local = localFile(message);
            if (local != null) {
                return Uri.fromFile(new File(local));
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
                final MessageObject mo = buildVideoMessage(account, d, e,
                    cachedSize(hlsUrl));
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
                                                   KamiGramAnimeApi.Episode e,
                                                   long size) {
        try {
            final TLRPC.TL_message m = new TLRPC.TL_message();
            m.id = -(1000000 + d.release.id * 1000 + Math.max(0, e.ordinal));
            m.date = (int) (System.currentTimeMillis() / 1000L);
            m.message = "";
            m.media = new TLRPC.TL_messageMediaDocument();
            m.media.document = buildDocument(d, e, size);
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
                                                     long size, String fileName) {
        final TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = docId;
        doc.access_hash = 0;
        doc.date = (int) (System.currentTimeMillis() / 1000L);
        doc.mime_type = "video/mp4";
        doc.size = Math.max(0, size);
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
                                                   KamiGramAnimeApi.Episode e,
                                                   long size) {
        final TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = docIdFor(d.release.id, e.ordinal);
        doc.access_hash = 0;
        doc.date = (int) (System.currentTimeMillis() / 1000L);
        doc.mime_type = "video/mp4";
        doc.size = Math.max(0, size);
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
