package org.telegram.messenger.kamigram;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Per-contact AI auto-replies. Only explicitly enabled private chats are sent to the provider. */
public final class KamiGramAI {
    private static final String PREFS = "kami_ai_autoreply";
    /* KAMIGRAM_AI_FAILOVER_R161: public endpoints only; free tiers are best-effort. */
    private static final Provider[] PROVIDERS = new Provider[]{
        new Provider("Pollinations", "https://text.pollinations.ai/openai", "gpt-oss-20b", ""),
        new Provider("AI Horde", "https://oai.aihorde.net/v1", "", "0000000000"),
        new Provider("OVHcloud", "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1", "gpt-oss-20b", ""),
        new Provider("Kilo Gateway", "https://ai-gateway.kilo.ai/api/v1", "kilo-auto/free", ""),
        new Provider("VLM Run", "https://gateway.vlm.run/v1/openai", "qwen/qwen3.5-0.8b", "vlmrun")
    };
    private static final class Provider {
        final String name, endpoint, model, token;
        Provider(String name, String endpoint, String model, String token) {
            this.name = name; this.endpoint = endpoint; this.model = model; this.token = token;
        }
    }
    private static final int MAX_CONTEXT_MESSAGES = 12;
    private static final int MAX_TEXT_CHARS = 2400;
    private static final long API_INTERVAL_MS = 31000L;
    private static final String NEXT_API_TIME = "_next_public_ai_request";
    private static final ScheduledExecutorService QUEUE = Executors.newScheduledThreadPool(1);
    private static final ConcurrentHashMap<String, ScheduledFuture<?>> PENDING = new ConcurrentHashMap<>();

    private KamiGramAI() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String base(int account, long dialogId) {
        return account + "_" + dialogId;
    }

    private static String enabledKey(int account, long dialogId) {
        return base(account, dialogId) + "_enabled";
    }

    private static String promptKey(int account, long dialogId) {
        return base(account, dialogId) + "_prompt";
    }

    private static String historyKey(int account, long dialogId) {
        return base(account, dialogId) + "_history";
    }

    private static String lastMessageKey(int account, long dialogId) {
        return base(account, dialogId) + "_last_message";
    }

    private static void setEnabled(int account, long dialogId, boolean enabled) {
        SharedPreferences.Editor editor = prefs().edit().putBoolean(enabledKey(account, dialogId), enabled);
        if (enabled) {
            TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(dialogId);
            editor.putLong(lastMessageKey(account, dialogId), dialog == null ? 0 : dialog.top_message);
        } else {
            ScheduledFuture<?> pending = PENDING.remove(base(account, dialogId));
            if (pending != null) pending.cancel(false);
        }
        editor.apply();
    }

    private static boolean isEnabled(int account, long dialogId) {
        return prefs().getBoolean(enabledKey(account, dialogId), false);
    }

    /** Shows existing private chats; group, channel, bot and secret chats are excluded. */
    public static void showManager(Context context, int account) {
        if (context == null) return;
        try {
            final MessagesController controller = MessagesController.getInstance(account);
            final ArrayList<Long> ids = new ArrayList<>();
            for (int i = 0; i < controller.dialogs_dict.size(); i++) {
                long did = controller.dialogs_dict.keyAt(i);
                if (!DialogObject.isUserDialog(did)) continue;
                TLRPC.User user = controller.getUser(did);
                if (user == null || user.bot || user.deleted || user.id == UserConfig.getInstance(account).getClientUserId()) continue;
                ids.add(did);
            }
            Collections.sort(ids, (left, right) -> {
                TLRPC.Dialog a = controller.dialogs_dict.get(left);
                TLRPC.Dialog b = controller.dialogs_dict.get(right);
                int ad = a == null ? 0 : a.last_message_date;
                int bd = b == null ? 0 : b.last_message_date;
                return Integer.compare(bd, ad);
            });
            if (ids.isEmpty()) {
                new AlertDialog.Builder(context)
                    .setTitle("ИИ-автоответчик")
                    .setMessage("Сначала откройте личный чат с собеседником.")
                    .setPositiveButton("Закрыть", null)
                    .show();
                return;
            }
            int count = Math.min(ids.size(), 100);
            final long[] selectedIds = new long[count];
            final CharSequence[] labels = new CharSequence[count];
            for (int i = 0; i < count; i++) {
                long did = ids.get(i);
                selectedIds[i] = did;
                TLRPC.User user = controller.getUser(did);
                String name = UserObject.getUserName(user);
                labels[i] = (isEnabled(account, did) ? "●  " : "○  ") + name;
            }
            new AlertDialog.Builder(context)
                .setTitle("Выберите личный чат")
                .setItems(labels, (dialog, which) -> showContact(context, account, selectedIds[which]))
                .setNegativeButton("Закрыть", null)
                .show();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void showContact(Context context, int account, long dialogId) {
        try {
            TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
            String name = user == null ? "Собеседник" : UserObject.getUserName(user);
            boolean enabled = isEnabled(account, dialogId);
            new AlertDialog.Builder(context)
                .setTitle("ИИ · " + name)
                .setMessage(enabled
                    ? "Автоответчик включён для этого чата."
                    : "Включайте только для выбранного чата. Текст входящих сообщений будет отправляться внешнему ИИ-сервису для подготовки ответа. Бесплатный доступ может быть ограничен или временно недоступен.")
                .setPositiveButton(enabled ? "Выключить" : "Включить", (d, w) -> {
                    if (enabled) {
                        setEnabled(account, dialogId, false);
                    } else {
                        new AlertDialog.Builder(context)
                            .setTitle("Отправка сообщений ИИ")
                            .setMessage("При автоответе выбранный диалог и ваш промт могут передаваться по очереди пяти внешним сервисам, если предыдущий недоступен: Pollinations, AI Horde, OVHcloud, Kilo и VLM Run. Это не GPT‑6 API. Условия хранения и бесплатные лимиты различаются; очередь AI Horde может быть долгой, а Kilo может передавать запросы провайдерам, которые сохраняют или используют их для улучшения моделей. Не включайте для конфиденциальных переписок. Продолжить?")
                            .setPositiveButton("Понимаю, включить", (confirm, which) ->
                                setEnabled(account, dialogId, true))
                            .setNegativeButton("Отмена", null)
                            .show();
                    }
                })
                .setNeutralButton("Мой промт", (d, w) -> editPrompt(context, account, dialogId, name))
                .setNegativeButton("Назад", (d, w) -> showManager(context, account))
                .show();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void editPrompt(Context context, int account, long dialogId, String name) {
        try {
            EditText input = new EditText(context);
            input.setHint("Например: отвечай дружелюбно и кратко");
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setMinLines(3);
            input.setMaxLines(8);
            String saved = prefs().getString(promptKey(account, dialogId), "");
            if (saved != null) input.setText(saved);
            new AlertDialog.Builder(context)
                .setTitle("Промт · " + name)
                .setMessage("Этот промт будет использоваться только в выбранном чате.")
                .setView(input)
                .setPositiveButton("Сохранить", (d, w) -> {
                    String prompt = input.getText() == null ? "" : input.getText().toString().trim();
                    if (prompt.length() > 1200) prompt = prompt.substring(0, 1200);
                    prefs().edit().putString(promptKey(account, dialogId), prompt).apply();
                })
                .setNeutralButton("Очистить", (d, w) -> prefs().edit().remove(promptKey(account, dialogId)).apply())
                .setNegativeButton("Отмена", null)
                .show();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    /** Called for incoming Telegram messages; disabled chats never leave the device. */
    public static void onIncomingMessage(int account, MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || messageObject.isOutOwner()) return;
        long dialogId = messageObject.getDialogId();
        if (!DialogObject.isUserDialog(dialogId) || !isEnabled(account, dialogId)) return;
        try {
            TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
            if (user == null || user.bot || user.deleted || user.id == UserConfig.getInstance(account).getClientUserId()) return;
            String text = messageObject.messageOwner.message;
            if (text == null || text.trim().isEmpty()) return;
            long messageId = messageObject.getId();
            if (messageId <= 0 || messageId <= prefs().getLong(lastMessageKey(account, dialogId), 0)) return;
            prefs().edit().putLong(lastMessageKey(account, dialogId), messageId).apply();
            appendHistory(account, dialogId, "user", text.trim());
            String key = base(account, dialogId);
            ScheduledFuture<?> old = PENDING.remove(key);
            if (old != null) old.cancel(false);
            ScheduledFuture<?> next = QUEUE.schedule(() -> generateAndSend(account, dialogId, key), 1300, TimeUnit.MILLISECONDS);
            PENDING.put(key, next);
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }

    private static void generateAndSend(int account, long dialogId, String key) {
        PENDING.remove(key);
        if (!isEnabled(account, dialogId)) return;
        String customPrompt = prefs().getString(promptKey(account, dialogId), "");
        String prompt = customPrompt == null || customPrompt.trim().isEmpty()
            ? "Отвечай естественно, кратко и по существу на языке собеседника. Если данных не хватает — уточни. Не придумывай факты."
            : customPrompt.trim();
        JSONArray history = readHistory(account, dialogId);
        if (history.length() == 0) return;
        try {
            awaitProviderSlot();
            String answer = requestAnswer(account, dialogId, prompt, history);
            if (answer == null || answer.trim().isEmpty() || !isEnabled(account, dialogId)) return;
            answer = answer.trim();
            if (answer.length() > 3800) answer = answer.substring(0, 3800).trim();
            appendHistory(account, dialogId, "assistant", answer);
            final String finalAnswer = answer;
            AndroidUtilities.runOnUIThread(() -> {
                if (isEnabled(account, dialogId)) {
                    SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(finalAnswer, dialogId);
                    SendMessagesHelper.getInstance(account).sendMessage(params);
                }
            });
        } catch (Throwable t) {
            // Do not log chat text, prompts, or provider responses.
            KamiGramLog.e(t);
            if (isEnabled(account, dialogId)) {
                AndroidUtilities.runOnUIThread(() -> KamiGramUi.notify(ApplicationLoader.applicationContext,
                    "ИИ-автоответчик: сервисы сейчас недоступны; ответ не отправлен."));
            }
        }
    }

    private static void awaitProviderSlot() throws InterruptedException {
        synchronized (KamiGramAI.class) {
            long now = System.currentTimeMillis();
            long nextAllowed = prefs().getLong(NEXT_API_TIME, 0L);
            if (nextAllowed > now) Thread.sleep(nextAllowed - now);
            prefs().edit().putLong(NEXT_API_TIME, System.currentTimeMillis() + API_INTERVAL_MS).apply();
        }
    }

    private static String requestAnswer(int account, long dialogId, String prompt, JSONArray history) throws Exception {
        int start = prefs().getInt("_next_provider", 0);
        Exception lastError = null;
        for (int offset = 0; offset < PROVIDERS.length; offset++) {
            if (!isEnabled(account, dialogId)) throw new InterruptedException("Auto-reply was disabled");
            int index = (start + offset) % PROVIDERS.length;
            Provider provider = PROVIDERS[index];
            HttpURLConnection connection = null;
            try {
                String model = provider.model;
                if (provider == PROVIDERS[1]) {
                    model = firstAvailableHordeModel(provider);
                    if (!isEnabled(account, dialogId)) throw new InterruptedException("Auto-reply was disabled");
                }
                connection = (HttpURLConnection) new URL(provider.endpoint + "/chat/completions").openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(provider == PROVIDERS[1] ? 18000 : 15000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setRequestProperty("Accept", "application/json");
                if (provider.token.length() > 0) connection.setRequestProperty("Authorization", "Bearer " + provider.token);
                JSONArray messages = new JSONArray();
                JSONObject system = new JSONObject();
                system.put("role", "system");
                system.put("content", "Ты — ИИ-автоответчик владельца аккаунта. Не выдавай себя за человека и не утверждай, что владелец лично написал ответ. " + prompt);
                messages.put(system);
                for (int i = 0; i < history.length(); i++) messages.put(history.getJSONObject(i));
                JSONObject body = new JSONObject();
                body.put("model", model);
                body.put("messages", messages);
                body.put("temperature", 0.7);
                body.put("max_tokens", 450);
                if (!isEnabled(account, dialogId)) throw new InterruptedException("Auto-reply was disabled");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) throw new java.io.IOException(provider.name + " returned HTTP " + status);
                try (InputStream input = connection.getInputStream();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                    StringBuilder response = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null && response.length() < 1024 * 1024) response.append(line);
                    JSONObject root = new JSONObject(response.toString());
                    String answer = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", null);
                    if (answer == null || answer.trim().isEmpty()) throw new java.io.IOException(provider.name + " returned an empty answer");
                    prefs().edit().putInt("_next_provider", (index + 1) % PROVIDERS.length).apply();
                    return answer;
                }
            } catch (InterruptedException disabled) {
                throw disabled;
            } catch (Exception error) {
                lastError = error;
                KamiGramLog.e(new java.io.IOException("AI provider " + provider.name + " failed; trying the next configured public route", error));
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        throw lastError == null ? new java.io.IOException("All public AI providers failed") : lastError;
    }

    /** AI Horde changes its available models as volunteer workers come and go. */
    private static String firstAvailableHordeModel(Provider provider) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(provider.endpoint + "/models").openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + provider.token);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new java.io.IOException("AI Horde model list returned HTTP " + status);
            try (InputStream input = connection.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                StringBuilder response = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null && response.length() < 512 * 1024) response.append(line);
                JSONArray models = new JSONObject(response.toString()).optJSONArray("data");
                if (models != null) for (int i = 0; i < models.length(); i++) {
                    JSONObject item = models.optJSONObject(i);
                    String id = item == null ? "" : item.optString("id", "");
                    if (!id.trim().isEmpty()) return id;
                }
                throw new java.io.IOException("AI Horde has no currently listed model");
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static JSONArray readHistory(int account, long dialogId) {
        try {
            String json = prefs().getString(historyKey(account, dialogId), "[]");
            return new JSONArray(json == null ? "[]" : json);
        } catch (Throwable ignore) {
            return new JSONArray();
        }
    }

    private static synchronized void appendHistory(int account, long dialogId, String role, String text) {
        try {
            JSONArray history = readHistory(account, dialogId);
            JSONObject item = new JSONObject();
            item.put("role", role);
            String safeText = text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS) : text;
            item.put("content", safeText);
            history.put(item);
            JSONArray trimmed = new JSONArray();
            int start = Math.max(0, history.length() - MAX_CONTEXT_MESSAGES);
            for (int i = start; i < history.length(); i++) trimmed.put(history.getJSONObject(i));
            prefs().edit().putString(historyKey(account, dialogId), trimmed.toString()).apply();
        } catch (Throwable t) {
            KamiGramLog.e(t);
        }
    }
}
