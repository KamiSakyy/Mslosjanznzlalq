#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""r138: локальный бот @anime — хуки в дерево Telegram.

Бот — это обычный чат: родной ChatActivity, родные кнопки, родной список
диалогов. Все точки входа перечислены ниже; каждая вставка идемпотентна
(маркер KAMIGRAM_ANIME_*_R138) и требует ровно одно вхождение якоря.

Запуск: python3 apply_anime_bot.py <TG_DIR>
"""
import io
import os
import sys

TG = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("TG_DIR", ".")
J = os.path.join(TG, "TMessagesProj/src/main/java")
MC = os.path.join(J, "org/telegram/messenger/MessagesController.java")
SMH = os.path.join(J, "org/telegram/messenger/SendMessagesHelper.java")
CM = os.path.join(J, "org/telegram/tgnet/ConnectionsManager.java")
LA = os.path.join(J, "org/telegram/ui/LaunchActivity.java")
SAH = os.path.join(J, "org/telegram/ui/Adapters/SearchAdapterHelper.java")

BOT = "org.telegram.messenger.kamigram.KamiGramAnimeBot"


def die(msg):
    sys.stderr.write("r138: %s\n" % msg)
    sys.exit(1)


def read(path):
    with io.open(path, encoding="utf-8") as f:
        return f.read()


def write(path, src):
    with io.open(path, "w", encoding="utf-8") as f:
        f.write(src)


def patch_once(path, anchor, replacement, mark, label):
    src = read(path)
    if mark in src:
        print("r138: %s уже применён" % label)
        return
    n = src.count(anchor)
    if n != 1:
        die("%s: якорь найден %d раз (ожидался 1) в %s" % (label, n, path))
    write(path, src.replace(anchor, replacement, 1))
    print("r138: %s применён" % label)


# ------------------------------------------------------------------ 1. getUser
patch_once(
    MC,
    "    public TLRPC.User getUser(Long id) {\n        if (id == 0) {\n",
    "    public TLRPC.User getUser(Long id) {\n"
    "        /* KAMIGRAM_ANIME_USER_R138: локальный бот @anime */\n"
    "        if (id != null && id == " + BOT + ".BOT_ID) {\n"
    "            return " + BOT + ".getBotUser();\n"
    "        }\n"
    "        if (id == 0) {\n",
    "KAMIGRAM_ANIME_USER_R138",
    "getUser: бот",
)

# ------------------------------------------------------------------ 2. getDialogs
patch_once(
    MC,
    "    public ArrayList<TLRPC.Dialog> getDialogs(int folderId) {\n"
    "        ArrayList<TLRPC.Dialog> dialogs = dialogsByFolder.get(folderId);\n"
    "        if (dialogs == null) {\n"
    "            return new ArrayList<>();\n"
    "        }\n"
    "        return dialogs;\n"
    "    }\n",
    "    public ArrayList<TLRPC.Dialog> getDialogs(int folderId) {\n"
    "        ArrayList<TLRPC.Dialog> dialogs = dialogsByFolder.get(folderId);\n"
    "        if (dialogs == null) {\n"
    "            return new ArrayList<>();\n"
    "        }\n"
    "        /* KAMIGRAM_ANIME_DIALOG_R138: локальный бот @anime в списке */\n"
    "        return " + BOT + ".injectDialog(currentAccount, folderId, dialogs);\n"
    "    }\n",
    "KAMIGRAM_ANIME_DIALOG_R138",
    "getDialogs: бот в списке",
)

# ------------------------------------------------------------------ 3. loadMessages
# Вставка — после открывающей скобки 21-аргументной перегрузки; сигнатуру
# проверяем целиком, чтобы не зацепить соседние перегрузки.
_sig21 = "    public void loadMessages(long dialogId, long mergeDialogId, boolean loadInfo, int count, int max_id, int offset_date, boolean fromCache, int midDate, int classGuid, int load_type, int last_message_id, int mode, long threadMessageId, int loadIndex, int first_unread, int unread_count, int last_date, boolean queryFromServer, int mentionsCount, boolean isTopic) {\n"
_src = read(MC)
if "KAMIGRAM_ANIME_LOAD_R138" in _src:
    print("r138: loadMessages: история бота уже применён")
else:
    if _src.count(_sig21) != 1:
        die("loadMessages: сигнатура найдена %d раз (ожидался 1)" % _src.count(_sig21))
    _repl = (_sig21
        + "        /* KAMIGRAM_ANIME_LOAD_R138: история бота — локально */\n"
        + "        if (dialogId == " + BOT + ".BOT_ID) {\n"
        + "            " + BOT + ".loadHistory(currentAccount, count, max_id, load_type, last_message_id, mode, classGuid, loadIndex);\n"
        + "            return;\n"
        + "        }\n")
    write(MC, _src.replace(_sig21, _repl, 1))
    print("r138: loadMessages: история бота применён")

# ------------------------------------------------------------------ 4. sendCallback
patch_once(
    SMH,
    "    public void sendCallback(final boolean cache, final MessageObject messageObject, final TL_keyboard.KeyboardButtonProto button, TLRPC.InputCheckPasswordSRP srp, TwoStepVerificationActivity passwordFragment, final ChatActivity parentFragment) {\n"
    "        if (messageObject == null || button == null || parentFragment == null) {\n",
    "    public void sendCallback(final boolean cache, final MessageObject messageObject, final TL_keyboard.KeyboardButtonProto button, TLRPC.InputCheckPasswordSRP srp, TwoStepVerificationActivity passwordFragment, final ChatActivity parentFragment) {\n"
    "        /* KAMIGRAM_ANIME_CALLBACK_R138: кнопки бота — локально */\n"
    "        if (" + BOT + ".isBotMessage(messageObject)) {\n"
    "            " + BOT + ".onCallback(currentAccount, parentFragment, messageObject, button);\n"
    "            return;\n"
    "        }\n"
    "        if (messageObject == null || button == null || parentFragment == null) {\n",
    "KAMIGRAM_ANIME_CALLBACK_R138",
    "sendCallback: кнопки бота",
)

# ------------------------------------------------------------------ 5. sendMessage
patch_once(
    SMH,
    "    public void sendMessage(SendMessageParams sendMessageParams) {\n",
    "    public void sendMessage(SendMessageParams sendMessageParams) {\n"
    "        /* KAMIGRAM_ANIME_SEND_R138: сообщения боту — локально */\n"
    "        if (sendMessageParams != null && sendMessageParams.peer == " + BOT + ".BOT_ID) {\n"
    "            " + BOT + ".onUserMessage(currentAccount, sendMessageParams);\n"
    "            return;\n"
    "        }\n",
    "KAMIGRAM_ANIME_SEND_R138",
    "sendMessage: входящие бота",
)

# ------------------------------------------------------------------ 6. sendRequestInternal
patch_once(
    CM,
    "    private void sendRequestInternal(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, "
    "QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {\n",
    "    private void sendRequestInternal(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, "
    "QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {\n"
    "        /* KAMIGRAM_ANIME_NET_R138: запросы к боту отвечаются локально */\n"
    "        if (" + BOT + ".interceptRequest(object, onComplete)) {\n"
    "            return;\n"
    "        }\n",
    "KAMIGRAM_ANIME_NET_R138",
    "sendRequestInternal: сеть бота",
)

# ------------------------------------------------------------------ 7. runLinkRequest
patch_once(
    LA,
    "        if (state == 0 && ChatActivity.SCROLL_DEBUG_DELAY && progress != null) {\n",
    "        /* KAMIGRAM_ANIME_LINK_R138: t.me/anime открывает локального бота */\n"
    "        if (" + BOT + ".isAnimeLink(username, group, sticker, emoji, botUser, botChat, botChatAdminParams, message, contactToken, folderSlug)) {\n"
    "            try {\n"
    "                if (progress != null) {\n"
    "                    progress.end();\n"
    "                }\n"
    "            } catch (Throwable ignore) {\n"
    "            }\n"
    "            " + BOT + ".openBotChat(this, intentAccount);\n"
    "            return;\n"
    "        }\n"
    "        if (state == 0 && ChatActivity.SCROLL_DEBUG_DELAY && progress != null) {\n",
    "KAMIGRAM_ANIME_LINK_R138",
    "runLinkRequest: ссылка @anime",
)

# ------------------------------------------------------------------ 8. deleteDialog
patch_once(
    MC,
    "    public void deleteDialog(final long did, int onlyHistory, boolean revoke) {\n",
    "    public void deleteDialog(final long did, int onlyHistory, boolean revoke) {\n"
    "        /* KAMIGRAM_ANIME_DELETE_R138: удаление чата бота — локально */\n"
    "        if (did == " + BOT + ".BOT_ID) {\n"
    "            " + BOT + ".deleteChat(currentAccount);\n"
    "            return;\n"
    "        }\n",
    "KAMIGRAM_ANIME_DELETE_R138",
    "deleteDialog: удаление бота",
)

# ------------------------------------------------------------------ 9. addDialogToFolder
patch_once(
    MC,
    "    public int addDialogToFolder(long dialogId, int folderId, int pinnedNum, long taskId) {\n",
    "    public int addDialogToFolder(long dialogId, int folderId, int pinnedNum, long taskId) {\n"
    "        /* KAMIGRAM_ANIME_FOLDER_R138: архив бота — локально */\n"
    "        if (dialogId == " + BOT + ".BOT_ID) {\n"
    "            " + BOT + ".setFolder(currentAccount, folderId);\n"
    "            return 0;\n"
    "        }\n",
    "KAMIGRAM_ANIME_FOLDER_R138",
    "addDialogToFolder: архив бота",
)

# ------------------------------------------------------------------ 10. поиск: до ответа сервера
patch_once(
    SAH,
    "        if (query == null) {\n"
    "            groupSearch.clear();\n"
    "            groupSearchMap.clear();\n"
    "            globalSearch.clear();\n"
    "            globalSearchMap.clear();\n"
    "            localServerSearch.clear();\n"
    "            phonesSearch.clear();\n"
    "            phoneSearchMap.clear();\n"
    "            delegate.onDataSetChanged(searchId);\n"
    "            return;\n"
    "        }\n",
    "        if (query == null) {\n"
    "            groupSearch.clear();\n"
    "            groupSearchMap.clear();\n"
    "            globalSearch.clear();\n"
    "            globalSearchMap.clear();\n"
    "            localServerSearch.clear();\n"
    "            phonesSearch.clear();\n"
    "            phoneSearchMap.clear();\n"
    "            delegate.onDataSetChanged(searchId);\n"
    "            return;\n"
    "        }\n"
    "        /* KAMIGRAM_ANIME_SEARCH_R138: бот в глобальной выдаче */\n"
    "        if (!canAddGroupsOnly && allowBots) {\n"
    "            " + BOT + ".maybeInjectSearch(currentAccount, query, globalSearch, globalSearchMap);\n"
    "        }\n",
    "KAMIGRAM_ANIME_SEARCH_R138",
    "поиск: инжект до ответа",
)

# ------------------------------------------------------------------ 11. поиск: после ответа сервера
patch_once(
    SAH,
    "                            lastFoundUsername = query.toLowerCase();\n",
    "                            lastFoundUsername = query.toLowerCase();\n"
    "                            /* KAMIGRAM_ANIME_SEARCH2_R138: бот поверх серверной выдачи */\n"
    "                            if (!canAddGroupsOnly && allowBots) {\n"
    "                                " + BOT + ".maybeInjectSearch(currentAccount, query, globalSearch, globalSearchMap);\n"
    "                            }\n",
    "KAMIGRAM_ANIME_SEARCH2_R138",
    "поиск: инжект после ответа",
)

# ------------------------------------------------------------------ 12. папки списком
patch_once(
    MC,
    "    public int addDialogToFolder(ArrayList<Long> dialogIds, int folderId, int pinnedNum, ArrayList<TLRPC.TL_inputFolderPeer> peers, long taskId) {\n",
    "    public int addDialogToFolder(ArrayList<Long> dialogIds, int folderId, int pinnedNum, ArrayList<TLRPC.TL_inputFolderPeer> peers, long taskId) {\n"
    "        /* KAMIGRAM_ANIME_FOLDER2_R138: архив бота в групповых операциях */\n"
    "        if (dialogIds != null && dialogIds.contains((Long) " + BOT + ".BOT_ID)) {\n"
    "            " + BOT + ".setFolder(currentAccount, folderId);\n"
    "            dialogIds.remove((Long) " + BOT + ".BOT_ID);\n"
    "            if (dialogIds.isEmpty()) {\n"
    "                return 0;\n"
    "            }\n"
    "        }\n",
    "KAMIGRAM_ANIME_FOLDER2_R138",
    "addDialogToFolder(list): архив бота",
)

# ------------------------------------------------------------------ 13. клавиатура
MDC = os.path.join(J, "org/telegram/messenger/MediaDataController.java")
patch_once(
    MDC,
    "    public void loadBotKeyboard(MessagesStorage.TopicKey topicKey, boolean postNotificationIfNotFound) {\n",
    "    public void loadBotKeyboard(MessagesStorage.TopicKey topicKey, boolean postNotificationIfNotFound) {\n"
    "        /* KAMIGRAM_ANIME_BOTKB_R138: нижняя клавиатура бота — локально */\n"
    "        if (topicKey != null && topicKey.dialogId == " + BOT + ".BOT_ID) {\n"
    "            " + BOT + ".postBotKeyboard(currentAccount, topicKey);\n"
    "            return;\n"
    "        }\n",
    "KAMIGRAM_ANIME_BOTKB_R138",
    "loadBotKeyboard: клавиатура бота",
)

# ------------------------------------------------------------------ 14. удаление сообщений
patch_once(
    MC,
    "    public void deleteMessages(ArrayList<Integer> messages, ArrayList<Long> randoms, TLRPC.EncryptedChat encryptedChat, long dialogId, boolean forAll, int mode, boolean cacheOnly, long taskId, TLObject taskRequest, int topicId, boolean movedToScheduled, int movedToScheduledMessageId) {\n",
    "    public void deleteMessages(ArrayList<Integer> messages, ArrayList<Long> randoms, TLRPC.EncryptedChat encryptedChat, long dialogId, boolean forAll, int mode, boolean cacheOnly, long taskId, TLObject taskRequest, int topicId, boolean movedToScheduled, int movedToScheduledMessageId) {\n"
    "        /* KAMIGRAM_ANIME_DELMSG_R138: удаление сообщений бота — локально */\n"
    "        if (dialogId == " + BOT + ".BOT_ID) {\n"
    "            " + BOT + ".deleteBotMessages(currentAccount, messages);\n"
    "            return;\n"
    "        }\n",
    "KAMIGRAM_ANIME_DELMSG_R138",
    "deleteMessages: стирание у бота",
)

print("r138: все хуки бота @anime применены")
