package org.telegram.messenger.kamigram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * r140: картинки бота @anime родным конвейером Telegram.
 *
 * Постеры, кадры и превью серий показываются ОБЫЧНЫМИ фото-сообщениями:
 * картинка скачивается, дальше её готовит тот же код, что готовит любое
 * отправляемое фото (SendMessagesHelper.generatePhotoSizes), и чат рисует
 * её сам — с подписью, кнопками и открытием по тапу. Сервер Telegram
 * в этом не участвует: файлы лежат в его же хранилище на устройстве.
 *
 * Координаты готовых размеров (PSize) сохраняются в истории бота, поэтому
 * фото переживают перезапуск. Если хранилище вычистили — сообщение тихо
 * становится текстовым (exists()).
 */
public final class KamiGramAnimePhoto {

    private static final int TIMEOUT_MS = 15000;
    private static final long MAX_BYTES = 5L * 1024 * 1024;

    private KamiGramAnimePhoto() {
    }

    /** Готовый размер фото: всё, что нужно, чтобы собрать его обратно. */
    public static final class PSize {
        public PSize() {
        }

        public String type = "";
        public int w;
        public int h;
        public int size;
        public long volume;
        public int dc;
        public int local;
    }

    public interface Done {
        void run(ArrayList<PSize> sizes, String error);
    }

    // ------------------------------------------------------------ подготовка

    /** Скачать картинку и прогнать родным конвейером. Вернётся в UI-поток. */
    public static void prepare(int account, String url, Done cb) {
        if (url == null || url.isEmpty()) {
            fail(cb, "пустая ссылка");
            return;
        }
        bg(() -> {
            HttpURLConnection connection = null;
            File tmp = null;
            try {
                connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(12000);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestProperty("User-Agent", "SakuraGram/1.0 (+anime bot)");
                connection.connect();
                final int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new Exception("HTTP " + code);
                }
                tmp = File.createTempFile("kami_anime_", ".img",
                    ApplicationLoader.applicationContext.getCacheDir());
                final InputStream in = connection.getInputStream();
                final FileOutputStream out = new FileOutputStream(tmp);
                final byte[] buf = new byte[16384];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_BYTES) {
                        throw new Exception("картинка слишком большая");
                    }
                    out.write(buf, 0, n);
                }
                out.close();
                in.close();
                ok(cb, cook(account, tmp));
            } catch (Throwable e) {
                fail(cb, String.valueOf(e.getMessage()));
            } finally {
                if (connection != null) {
                    try {
                        connection.disconnect();
                    } catch (Throwable ignore) {
                    }
                }
                if (tmp != null) {
                    try {
                        tmp.delete();
                    } catch (Throwable ignore) {
                    }
                }
            }
        });
    }

    // ------------------------------------------------------------ сборка

    /** Собрать TL_photo из сохранённых размеров. */
    public static TLRPC.TL_photo buildPhoto(List<PSize> sizes) {
        final TLRPC.TL_photo photo = new TLRPC.TL_photo();
        try {
            photo.date = (int) (System.currentTimeMillis() / 1000);
        } catch (Throwable ignore) {
        }
        photo.file_reference = new byte[0];
        photo.sizes = new ArrayList<>();
        if (sizes == null) {
            return photo;
        }
        for (PSize p : sizes) {
            if (p == null || p.w <= 0 || p.h <= 0) {
                continue;
            }
            final TLRPC.TL_photoSize s = new TLRPC.TL_photoSize();
            s.type = p.type == null || p.type.isEmpty() ? "x" : p.type;
            s.w = p.w;
            s.h = p.h;
            s.size = p.size;
            final TLRPC.TL_fileLocationToBeDeprecated loc =
                new TLRPC.TL_fileLocationToBeDeprecated();
            loc.dc_id = p.dc;
            loc.volume_id = p.volume;
            loc.local_id = p.local;
            loc.secret = 0;
            loc.file_reference = new byte[0];
            s.location = loc;
            photo.sizes.add(s);
        }
        return photo;
    }

    /** Самый большой размер — его файл решает, живо ли фото. */
    private static TLRPC.PhotoSize biggest(List<PSize> sizes) {
        TLRPC.PhotoSize best = null;
        int bestSide = 0;
        final TLRPC.TL_photo photo = buildPhoto(sizes);
        if (photo.sizes == null) {
            return null;
        }
        for (TLRPC.PhotoSize s : photo.sizes) {
            if (s == null) {
                continue;
            }
            final int side = Math.max(s.w, s.h);
            if (side > bestSide) {
                bestSide = side;
                best = s;
            }
        }
        return best;
    }

    /** Картинка из локального потока (аватар из сборки). Вернётся в UI-поток. */
    public static void prepareLocal(int account, InputStream open, Done cb) {
        if (open == null) {
            fail(cb, "нет картинки");
            return;
        }
        bg(() -> {
            File tmp = null;
            try {
                tmp = File.createTempFile("kami_local_", ".img",
                    ApplicationLoader.applicationContext.getCacheDir());
                final FileOutputStream out = new FileOutputStream(tmp);
                final byte[] buf = new byte[16384];
                int n;
                long total = 0;
                while ((n = open.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_BYTES) {
                        throw new Exception("картинка слишком большая");
                    }
                    out.write(buf, 0, n);
                }
                out.close();
                try {
                    open.close();
                } catch (Throwable ignore) {
                }
                ok(cb, cook(account, tmp));
            } catch (Throwable e) {
                if (tmp != null) {
                    try {
                        tmp.delete();
                    } catch (Throwable ignore) {
                    }
                }
                fail(cb, e == null ? "ошибка картинки" : e.getMessage());
            }
        });
    }

    /** Размеры картинки через готовщик отправки (файл уже на диске). */
    private static ArrayList<PSize> cook(int account, File tmp) throws Exception {
        final TLRPC.TL_photo photo = SendMessagesHelper.getInstance(account)
            .generatePhotoSizes(tmp.getAbsolutePath(), null);
        if (photo == null || photo.sizes == null || photo.sizes.isEmpty()) {
            throw new Exception("не картинка");
        }
        final ArrayList<PSize> out2 = new ArrayList<>();
        for (TLRPC.PhotoSize s : photo.sizes) {
            if (s == null || s.location == null || s.w <= 0 || s.h <= 0) {
                continue;
            }
            final PSize p = new PSize();
            p.type = s.type == null ? "" : s.type;
            p.w = s.w;
            p.h = s.h;
            p.size = s.size;
            p.volume = s.location.volume_id;
            p.dc = s.location.dc_id;
            p.local = s.location.local_id;
            out2.add(p);
        }
        if (out2.isEmpty()) {
            throw new Exception("пустые размеры");
        }
        return out2;
    }

    /** Файл фото на месте? Вызывать из buildTlMessage перед показом. */
    public static boolean exists(int account, List<PSize> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return false;
        }
        try {
            final TLRPC.PhotoSize s = biggest(sizes);
            if (s == null) {
                return false;
            }
            return FileLoader.getInstance(account)
                .getPathToAttach(s, null, false, false).exists();
        } catch (Throwable t) {
            KamiGramLog.e(t);
            return false;
        }
    }

    // ------------------------------------------------------------ потоки

    private static void bg(Runnable r) {
        try {
            new Thread(r, "anime-photo").start();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void fail(Done cb, String error) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(null, error));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void ok(Done cb, ArrayList<PSize> value) {
        if (cb == null) {
            return;
        }
        try {
            AndroidUtilities.runOnUIThread(() -> cb.run(value, null));
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }
}
