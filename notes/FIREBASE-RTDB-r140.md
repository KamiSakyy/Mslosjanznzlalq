# r140 — Firebase Realtime Database вместо MTProto (транспорт, медиа и аккаунт)

> Патч `P140` в `mod/apply-mod.sh` + патчер `mod/kamigram/apply_firebase_rtdb.py`.
> Классы: `KamiGramFirebase`, `KamiGramRtdb`, `KamiGramFbTransport`, `KamiGramFbRealtime`,
> `KamiGramFbService`, `KamiGramFbAuth` (почта + пароль), `KamiGramFbLogin` (окно входа),
> `KamiGramFbMedia` (фото/видео/файлы base64 в RTDB, без Firebase Storage).
> Всё вшивается в **официальные исходники Telegram** (DrKLO/Telegram, коммит `9552e554`).
> Отдельного приложения и отдельного кода нет: модифицируется сам клиент Telegram,
> дизайн и функционал которого остаются нетронутыми.

## Что именно изменилось

Telegram отправляет **любой** запрос в датацентр через одно место —
`ConnectionsManager.sendRequestInternal()`. Перехват вшит ровно туда, до
ghost-хука и до `nativeSendRequest`, то есть обработанный запрос в MTProto не
уходит вообще:

```java
/* KAMIGRAM_FIREBASE_RTDB_R140 */
if (org.telegram.messenger.kamigram.KamiGramFbTransport.intercept(currentAccount, object, onComplete)) {
    return;
}
```

| Запрос Telegram                    | Куда уходит теперь                                    |
|------------------------------------|-------------------------------------------------------|
| `messages.sendMessage`             | `PUT rooms/{комната}/m/{id}`                          |
| `messages.editMessage`             | `PATCH` того же узла (`x`, `ed`, `e`)                  |
| `messages.deleteMessages`          | `PATCH` узла: `del = 1`                                |
| `messages.setTyping`               | `rooms/{комната}/typing/{uid}`                         |
| `messages.readHistory`             | `rooms/{комната}/read/{uid}`                           |
| `account.updateStatus`             | `presence/{uid}`                                       |
| `updates.getDifference`            | пустой ответ локально — в сеть не идём                 |
| всё остальное                      | режется (`MTPROTO_KILL=1`), кроме входа и конфига       |

Входящие возвращаются в интерфейс **теми же апдейтами**, которыми Telegram
кормит `MessagesController`, поэтому список чатов, пузырьки, уведомления,
счётчики непрочитанного и галочки работают как в оригинале:

| Событие Firebase             | Апдейт в Telegram                                            |
|------------------------------|--------------------------------------------------------------|
| новое сообщение              | `TL_updateNewMessage` / `TL_updateNewChannelMessage`          |
| правка                       | `TL_updateEditMessage` / `TL_updateEditChannelMessage`        |
| удаление                     | `TL_updateDeleteMessages` / `TL_updateDeleteChannelMessages`  |
| «печатает»                   | `TL_updateUserTyping` / `TL_updateChatUserTyping`             |
| собеседник прочитал          | `TL_updateReadHistoryOutbox` (вторые галочки)                 |
| «в сети» / «был(а)»          | `TL_updateUserStatus`                                         |

Ответ на отправку — `TL_updateShortSentMessage` с нашим id сообщения: это ровно
тот объект, которым отвечает сервер Telegram, поэтому `SendMessagesHelper`
сам снимает статус «отправляется», подменяет локальный id и рисует галочку.
`pts` в ответах всегда `-1`, а входящие отдаются через
`MessagesController.processUpdateArray()` — серверные счётчики pts/seq не
трогаются и `getDifference` не запрашивается никогда.

## Раскладка базы

```
bindings/{authUid}        = { tg: "u12345", t: 1700000000 }   # токен -> uid Telegram
users/{uid}               = { n, l, u, t, v }                  # имя, фамилия, @username
presence/{uid}            = { on: true, t: 1700000000 }
inbox/{uid}/{room}        = { i: id, t: date, d: dialogId, f: uid }   # указатели комнат
media/{mediaId}/i         = { t: photo|video|audio|voice|file, n, s, m, w, h,
                              dur, vd, rd, ti, pe, c: число кусков, o, v }
media/{mediaId}/c/{n}     = "<base64 куска>"                    # до ~1 МБ на запись
rooms/{room}/meta         = { k: dm|chat|channel, d: dialogId, v, t }
rooms/{room}/ctr          = 1600000042                         # счётчик id (ETag-CAS)
rooms/{room}/m/{0000001600000042} = { i, f, u, d, x, k, r, s, e, rid, v, ed, del }
rooms/{room}/typing/{uid} = { a: "TL_sendMessageTypingAction", t: ms, p: progress }
rooms/{room}/read/{uid}   = { i: maxId, t: sec }
rooms/{room}/members/{uid}= { u: userId, t: sec }
```

* `uid` = `u{Telegram userId}` — поэтому обе стороны вычисляют ключ комнаты
  одинаково без обращения к серверу: личка `dm_{min}_{max}`, группа `g_{chatId}`,
  канал `c_{channelId}`.
* id сообщений начинаются с `1 600 000 000`, чтобы не пересечься с реальной
  историей Telegram в том же диалоге. Счётчик растёт условной записью
  (`X-Firebase-ETag` + `if-match`), поэтому два клиента не займут один id.
* Форматирование текста (жирный, курсив, ссылки, код, цитаты) переживает
  перелёт: сущности Telegram раскладываются в компактный JSON в поле `e`.

## Вход: почта и пароль вместо номера телефона (r141)

**Номер телефона Telegram не запрашивается нигде.** Экран входа подменяется в
единственном месте, где Telegram решает, что показать неактивированному клиенту:

```java
// LaunchActivity.getClientNotActivatedFragment()
BaseFragment kamiLoginFragment =
    org.telegram.messenger.kamigram.KamiGramLoginFragment.forAccount(currentAccount);
if (kamiLoginFragment != null) {
    return kamiLoginFragment;      // вместо IntroActivity / LoginActivity
}
```

`forAccount()` возвращает фрагмент, когда режим Firebase включён и
`FIREBASE_ALLOW_AUTH=0` (по умолчанию). Экран построен на цветах активной темы
Telegram (`Theme.key_windowBackgroundWhite*`, синяя кнопка
`key_windowBackgroundWhiteBlueButton`), заголовок/подзаголовок/поля/кнопка — та
же композиция, что на родном «Ваш номер телефона», только поля «Почта» и
«Пароль».

Одна кнопка «ПРОДОЛЖИТЬ»:
1. `accounts:signInWithPassword` — если аккаунт уже есть;
2. если база ответила `EMAIL_NOT_FOUND` — сразу `accounts:signUp` этим же
   нажатием, отдельного экрана регистрации нет;
3. `KamiGramFirebase.createLocalAccount()` создаёт **локальный профиль Telegram**:
   `TLRPC.TL_user` с id, вычисленным из uid Firebase (стабильный между
   переустановками), имя — из части почты до «@», `phone = ""`, затем
   `MessagesController.cleanup()` → `ConnectionsManager.setUserId()` →
   `UserConfig.clearConfig()` → `setCurrentUser()` → `saveConfig(true)` →
   `MessagesStorage.cleanup(true)` → `putUsersAndChats()` → `putUser()`. Это
   ровно рецепт родного `LoginActivity.onAuthSuccess()` минус сетевые вызовы.
   Telegram считает клиент активированным по `currentUser != null`, поэтому
   дальше всё работает штатно;
4. `presentFragment(new MainTabsActivity().prepareDialogsActivity(args), true)` —
   тот же переход к списку чатов, что делает LoginActivity после входа.

`KamiGramFbTransport.allowed()` теперь проверяет `allowAuth()` **до**
`isClientActivated()`: при `FIREBASE_ALLOW_AUTH=0` в сеть Telegram не уходит
ничего, включая `auth.*`.

## Медиа: фото, видео, голосовые и файлы — base64 в RTDB

Firebase Storage запрещён, поэтому байты живут в самой базе реалтайма
(`KamiGramFbMedia`):

1. **Исходящее.** Telegram режет файл на части и шлёт `upload.saveFilePart` /
   `upload.saveBigFilePart`. Части НЕ уходят в MTProto: они копятся в памяти по
   `file_id` и сразу получают `TL_boolTrue`, поэтому штатный прогресс отправки в
   интерфейсе продолжает крутиться.
2. На `messages.sendMedia` (или `sendMultiMedia` для альбома) собранный файл
   кодируется в base64 и кладётся кусками по 768 КБ (после base64 ~1 МБ на
   запись, лимит RTDB — 10 МБ): `media/{mediaId}/i` + `media/{mediaId}/c/{n}`.
   Размер картинки берётся из заголовка (`BitmapFactory` с `inJustDecodeBounds`),
   у видео/голосовых — из `TL_documentAttribute*`, которые Telegram и так
   передаёт в запросе.
3. Сообщение пишется в комнату как обычно, но с полем `md = mediaId`, и
   отправителю приходит `TL_updateShortSentMessage` с новым id: `SendMessagesHelper`
   сам меняет `local_id` на id, снимает «отправляется» и рисует галочку. Локальное
   медиа Telegram при этом не подменяется (в ответе `media = null`), поэтому у
   отправителя картинка показывается из его же файла.
4. **Входящее.** У узла есть `md` → куски читаются, base64 раскрывается, и файл
   пишется ровно туда, куда смотрит Telegram: путь считает
   `FileLoader.getPathToAttach()` (для фото — `{volume_id}_{local_id}.jpg`, для
   документов — `{dc_id}_{id}{ext}`). В сообщение подставляется настоящий
   `TL_photo` / `TL_document` с атрибутами (имя файла, длительность, размеры),
   дальше интерфейс работает как обычно — файл уже на диске, докачка не нужна.
5. На всякий случай `upload.getFile` для наших id отдаётся из записанного файла.

Потолок одного файла — 16 МБ (`fb_media_max_mb`), сверх него отправка честно
отказывается с понятной подсказкой: база реалтайма для гигабайтов не предназначена.
Пересылка уже существующих в Telegram медиа (когда файл не загружается заново, а
берётся из старого сообщения) не поддерживается: байтов локально может не быть.

## Транспорт без SDK

Firebase SDK и `google-services.json` не нужны — всё ходит обычным HTTPS:

* чтение/запись: `GET|PUT|PATCH|POST|DELETE {db}/{path}.json`
* **реалтайм**: `GET {db}/{path}.json` с заголовком `Accept: text/event-stream`
  — база держит соединение и присылает `put`/`patch`/`keep-alive`/`cancel`
* доступ: `?auth={idToken}` — токен выдаёт **аккаунт по почте и паролю**
  (`identitytoolkit.googleapis.com/v1/accounts:signUp` — регистрация,
  `…/accounts:signInWithPassword` — вход, `securetoken.googleapis.com/v1/token`
  — обновление по `refresh_token`). Анонимного входа нет. Пароль не сохраняется
  нигде: в настройках лежат только почта, `localId` (= uid для правил базы),
  `idToken` и `refreshToken`.
* обрывы: экспоненциальный backoff, при переподключении база сама отдаёт
  полный снимок узла, дубли отсекаются по сохранённому максимуму id

Потоки: один на личный ящик (`inbox/{uid}`), по одному на комнату (до 12,
приоритет — свежим и открытому чату), по одному на присутствие собеседников
в личках. Фоновый сервис `KamiGramFbService` (foreground, `specialUse`)
не даёт реалтайму уснуть: push от Telegram в этом режиме не приходит.

## Что нужно сделать в консоли Firebase (один раз)

Проект `meow-874ce`, база `https://meow-874ce-default-rtdb.europe-west1.firebasedatabase.app`.

1. **Authentication → Sign-in method → Email/Password**: включить. Без этого
   регистрация и вход ответят `OPERATION_NOT_ALLOWED`, а реалтайм не поднимется.
   Anonymous НЕ нужен и намеренно не используется.
2. **Realtime Database → Rules**: вставить `mod/kamigram/firebase/database.rules.json`
   (доступ по токену аккаунта + проверка участника комнаты + ограничения на размер
   медиа: `media/*/i.s <= 16 МБ`, кусок base64 `<= 1.4 МБ`).
   Для быстрой проверки подойдёт `database.rules.open.json` (открыто всем) —
   но тогда базу сможет читать кто угодно, это только на время отладки.
3. **Firebase Storage НЕ включать и не использовать**: фото, видео, голосовые и
   файлы идут base64-кусками прямо в RTDB. Ровно так же не нужны Cloud Messaging
   и Functions.

Первый запуск: центр Sakura → «Связь» → **Аккаунт Firebase (почта и пароль)** →
«Регистрация» (или «Войти», если аккаунт уже создан). Без входа реалтайм не
поднимается, а отправка честно сообщает об этом.

## Настройки в приложении

Центр Sakura → вкладка «Связь»:

* **Firebase Realtime (вместо MTProto)** — главный тумблер (по умолчанию включён)
* **Полностью отрезать MTProto** — резать всё, кроме входа
* **Вход через серверы Telegram** — без сессии Telegram не существует, поэтому
  по умолчанию включён: вход и `help.getConfig` остаются на MTProto, вся
  переписка — на Firebase
* **Аккаунт Firebase (почта и пароль)** — смена аккаунта и выход (основной вход —
  полноэкранный при запуске, см. «Вход: почта и пароль вместо номера телефона»);
  отдельное окно входа и регистрации
  (`KamiGramFbLogin`): почта, пароль, «Войти», «Регистрация», «Выйти из
  аккаунта». Открывается само при первом старте, если режима включён, а входа нет
* **Состояние Firebase** — сколько потоков живёт, когда было последнее событие,
  какие комнаты подписаны, под какой почтой выполнен вход

## Сборка

```bash
TG_DIR=/path/to/Telegram APP_NAME=Sakura APP_PACKAGE=com.saku.tg \
  FIREBASE_RTDB=1 MTPROTO_KILL=1 bash mod/apply-mod.sh
```

Конфиг проекта можно переопределить переменными `FIREBASE_DB_URL`,
`FIREBASE_API_KEY`, `FIREBASE_PROJECT_ID`, `FIREBASE_APP_ID`,
`FIREBASE_SENDER_ID`, `FIREBASE_AUTH_DOMAIN`, `FIREBASE_STORAGE_BUCKET`
(или секретами Actions — они уже проброшены в `build-tgmod.yml`).
Пустые значения = конфиг, зашитый в `KamiGramFirebase.java`.

Проверка без Gradle и без APK (секунды, на настоящих исходниках Telegram):

```bash
python3 tools/check_firebase_rtdb.py            # исходники из архива в handoff
python3 tools/check_firebase_rtdb.py --tg DIR   # на своём клоне DrKLO/Telegram
```

Скрипт прогоняет патчер, проверяет порядок хуков (Firebase до призрака и до
`nativeSendRequest`), баланс скобок, статические символы как `P110` и
идемпотентность повторного прогона.

## Ограничения версии r140 (честно)

* **Медиа — только через RTDB и только до 16 МБ.** Firebase Storage запрещён,
  поэтому фото/видео/голос/файлы идут base64 в базу: это дороже по трафику
  (~+33 % к размеру) и медленнее, чем файловое хранилище. Большие видео лучше
  не отправлять. Пересылка чужих/старых медиа не поддерживается (см. раздел
  «Медиа»). `storageBucket` в конфиге остался только как справочное поле.
* **Создание групп и каналов намеренно не добавлено** — по требованию этой версии.
* **Вход остаётся на серверах Telegram.** Логин, сессия, список контактов и
  локальная база сообщений — это MTProto-объекты Telegram; вырезать их целиком
  значит переписать клиент заново. Поэтому `auth.*` и `help.getConfig`
  пропускаются (тумблер «Вход через серверы Telegram»), а всё остальное режется.
* **История и медиафайлы не докачиваются** с серверов Telegram, пока MTProto
  отрезан: то, что уже лежит в локальной базе и кэше, работает как обычно.
* Группы/каналы: указатели рассылаются известным участникам комнаты
  (`rooms/{room}/members`), поэтому новый участник подхватывает реалтайм после
  первого же сообщения в комнату.
