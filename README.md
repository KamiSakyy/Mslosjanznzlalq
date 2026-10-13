# Sakura

Клиент Telegram 12.10.3 с пакетом `com.saku.tg`. Собирается из исходников DrKLO/Telegram скриптом `mod/apply-mod.sh` и workflow `.github/workflows/build-tgmod.yml`. Готовый APK публикуется в GitHub Releases.

## Что включено

- **Firebase Realtime Database вместо MTProto (r140).** Отправка сообщений, правки, удаления, «печатает», «прочитано» и «в сети» ходят через нашу базу реалтайма (`meow-874ce`), а не через датацентры Telegram: перехват вшит в `ConnectionsManager.sendRequestInternal` — единственную точку, через которую официальный Telegram отправляет любой запрос. Входящие возвращаются в интерфейс теми же апдейтами (`TL_updateNewMessage`, `TL_updateChatUserTyping`, `TL_updateReadHistoryOutbox`), поэтому дизайн и функционал Telegram не меняются. Транспорт — REST + SSE без Firebase SDK и без `google-services.json`. **Вход — ПОЧТА И ПАРОЛЬ, номер телефона Telegram не запрашивается вообще** (r141). При запуске вместо родного экрана «Ваш номер телефона» открывается полноэкранный `KamiGramLoginFragment` (подмена в `LaunchActivity.getClientNotActivatedFragment()`): те же цвета темы Telegram, поля «Почта» и «Пароль» и одна кнопка «ПРОДОЛЖИТЬ» — она входит (`accounts:signInWithPassword`), а если такой почты в базе ещё нет, тут же регистрирует (`accounts:signUp`). После входа локальный профиль Telegram создаётся сам (`KamiGramFirebase.createLocalAccount()`: `setCurrentUser` + `putUsersAndChats` + `putUser`, как в родном `LoginActivity.onAuthSuccess`, но без единого запроса к серверам Telegram), и приложение открывает список чатов тем же `presentFragment(new MainTabsActivity())`. `FIREBASE_ALLOW_AUTH` по умолчанию `0`, то есть `auth.*` к серверам Telegram не уходит. Сменить аккаунт или выйти можно в центре Sakura → «Связь» → «Аккаунт Firebase». Анонимного входа нет. **Фото, видео, голосовые и файлы идут base64-кусками прямо в RTDB** (`KamiGramFbMedia`, узлы `media/{id}/i` + `media/{id}/c/{n}`, потолок файла 16 МБ) — **Firebase Storage не используется вообще**. Входящее медиа пишется на диск по пути `FileLoader.getPathToAttach()`, и в сообщение подставляется настоящий `TL_photo` / `TL_document`, поэтому пузыри, галерея и плеер работают как в оригинале. Вход в аккаунт Telegram остаётся на MTProto (без сессии клиент не существует), остальной MTProto режется тумблером. Создание групп и каналов намеренно не добавлено. Подробно: `notes/FIREBASE-RTDB-r140.md`.
- Локальный MTProto-прокси. Ядро собрано из исходника в `mod/proxy-native` (Cloudflare-фронты из этого же исходника). Тумблер «Локальный прокси» в центре Sakura. По умолчанию включён и поднимается до входа в аккаунт. Пока он жив, маршрут его. Если не поднялся или перестал отвечать, включается встроенный SakuProxy.
- SakuProxy — запасной список встроенных прокси. Не подменяет живой локальный маршрут и не трогает прокси, который пользователь добавил сам.
- Стикеры, премиум-эмодзи, истории, GIF, инлайн-боты и остальные медиа грузятся как в оригинальном Telegram, пока не включён режим «только текст».
- Режим «только текст» — обычный тумблер. Включён: не грузятся фото, видео, аудио, файлы, стикеры, подарки, истории и прочее медиа. Выключен: всё грузится как в оригинале.
- Тумблер «Локальный прокси» реально останавливает локальный прокси. Если он выключен, маршрут 127.0.0.1 снимается. SakuProxy включается только своим тумблером.
- Поиск в списке чатов: тумблеры людей, групп, ботов и каналов. По умолчанию все включены, выдача как в Telegram.
- Кэш, автоочистка, срок хранения и плеер — как в оригинальном Telegram. Перемотка видео, аудио и музыки штатная. В центре Sakura, вкладка «Другое», пункт «Скрытый кэш»: те же три цифры, что в Android (приложение / данные / кэш), и полная разбивка папок. Очистка файлов и локальной базы не выходит из аккаунта и не удаляет сессию.
- Пункт «Поиск Sakura» в меню чата убран. Поиск в чате штатный.

## Сборка

Actions → Build TG Mod APK. Либо локально, после клона DrKLO/Telegram на коммит `9552e5541e1274b9557c9832b204dbfcaf44b3dc`:

```bash
TG_DIR=/path/to/Telegram APP_NAME=Sakura APP_PACKAGE=com.saku.tg \
  ABIS=arm64-v8a bash mod/apply-mod.sh
```

Дальше обычная сборка `TMessagesProj_App:assembleAfatRelease`. Для локального прокси нужен Android NDK: `apply-mod.sh` сам собирает `libsakura_proxy.so`.

Firebase-транспорт включён по умолчанию (`FIREBASE_RTDB=1`, `MTPROTO_KILL=1`); адрес базы и ключ переопределяются переменными `FIREBASE_DB_URL` / `FIREBASE_API_KEY`. Пакет приложения — **`com.saku.tg`** (`APP_PACKAGE`, переопределяется переменной). В консоли Firebase нужно один раз включить **Authentication → Email/Password** и вставить правила `mod/kamigram/firebase/database.rules.json`. Проверка транспорта, авторизации и медиа без Gradle и без APK: `python3 tools/check_firebase_rtdb.py` (должно напечатать `FIREBASE-CHECK: OK`).
