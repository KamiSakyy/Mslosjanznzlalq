#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Проверка транспорта Firebase Realtime (r140) БЕЗ полной сборки APK.

Зачем: патч P140 вшивает перехват в официальный ConnectionsManager, а ошибка
в якорях или в символах стоит 40 минут Gradle. Этот скрипт за секунды
прогоняет патчер на настоящих исходниках Telegram и проверяет результат.

Исходники берутся из TG_DIR, а если его нет — из архива полного исходника в
handoff/sources (там же лежит пропатченное r66 дерево официального Telegram).

Запуск:
    python3 tools/check_firebase_rtdb.py                 # на архиве из handoff
    python3 tools/check_firebase_rtdb.py --tg /path/Telegram
"""
import argparse
import collections
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PATCHER = os.path.join(REPO, "mod/kamigram/apply_firebase_rtdb.py")
CLASSES = ["KamiGramFirebase", "KamiGramRtdb", "KamiGramFbTransport",
           "KamiGramFbRealtime", "KamiGramFbService", "KamiGramFbAuth",
           "KamiGramFbLogin", "KamiGramFbMedia", "KamiGramLoginFragment"]
NEEDED = [
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/AndroidManifest.xml",
]
MARK = "KAMIGRAM_FIREBASE_RTDB_R140"


def fail(message):
    sys.stderr.write("FIREBASE-CHECK: %s\n" % message)
    sys.exit(1)


def find_archive():
    folder = os.path.join(REPO, "handoff/sources")
    if not os.path.isdir(folder):
        return None
    for name in sorted(os.listdir(folder)):
        if name.endswith(".zip") and "ISHODNIK" in name.upper():
            return os.path.join(folder, name)
    for name in sorted(os.listdir(folder)):
        if name.endswith(".zip"):
            return os.path.join(folder, name)
    return None


def prepare(tg_dir):
    """Рабочее дерево с настоящими файлами Telegram."""
    work = tempfile.mkdtemp(prefix="kami-firebase-check-")
    if tg_dir:
        for rel in NEEDED:
            src = os.path.join(tg_dir, rel)
            if not os.path.isfile(src):
                fail("в TG_DIR нет %s" % rel)
            dst = os.path.join(work, rel)
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            shutil.copyfile(src, dst)
        return work
    archive = find_archive()
    if not archive:
        fail("нет ни --tg, ни архива исходников в handoff/sources")
    with zipfile.ZipFile(archive) as pack:
        names = set(pack.namelist())
        for rel in NEEDED:
            if rel not in names:
                fail("в архиве %s нет %s" % (os.path.basename(archive), rel))
            pack.extract(rel, work)
    sys.stderr.write("FIREBASE-CHECK: исходники из %s\n" % os.path.basename(archive))
    return work


def run_patcher(work):
    result = subprocess.run([sys.executable, PATCHER, work],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    text = result.stdout.decode("utf-8", "replace")
    if result.returncode != 0:
        sys.stderr.write(text)
        fail("патчер упал с кодом %d" % result.returncode)
    return text


def read(path):
    with io.open(path, encoding="utf-8") as handle:
        return handle.read()


def strip_java(source):
    """Убрать строки и комментарии, чтобы считать скобки честно."""
    out = []
    i = 0
    n = len(source)
    while i < n:
        ch = source[i]
        if ch == '"':
            i += 1
            while i < n and source[i] != '"':
                i += 2 if source[i] == "\\" else 1
            i += 1
            out.append('""')
            continue
        if ch == "'":
            i += 1
            while i < n and source[i] != "'":
                i += 2 if source[i] == "\\" else 1
            i += 1
            out.append("''")
            continue
        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            while i < n and source[i] != "\n":
                i += 1
            continue
        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                i += 1
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def check_syntax(kami_dir):
    for name in CLASSES:
        path = os.path.join(kami_dir, name + ".java")
        if not os.path.isfile(path):
            fail("класс не скопирован в дерево: %s" % name)
        body = strip_java(read(path))
        if body.count("{") != body.count("}"):
            fail("%s: скобки не сбалансированы" % name)
        if body.count("(") != body.count(")"):
            fail("%s: круглые скобки не сбалансированы" % name)
        body_raw = read(path)
        if MARK not in body_raw and not re.search(r"KAMIGRAM_FIREBASE_[A-Z]+_R14[0-9]", body_raw):
            fail("%s: нет маркера %s" % (name, MARK))


PKG_RE = re.compile(r"org\.telegram\.(?:messenger|ui\.Components)\.kamigram\.([A-Za-z_][A-Za-z0-9_]*)")
CALL_RE = re.compile(r"\b(Kami[A-Za-z0-9_]*|ThemeHook)\s*\.\s*([A-Za-z_][A-Za-z0-9_]*)\s*\(")
DECL_RE = re.compile(
    r"^[ \t]*(?:(?:public|protected|private|static|final|synchronized|abstract|native|default)\s+)*"
    r"[\w<>\[\],\.\s]+?\b(\w+)\s*\(", re.MULTILINE)
FIELD_RE = re.compile(
    r"^[ \t]*(?:(?:public|protected|private|static|final|volatile|transient)\s+)+"
    r"[\w<>\[\],\.]+\s+(\w+)\s*[=;]", re.MULTILINE)


def copy_mod_package(kami_dir):
    """Доложить остальные классы мода: проверка символов должна видеть пакет целиком."""
    repo_kami = os.path.join(REPO, "mod/kamigram")
    for name in sorted(os.listdir(repo_kami)):
        if not name.endswith(".java"):
            continue
        target = os.path.join(kami_dir, name)
        if os.path.exists(target):
            continue
        os.makedirs(kami_dir, exist_ok=True)
        shutil.copyfile(os.path.join(repo_kami, name), target)


def check_symbols(work):
    """Та же проверка, что P110 в apply-mod.sh: класс на месте, метод объявлен."""
    refs = collections.defaultdict(set)
    present = {}
    calls = collections.defaultdict(set)
    for dirpath, _dirs, files in os.walk(work):
        for name in files:
            if not name.endswith(".java"):
                continue
            path = os.path.join(dirpath, name)
            source = read(path)
            if os.sep + "kamigram" in dirpath + os.sep:
                present[name[:-5]] = set(DECL_RE.findall(source)) | set(FIELD_RE.findall(source))
            for symbol in PKG_RE.findall(source):
                refs[symbol].add(path)
            for klass, member in CALL_RE.findall(source):
                calls[(klass, member)].add(path)
    problems = []
    for symbol in sorted(refs):
        if symbol not in present:
            problems.append("класс %s используется, но не скопирован в дерево" % symbol)
    for (klass, member) in sorted(calls):
        if klass in present and member not in present[klass]:
            problems.append("%s.%s() вызывается, но не объявлен" % (klass, member))
    for problem in problems:
        sys.stderr.write("FIREBASE-CHECK: %s\n" % problem)
    if problems:
        fail("статическая проверка символов не прошла (%d)" % len(problems))


def check_hooks(work):
    cm = read(os.path.join(work, NEEDED[0]))
    if "KamiGramFbTransport.intercept(currentAccount, object, onComplete)" not in cm:
        fail("перехват не вшит в ConnectionsManager.sendRequestInternal")
    fire = cm.find(MARK)
    ghost = cm.find("KAMIGRAM_GHOST_HOOK")
    netfilter = cm.find("KAMIGRAM_NET_FILTER")
    native = cm.find("nativeSendRequest")
    if ghost >= 0 and fire > ghost:
        fail("перехват Firebase обязан стоять ДО призрака")
    if netfilter >= 0 and fire < netfilter:
        fail("перехват Firebase встал раньше сетевого фильтра")
    if native >= 0 and fire > native:
        fail("перехват Firebase стоит после отправки в native — запрос уже ушёл")
    launch = read(os.path.join(work, NEEDED[1]))
    if MARK not in launch:
        fail("реалтайм не поднимается в LaunchActivity")
    if "KamiGramLoginFragment.forAccount(currentAccount)" not in launch:
        fail("экран входа по почте не подменён в getClientNotActivatedFragment")
    if MARK not in read(os.path.join(work, NEEDED[2])):
        fail("комната открытого чата не подписывается в ChatActivity")
    if "KamiGramFbService" not in read(os.path.join(work, NEEDED[3])):
        fail("сервис реалтайма не зарегистрирован в манифесте")


def check_protocol(kami_dir):
    transport = read(os.path.join(kami_dir, "KamiGramFbTransport.java"))
    realtime = read(os.path.join(kami_dir, "KamiGramFbRealtime.java"))
    rtdb = read(os.path.join(kami_dir, "KamiGramRtdb.java"))
    for symbol in ("TL_messages_sendMessage", "TL_messages_editMessage",
                   "TL_messages_deleteMessages", "TL_messages_setTyping",
                   "TL_messages_readHistory", "TL_account.updateStatus",
                   "TL_updateShortSentMessage", "nextMessageId", "if-match"):
        if symbol not in transport and symbol not in rtdb:
            fail("транспорт не обрабатывает %s" % symbol)
    for symbol in ("TL_updateNewMessage", "TL_updateEditMessage", "TL_updateDeleteMessages",
                   "TL_updateUserTyping", "TL_updateChatUserTyping",
                   "TL_updateReadHistoryOutbox", "TL_updateUserStatus", "processUpdateArray"):
        if symbol not in realtime:
            fail("приёмник не отдаёт в Telegram %s" % symbol)
    for symbol in ("text/event-stream", "X-Firebase-ETag", "if-match"):
        if symbol not in rtdb:
            fail("клиент базы не умеет %s" % symbol)

    # r140: медиа base64 через RTDB (Firebase Storage запрещён) и вход по почте
    media = read(os.path.join(kami_dir, "KamiGramFbMedia.java"))
    auth = read(os.path.join(kami_dir, "KamiGramFbAuth.java"))
    login = read(os.path.join(kami_dir, "KamiGramFbLogin.java"))
    for symbol in ("TL_upload_saveFilePart", "TL_upload_saveBigFilePart",
                   "TL_messages_sendMedia", "TL_messages_sendMultiMedia",
                   "Base64.encodeToString", "Base64.decode", "getPathToAttach",
                   "TL_messageMediaPhoto", "TL_messageMediaDocument",
                   "TL_documentAttributeFilename"):
        if symbol not in media:
            fail("медиа-слой не умеет %s" % symbol)
    for banned in ("storage.googleapis.com", "firebasestorage.app/v0", "FirebaseStorage"):
        if banned in media or banned in auth:
            fail("обнаружен Firebase Storage (%s) - разрешён только RTDB" % banned)
    if "KamiGramFbMedia.sendMedia" not in transport or "KamiGramFbMedia.onUploadPart" not in transport:
        fail("транспорт не отдаёт медиа в RTDB")
    if "KamiGramFbMedia.applyIncoming" not in realtime:
        fail("приёмник не собирает входящее медиа")
    for symbol in ("accounts:signUp", "accounts:signInWithPassword",
                   "returnSecureToken", "grant_type=refresh_token"):
        if symbol not in auth:
            fail("авторизация не умеет %s" % symbol)
    for symbol in ("Войти", "Регистрация", "KamiGramFbAuth.signIn", "KamiGramFbAuth.signUp"):
        if symbol not in login:
            fail("в окне входа нет %s" % symbol)
    firebase = read(os.path.join(kami_dir, "KamiGramFirebase.java"))
    for symbol in ("KamiGramFbAuth.signedIn", "KamiGramFbAuth.token", "onAuthChanged",
                   "createLocalAccount", "setCurrentUser", "putUsersAndChats"):
        if symbol not in firebase:
            fail("ядро Firebase не связано с авторизацией (%s)" % symbol)
    if "signInOrSignUp" not in auth:
        fail("нет входа одним нажатием (signInOrSignUp)")
    gate = read(os.path.join(kami_dir, "KamiGramLoginFragment.java"))
    for symbol in ("extends BaseFragment", "MainTabsActivity", "Theme.getColor",
                   "KamiGramFbAuth.signInOrSignUp", "KamiGramFirebase.createLocalAccount",
                   "presentFragment"):
        if symbol not in gate:
            fail("экран входа не умеет %s" % symbol)
    if gate.index("allowAuth()") < 0 or "forAccount" not in gate:
        fail("экран входа не подменяет номер телефона")
    if transport.index("allowAuth()") > transport.index("isClientActivated()"):
        fail("в allowed() проверка allowAuth обязана стоять ПЕРЕД isClientActivated")
    config = read(os.path.join(REPO, "mod/kamigram/KamiGramConfig.java"))
    if "KAMIGRAM_FIREBASE_ALLOW_AUTH_DEFAULT" not in config:
        fail("нет маркера дефолта «вход через серверы Telegram»")


def check_config(kami_dir):
    config = read(os.path.join(kami_dir, "KamiGramConfig.java"))
    center = read(os.path.join(kami_dir, "KamiGramCenter.java"))
    if "KEY_FIREBASE_RTDB" not in config:
        fail("в KamiGramConfig нет ключа Firebase")
    if "Firebase Realtime" not in center:
        fail("в центре Sakura нет тумблера Firebase")
    firebase = read(os.path.join(kami_dir, "KamiGramFirebase.java"))
    url = re.search(r'DATABASE_URL = "([^"]+)"', firebase)
    if not url or "firebasedatabase" not in url.group(1):
        fail("в KamiGramFirebase нет адреса Realtime Database")
    return url.group(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tg", default=os.environ.get("TG_DIR", ""),
                        help="путь к исходникам DrKLO/Telegram")
    parser.add_argument("--keep", action="store_true", help="не удалять рабочее дерево")
    args = parser.parse_args()

    work = prepare(args.tg)
    try:
        output = run_patcher(work)
        kami = os.path.join(work, "TMessagesProj/src/main/java/org/telegram/messenger/kamigram")
        # конфиг и центр приходят из mod/kamigram: проверяем их прямо в репозитории
        repo_kami = os.path.join(REPO, "mod/kamigram")
        check_syntax(kami)
        check_hooks(work)
        copy_mod_package(kami)
        check_protocol(kami)
        check_symbols(work)
        url = check_config(repo_kami)
        # второй прогон — патчер обязан быть идемпотентным
        run_patcher(work)
        if read(os.path.join(work, NEEDED[0])).count("KamiGramFbTransport.intercept") != 1:
            fail("патчер не идемпотентен: перехват встал дважды")
        print("FIREBASE-CHECK: OK")
        print("  база       : %s" % url)
        print("  классы     : %s" % ", ".join(CLASSES))
        print("  перехват   : ConnectionsManager.sendRequestInternal (до призрака, до native)")
        print("  исходящие  : sendMessage, editMessage, deleteMessages, setTyping, readHistory, updateStatus")
        print("  входящие   : processUpdateArray (те же апдейты, что от серверов Telegram)")
        print("  медиа      : фото/видео/голос/файлы base64 в RTDB (media/{id}/c/{n}); Firebase Storage не используется")
        print("  вход       : Email/Password (accounts:signUp + accounts:signInWithPassword), анонима нет")
        print("  экран входа: полноэкранный KamiGramLoginFragment вместо номера телефона (почта + пароль)")
        print("  номер ТГ   : не запрашивается, локальный профиль создаётся сам (createLocalAccount)")
        print("  идемпотент : да")
        sys.stderr.write(output)
    finally:
        if not args.keep:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
