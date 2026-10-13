#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Мини-компилятор для классов мода: сверяет КАЖДЫЙ вызов API Telegram с настоящими
исходниками (имя метода + число аргументов).

Зачем: в песочнице нет JDK, а одна итерация сборки в CI стоит ~50 минут. Ошибки
вида «method getStatusBarHeight cannot be applied to given types» ловятся здесь
за пару секунд.

Запуск:
    python3 tools/check_api_signatures.py                 # из архива в handoff/
    python3 tools/check_api_signatures.py --tg /path/to/Telegram
"""
import argparse
import glob
import io
import os
import re
import sys
import zipfile

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SRC = {
    "AndroidUtilities": "TMessagesProj/src/main/java/org/telegram/messenger/AndroidUtilities.java",
    "Theme": "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
    "UserConfig": "TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java",
    "MessagesController": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "MessagesStorage": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "ConnectionsManager": "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "NotificationCenter": "TMessagesProj/src/main/java/org/telegram/messenger/NotificationCenter.java",
    "FileLoader": "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "BaseFragment": "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java",
    "MainTabsActivity": "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java",
    "SharedConfig": "TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java",
    "TLRPC": "TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java",
}


def load_sources(tg_dir):
    texts = {}
    if tg_dir:
        for cls, rel in SRC.items():
            path = os.path.join(tg_dir, rel)
            if os.path.isfile(path):
                texts[cls] = io.open(path, encoding="utf-8", errors="replace").read()
        return texts
    archives = sorted(glob.glob(os.path.join(REPO, "handoff/sources/*ISHODNIK*.zip")))
    if not archives:
        sys.stderr.write("нет архива исходников в handoff/sources и не указан --tg\n")
        sys.exit(2)
    zf = zipfile.ZipFile(archives[-1])
    names = zf.namelist()
    for cls, rel in SRC.items():
        hit = [n for n in names if n.endswith(rel)]
        if hit:
            texts[cls] = zf.read(hit[0]).decode("utf-8", "replace")
    return texts


def signatures(text):
    result = {}
    for m in re.finditer(
            r"(?:public|protected)\s+(?:static\s+)?(?:final\s+)?[\w<>\[\]\.,\s]+?\s(\w+)\s*\(([^)]*)\)"
            r"\s*(?:throws [\w, \.]+)?\s*\{", text):
        name = m.group(1)
        args = m.group(2).strip()
        count = 0 if not args else len(re.split(r",(?![^<>\[\]]*[>\]])", args))
        result.setdefault(name, set()).add(count)
    for m in re.finditer(r"(?:public|protected)\s+(?:static\s+)?(?:final\s+)?[\w<>\[\]\.,\s]+?\s(\w+)\s*\(", text):
        result.setdefault(m.group(1), set())
    return result


def fields(text):
    return set(re.findall(r"(?:public|protected)\s+(?:static\s+)?(?:final\s+)?[\w<>\[\]\.,]+\s+(\w+)\s*[=;]", text))


def nested(text):
    """Вложенные классы/интерфейсы: new TLRPC.TL_message() - это не вызов метода."""
    return set(re.findall(r"(?:public|protected|private)?\s*(?:static\s+)?(?:abstract\s+)?(?:final\s+)?"
                          r"(?:class|interface|enum)\s+(\w+)", text))


def split_args(chunk):
    if not chunk.strip():
        return 0
    depth = 0
    count = 1
    for ch in chunk:
        if ch in "([{<":
            depth += 1
        elif ch in ")]}>":
            depth -= 1
        elif ch == "," and depth == 0:
            count += 1
    return count


def strip_comments(text):
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tg", default=None, help="каталог с исходниками Telegram")
    args = parser.parse_args()

    texts = load_sources(args.tg)
    if not texts:
        sys.stderr.write("исходники Telegram не найдены\n")
        sys.exit(2)
    sig = {cls: signatures(text) for cls, text in texts.items()}
    fld = {cls: fields(text) for cls, text in texts.items()}
    nst = {cls: nested(text) for cls, text in texts.items()}

    problems = []
    checked = 0
    files = sorted(glob.glob(os.path.join(REPO, "mod/kamigram/*.java")))
    for path in files:
        base = os.path.basename(path)
        if not re.search(r"(Fb|Firebase|Rtdb|LoginFragment)", base):
            continue
        text = strip_comments(io.open(path, encoding="utf-8", errors="replace").read())
        for cls in texts:
            for m in re.finditer(re.escape(cls) + r"\.(\w+)\s*\(((?:[^()]|\([^()]*\))*)\)", text):
                name = m.group(1)
                count = split_args(m.group(2))
                checked += 1
                if name in fld[cls] or name in nst[cls]:
                    continue
                if name not in sig[cls]:
                    problems.append("%s: %s.%s() — метода нет в исходниках" % (base, cls, name))
                elif sig[cls][name] and count not in sig[cls][name]:
                    problems.append("%s: %s.%s(%d арг.) — бывает только %s"
                                    % (base, cls, name, count, sorted(sig[cls][name])))

    if problems:
        print("API-CHECK: НАЙДЕНО %d проблем" % len(problems))
        for item in sorted(set(problems)):
            print("  - " + item)
        sys.exit(1)
    print("API-CHECK: OK (проверено вызовов: %d, классов Telegram: %d, файлов мода: %d)"
          % (checked, len(texts), len(files)))


if __name__ == "__main__":
    main()
