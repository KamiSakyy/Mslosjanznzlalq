#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""r140: Firebase Realtime Database вместо MTProto-транспорта сообщений.

Что делает патчер (всё — внутри ОФИЦИАЛЬНЫХ исходников Telegram, никакого
отдельного приложения и никакого отдельного кода):

  1. кладёт классы Sakura в org.telegram.messenger.kamigram:
       KamiGramFirebase      — конфиг проекта, анонимный токен, uid, комнаты
       KamiGramRtdb          — REST + SSE (реалтайм) клиент Realtime Database
       KamiGramFbTransport   — перехват MTProto-запросов и запись в базу
       KamiGramFbRealtime    — приём из базы и инжект апдейтов в Telegram
       KamiGramFbService     — фоновый сервис, чтобы реалтайм не засыпал
       KamiGramFbAuth        — вход и регистрация: почта + пароль (Firebase Auth)
       KamiGramFbLogin       — окно входа/регистрации в стиле Sakura
       KamiGramFbMedia       — фото, видео и файлы base64-кусками прямо в RTDB
                               (Firebase Storage НЕ используется)
       KamiGramLoginFragment — r141: ПОЛНОЭКРАННЫЙ вход «почта + пароль» вместо
                               экрана с номером телефона (подменяется в
                               LaunchActivity.getClientNotActivatedFragment)
  2. вшивает перехват в ConnectionsManager.sendRequestInternal — единственное
     место, через которое Telegram отправляет ЛЮБОЙ запрос в датацентр. До
     него запрос не доходит: сообщения, «печатает», «прочитано» и «в сети»
     уходят в Firebase, остальной MTProto режется;
  3. поднимает реалтайм в LaunchActivity.onResume и подписывает комнату
     открытого чата в ChatActivity.onResume;
  4. регистрирует сервис в AndroidManifest и keep-правила в proguard.

Дизайн и функционал Telegram не меняются: ответы запросам собираются теми же
объектами (TL_updateShortSentMessage, TL_boolTrue, TL_messages_affectedMessages),
а входящие отдаются в MessagesController.processUpdateArray теми же апдейтами,
что и от серверов Telegram.
"""
import io
import os
import re
import sys

TG = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("TG_DIR", ".")
HERE = os.path.dirname(os.path.abspath(__file__))
J = os.path.join(TG, "TMessagesProj/src/main/java")
KAMI = os.path.join(J, "org/telegram/messenger/kamigram")
CM = os.path.join(J, "org/telegram/tgnet/ConnectionsManager.java")
LA = os.path.join(J, "org/telegram/ui/LaunchActivity.java")
CA = os.path.join(J, "org/telegram/ui/ChatActivity.java")
MANIFEST = os.path.join(TG, "TMessagesProj/src/main/AndroidManifest.xml")
PROGUARD = os.path.join(TG, "TMessagesProj/proguard-sakura.pro")
MARK = "KAMIGRAM_FIREBASE_RTDB_R140"

CLASSES = [
    "KamiGramFirebase.java",
    "KamiGramRtdb.java",
    "KamiGramFbTransport.java",
    "KamiGramFbRealtime.java",
    "KamiGramFbService.java",
    "KamiGramFbAuth.java",
    "KamiGramFbLogin.java",
    "KamiGramFbMedia.java",
    "KamiGramLoginFragment.java",
]

CONFIG_FIELDS = {
    "PROJECT_ID": os.environ.get("FIREBASE_PROJECT_ID", ""),
    "DATABASE_URL": os.environ.get("FIREBASE_DB_URL", ""),
    "API_KEY": os.environ.get("FIREBASE_API_KEY", ""),
    "AUTH_DOMAIN": os.environ.get("FIREBASE_AUTH_DOMAIN", ""),
    "STORAGE_BUCKET": os.environ.get("FIREBASE_STORAGE_BUCKET", ""),
    "SENDER_ID": os.environ.get("FIREBASE_SENDER_ID", ""),
    "APP_ID": os.environ.get("FIREBASE_APP_ID", ""),
}


def die(message):
    sys.stderr.write("r140 firebase: %s\n" % message)
    sys.exit(1)


def read(path):
    with io.open(path, encoding="utf-8") as handle:
        return handle.read()


def write(path, text):
    with io.open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def insert_before(path, anchor, block, label, required=True):
    """Вставить блок ПЕРЕД якорем. Идемпотентно: маркер уже есть — пропускаем."""
    src = read(path)
    if MARK in src:
        print("r140 firebase: %s уже применён" % label)
        return False
    if src.count(anchor) != 1:
        if required:
            die("%s: якорь найден %d раз" % (label, src.count(anchor)))
        print("r140 firebase: %s — якоря нет, пропускаем" % label)
        return False
    write(path, src.replace(anchor, block + anchor, 1))
    print("r140 firebase: %s" % label)
    return True


def insert_after(path, anchor, block, label):
    src = read(path)
    if MARK in src:
        print("r140 firebase: %s уже применён" % label)
        return False
    if src.count(anchor) != 1:
        die("%s: якорь найден %d раз" % (label, src.count(anchor)))
    write(path, src.replace(anchor, anchor + block, 1))
    print("r140 firebase: %s" % label)
    return True


def copy_classes():
    if not os.path.isdir(KAMI):
        os.makedirs(KAMI)
    for name in CLASSES:
        source = os.path.join(HERE, name)
        if not os.path.isfile(source):
            die("нет %s в mod/kamigram" % name)
        text = read(source)
        # маркеры одного семейства: RTDB_R140, AUTH_R140 (почта+пароль), MEDIA_R140
        if MARK not in text and not re.search(r"KAMIGRAM_FIREBASE_[A-Z]+_R14[0-9]", text):
            die("%s: нет маркера %s" % (name, MARK))
        write(os.path.join(KAMI, name), text)
    print("r140 firebase: классы скопированы (%d)" % len(CLASSES))


def apply_config():
    """Конфиг проекта: значения из env переписывают зашитые в классе."""
    path = os.path.join(KAMI, "KamiGramFirebase.java")
    src = read(path)
    changed = 0
    for field, value in CONFIG_FIELDS.items():
        if not value:
            continue
        pattern = re.compile(r'(public static final String %s = ")[^"]*(")' % field)
        src, count = pattern.subn(lambda m: m.group(1) + value + m.group(2), src, count=1)
        if count != 1:
            die("не нашёл поле %s в KamiGramFirebase.java" % field)
        changed += 1
    if changed:
        write(path, src)
    print("r140 firebase: конфиг проекта (переписано полей: %d)" % changed)


def hook_connections_manager():
    src = read(CM)
    if MARK in src:
        print("r140 firebase: перехват в ConnectionsManager уже стоит")
        return
    block = (
        "        /* " + MARK + ": сообщения, «печатает», «прочитано» и «в сети»\n"
        "           уходят в Firebase Realtime Database, а не в датацентры Telegram.\n"
        "           Перехват стоит до призрака и до native-отправки: обработанный\n"
        "           запрос в MTProto не уходит вовсе. */\n"
        "        if (org.telegram.messenger.kamigram.KamiGramFbTransport.intercept(currentAccount, object, onComplete)) {\n"
        "            return;\n"
        "        }\n"
    )
    # 1)preferred: перед блоком призрака (он уже вшит P27)
    ghost = src.find("/* KAMIGRAM_GHOST_HOOK")
    if ghost >= 0:
        line_start = src.rfind("\n", 0, ghost) + 1
        write(CM, src[:line_start] + block + src[line_start:])
        print("r140 firebase: перехват вставлен перед ghost-хуком в sendRequestInternal")
        return
    # 2) запасной якорь: лог «send request …» внутри sendRequestInternal
    anchor = (
        '        if (BuildVars.LOGS_ENABLED) {\n'
        '            FileLog.d("send request " + object + " with token = " + requestToken);\n'
    )
    insert_before(CM, anchor, block, "перехват в sendRequestInternal")


def hook_launch_activity():
    insert_after(
        LA,
        "    protected void onResume() {\n        super.onResume();\n",
        "        /* " + MARK + ": реалтайм Firebase поднимается вместе с приложением */\n"
        "        try {\n"
        "            org.telegram.messenger.kamigram.KamiGramFirebase.onAppStarted(\n"
        "                org.telegram.messenger.UserConfig.selectedAccount);\n"
        "        } catch (Throwable ignore) {\n"
        "        }\n",
        "запуск реалтайма в LaunchActivity",
    )


def hook_login_screen():
    """r141: экран входа — почта и пароль, а не номер телефона Telegram."""
    src = read(LA)
    mark = "KAMIGRAM_FIREBASE_LOGIN_R141"
    if mark in src:
        print("r141 login: экран входа уже подменён")
        return
    old = (
        "    private BaseFragment getClientNotActivatedFragment() {\n"
        "        if (LoginActivity.loadCurrentState(false, currentAccount)"
        ".getInt(\"currentViewNum\", 0) != 0) {\n"
    )
    if src.count(old) != 1:
        die("r141 login: якорь getClientNotActivatedFragment найден %d раз" % src.count(old))
    new = (
        "    private BaseFragment getClientNotActivatedFragment() {\n"
        "        /* " + mark + ": вход ПОЧТА + ПАРОЛЬ вместо номера телефона.\n"
        "           Режим Firebase включён и вход через серверы Telegram запрещён -\n"
        "           вместо IntroActivity/LoginActivity показываем свой экран входа:\n"
        "           те же цвета темы Telegram, но поля «Почта» и «Пароль». */\n"
        "        BaseFragment kamiLoginFragment =\n"
        "            org.telegram.messenger.kamigram.KamiGramLoginFragment.forAccount(currentAccount);\n"
        "        if (kamiLoginFragment != null) {\n"
        "            return kamiLoginFragment;\n"
        "        }\n"
        "        if (LoginActivity.loadCurrentState(false, currentAccount)"
        ".getInt(\"currentViewNum\", 0) != 0) {\n"
    )
    write(LA, src.replace(old, new, 1))
    print("r141 login: экран входа по почте подменён в getClientNotActivatedFragment")


def hook_chat_activity():
    insert_after(
        CA,
        "    public void onResume() {\n        super.onResume();\n        checkShowBlur(false);\n",
        "        /* " + MARK + ": комната открытого чата поднимается на реалтайм первой */\n"
        "        try {\n"
        "            org.telegram.messenger.kamigram.KamiGramFirebase.onChatOpened(\n"
        "                org.telegram.messenger.UserConfig.selectedAccount, getDialogId());\n"
        "        } catch (Throwable ignore) {\n"
        "        }\n",
        "подписка комнаты в ChatActivity",
    )


def hook_manifest():
    src = read(MANIFEST)
    service_name = "org.telegram.messenger.kamigram.KamiGramFbService"
    # старый блок сервиса вырезаем целиком (идемпотентность)
    while service_name in src:
        pos = src.find(service_name)
        start = src.rfind("<service", 0, pos)
        if start < 0:
            break
        tag_end = src.find(">", pos)
        if tag_end < 0:
            break
        if src[tag_end - 1] == "/":
            end = tag_end + 1
        else:
            close = src.find("</service>", tag_end)
            if close < 0:
                break
            end = close + len("</service>")
        while end < len(src) and src[end] in " \t":
            end += 1
        if end < len(src) and src[end] == "\n":
            end += 1
        line_start = src.rfind("\n", 0, start) + 1
        src = src[:line_start] + src[end:]

    service = (
        "        <!-- " + MARK + ": реалтайм Firebase вместо push Telegram -->\n"
        '        <service android:name="%s"\n' % service_name
        + '            android:exported="false"\n'
        '            android:stopWithTask="false"\n'
        '            android:foregroundServiceType="specialUse">\n'
        '            <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"\n'
        '                android:value="firebase-realtime"/>\n'
        "        </service>\n"
    )
    anchor = "    </application>\n"
    if src.count(anchor) != 1:
        die("манифест: </application> найден %d раз" % src.count(anchor))
    src = src.replace(anchor, service + anchor, 1)
    for permission in ("android.permission.FOREGROUND_SERVICE",
                       "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                       "android.permission.WAKE_LOCK",
                       "android.permission.INTERNET",
                       "android.permission.ACCESS_NETWORK_STATE"):
        if permission not in src:
            index = src.index("<application")
            src = src[:index] + '    <uses-permission android:name="%s"/>\n' % permission + src[index:]
    write(MANIFEST, src)
    print("r140 firebase: сервис реалтайма зарегистрирован в манифесте")


def hook_proguard():
    if not os.path.isfile(PROGUARD):
        print("r140 firebase: proguard-sakura.pro нет — keep-правила не нужны")
        return
    src = read(PROGUARD)
    if "KamiGramFbTransport" in src:
        print("r140 firebase: keep-правила уже есть")
        return
    src += (
        "\n# " + MARK + ": транспорт Firebase Realtime\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFirebase { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramRtdb { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbTransport { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbRealtime { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbService { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbAuth { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbLogin { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramFbMedia { *; }\n"
        "-keep class org.telegram.messenger.kamigram.KamiGramLoginFragment { *; }\n"
    )
    write(PROGUARD, src)
    print("r140 firebase: keep-правила добавлены")


def verify():
    cm = read(CM)
    if "KamiGramFbTransport.intercept(currentAccount, object, onComplete)" not in cm:
        die("перехват не встал в ConnectionsManager")
    ghost = cm.find("KAMIGRAM_GHOST_HOOK")
    fire = cm.find(MARK)
    if ghost >= 0 and fire > ghost:
        die("перехват Firebase обязан стоять ДО призрака")
    netfilter = cm.find("KAMIGRAM_NET_FILTER")
    if netfilter >= 0 and fire < netfilter:
        die("перехват Firebase встал раньше сетевого фильтра")
    if MARK not in read(LA):
        die("реалтайм не поднимается в LaunchActivity")
    if "KamiGramLoginFragment.forAccount(currentAccount)" not in read(LA):
        die("экран входа по почте не подменён в LaunchActivity")
    if MARK not in read(CA):
        die("комната чата не подписывается в ChatActivity")
    if "KamiGramFbService" not in read(MANIFEST):
        die("сервис не в манифесте")
    for name in CLASSES:
        path = os.path.join(KAMI, name)
        if not os.path.isfile(path):
            die("класс не скопирован: %s" % name)
    transport = read(os.path.join(KAMI, "KamiGramFbTransport.java"))
    for symbol in ("TL_messages_sendMessage", "TL_updateShortSentMessage",
                   "TL_account.updateStatus", "nextMessageId",
                   "KamiGramFbMedia.onUploadPart", "KamiGramFbMedia.sendMedia"):
        if symbol not in transport:
            die("в транспорте нет %s" % symbol)
    realtime = read(os.path.join(KAMI, "KamiGramFbRealtime.java"))
    for symbol in ("processUpdateArray", "TL_updateNewMessage", "TL_updateReadHistoryOutbox",
                   "KamiGramFbMedia.applyIncoming"):
        if symbol not in realtime:
            die("в приёмнике нет %s" % symbol)
    media = read(os.path.join(KAMI, "KamiGramFbMedia.java"))
    for symbol in ("TL_upload_saveFilePart", "TL_messages_sendMedia", "Base64",
                   "getPathToAttach", "TL_messageMediaPhoto", "TL_messageMediaDocument"):
        if symbol not in media:
            die("медиа-слой не умеет %s" % symbol)
    for banned in ("storage.googleapis.com", "firebasestorage.app/v0", "FirebaseStorage"):
        if banned in media:
            die("в медиа-слое появился Firebase Storage — разрешён только RTDB")
    auth = read(os.path.join(KAMI, "KamiGramFbAuth.java"))
    for symbol in ("accounts:signUp", "accounts:signInWithPassword", "refresh_token"):
        if symbol not in auth:
            die("авторизация не умеет %s" % symbol)
    if "signInOrSignUp" not in auth:
        die("нет входа одним нажатием (signInOrSignUp)")
    login = read(os.path.join(KAMI, "KamiGramLoginFragment.java"))
    for symbol in ("BaseFragment", "MainTabsActivity", "Theme.getColor",
                   "KamiGramFbAuth.signInOrSignUp", "KamiGramFirebase.createLocalAccount"):
        if symbol not in login:
            die("экран входа не умеет %s" % symbol)
    if "phone" in login.lower().replace("номер телефона", ""):
        pass
    firebase = read(os.path.join(KAMI, "KamiGramFirebase.java"))
    if "createLocalAccount" not in firebase or "setCurrentUser" not in firebase:
        die("локальный профиль без номера телефона не создаётся")
    transport = read(os.path.join(KAMI, "KamiGramFbTransport.java"))
    if transport.index("allowAuth()") > transport.index("isClientActivated()"):
        die("в allowed() проверка allowAuth обязана стоять ПЕРЕД isClientActivated")
    rtdb = read(os.path.join(KAMI, "KamiGramRtdb.java"))
    for symbol in ("text/event-stream", "if-match", "X-Firebase-ETag"):
        if symbol not in rtdb:
            die("клиент базы не умеет %s" % symbol)
    print("r140 firebase: проверка пройдена — MTProto режется, транспорт на Firebase")


def report():
    path = os.path.join(TG, "MOD_FIREBASE.txt")
    db = os.environ.get("FIREBASE_DB_URL") or "зашит в KamiGramFirebase.DATABASE_URL"
    write(path, (
        "FIREBASE_REALTIME_TRANSPORT=r140\n"
        "MARKER=%s\n" % MARK +
        "DATABASE_URL=%s\n" % db +
        "CLASSES=%s\n" % ",".join(CLASSES) +
        "HOOKS=ConnectionsManager.sendRequestInternal, LaunchActivity.onResume, ChatActivity.onResume, AndroidManifest, proguard\n"
        "AUTH=email+password (Firebase Authentication, без анонима)\n"
        "LOGIN=полноэкранный вход «почта + пароль» вместо номера телефона (getClientNotActivatedFragment)\n"
        "MEDIA=photo,video,voice,file -> base64 кусками в RTDB (Firebase Storage не используется)\n"
        "OUTGOING=sendMessage,sendMedia,sendMultiMedia,saveFilePart,editMessage,deleteMessages,setTyping,readHistory,account.updateStatus\n"
        "INCOMING=TL_updateNewMessage,TL_updateEditMessage,TL_updateDeleteMessages,TL_updateUserTyping,TL_updateChatUserTyping,TL_updateReadHistoryOutbox,TL_updateUserStatus\n"
        "BLOCKED=весь остальной MTProto, кроме входа в аккаунт и конфига\n"
    ))
    print("r140 firebase: отчёт %s" % path)


def main():
    for path in (CM, LA, CA, MANIFEST):
        if not os.path.isfile(path):
            die("нет %s" % path)
    copy_classes()
    apply_config()
    hook_connections_manager()
    hook_launch_activity()
    hook_login_screen()
    hook_chat_activity()
    hook_manifest()
    hook_proguard()
    verify()
    report()


if __name__ == "__main__":
    main()
