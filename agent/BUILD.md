# TV Agent APK — сборка

## Проверка relay для 0.4.2

Нужны Python 3 и `aiohttp`. Для проверки рабочей копии из корня проекта
выполните `(cd relay && python3 -B -m unittest -v)`. Переносите каталог
`relay/` целиком. В `home_winter/` должны быть `index.json` и все 20 файлов
от `snow_01.webp` до `snow_20.webp` из той же ревизии. Копии только
с исходниками и JSON недостаточно. Отсутствие сцены даёт HTTP 404.

Чтобы проверить зафиксированную ревизию в отдельном каталоге, включая
бинарные файлы и без локальных данных работающего relay, выполните
из корня репозитория в Bash

```bash
(
  set -euo pipefail
  work=$(mktemp -d)
  trap 'rm -rf -- "$work"' EXIT
  git archive HEAD relay/ | tar -xf - -C "$work"
  (cd "$work/relay" && python3 -B -m unittest -v)
)
```

## 0.4.2 · SeasonVar: фильтры каталога

Код версии 42. В модуле SeasonVar — раздел «Каталог сериалов» с
фильтрами самого сайта: происхождение (Все / Российские / Зарубежные),
жанр (21 жанр сайта), год (2027–1949), страна (107 стран; скрыта при
выбранном «Российские»), сортировка (по добавлению, популярности,
Кинопоиску, IMDb, году, названию); выдача — тот же список карточек,
что в поиске, листание страницами по 40. Серверная часть: сервис
SeasonVar получил `/api/filters` (справочники из разметки главной
страницы сайта) и `/api/catalog` — сайт свой фильтр исполняет POST'ом
на `/index.php` и возвращает ВЕСЬ отфильтрованный список простыми
ссылками без пагинации, поэтому сервис парсит список целиком (кэш
600 с) и режет на страницы сам; постеры — `cdn.svstat.net/oblojka/<id>.jpg`
(тот же URL, что в подсказке `/serialinfo/<id>/` сайта). Relay:
`seasonvar.catalog`/`seasonvar.filters` (scope observe, реклама в
профиле) и дверь `/agent/seasonvar/{catalog,filters}`. Живые итоги
под premium-сессией: российские 7 696, зарубежные 26 521, детективы
3 460, 2024 год — 2 341 (счётчики гостевого сайта: 7 727 / 26 536 /
3 480 / 2 341 — разница ~0,5 % на счётчиках, парсер на гостевой
выдаче совпал 7 727/7 727). Тесты relay: test_seasonvar 10/10;
полный suite — 4 падения, все воспроизводятся на baseline до этой
правки (home_winter, shot_magic_check, 2× module_catalog в локальном
окружении). Сборка — build-tv1.sh, успешно. Сертификат cf90bb7d….
Опубликовано в канал relay 2026-12-29: versionCode 42,
versionName 0.4.2, sha256 APK
bbd0d226dc33f95f783287ea79cdf60b1d0f72f21970ad5e06d988a9325d002c,
размер 1 504 684 байта. Установка на ТВ — кнопка владельца. Откат:
переопубликовать содержимое 0.4.1 (sha256 d1808ea5…) под
versionCode 43; серверный откат — бэкапы `*.bak-catalog-20261229T195335Z`
на rs8000.

## 0.4.1 · Модуль SeasonVar

Код версии 41. Новый нативный модуль №3 `seasonvar`
(`org.tvagent.modules.seasonvar`): каталог сериалов seasonvar.ru —
обновления, поиск, карточка сериала, выбор озвучки и серии; данные —
только от relay (`/agent/seasonvar/*`, токен устройства), сессия сайта
живёт в серверном сервисе на rs8000, ТВ кред и кук не видит. Качество
подписано сайтом per-episode в названии серии и показывается как есть.
Включённый модуль добавляет карточку в сетку EnterCord Home.
Регистрация — одна строка в `ModuleRegistry`, engine `seasonvar`
добавлен в `ModuleCatalog` и `ModuleRegistry.engines()`; запись
каталога подписана (catalog_version 2). Заодно `HomeModule.version()`
больше не возвращает захардкоженное «0.3.2», а `BuildConfig.VERSION_NAME`.
Серверная часть: сервис SeasonVar (контейнер `seasonvar` в compose
рядом с tv-relay, 127.0.0.1:18891), relay проксирует `seasonvar.*`
(status/updates/search/card — relay-side; play — свежий резолв +
`media.play`, на guarded-устройствах через memory gate; resume —
состояние на ТВ). Сборка — build-tv1.sh, успешно. Сертификат
cf90bb7d…. Опубликовано в канал relay 2026-12-29: versionCode 41,
versionName 0.4.1, sha256 APK
d1808ea523be5d1348a8d430924f08de2f05ba36316cd3ae60ecadebe123b7b1,
размер 1 500 588 байт. Установка на ТВ — кнопка владельца; после
установки модуль включается локально в списке модулей. Откат:
переопубликовать содержимое 0.4.0 (sha256 7c146d8f…) под versionCode 42.

## 0.4.0 · Hardening agy поверх 0.3.6

Код версии 40. База — опубликованная 0.3.6 (все фичи 0.3.4–0.3.6
сохранены: подписанный каталог модулей Ed25519 + anti-rollback,
intent capsule, A11yRepair auto-open, guest scopes на relay).
Поверх неё вручную перенесён Android-hardening агента Antigravity
(его патч был сделан от базы 0.3.3): 16 из 17 Java-файлов —
Navigator (ui.click по id, ui.long_click, 4-сторонний ui.scroll,
submit в ui.type, downscale ui.shot), AgentService (гонки
реконнекта WS, привязка ответов к исходному сокету, NetworkCallback,
ограниченные пулы navExec/ioExec, защита applyPayload, честный
screen.off), Updater и MainActivity (токен не уходит на чужой
origin/редиректы, лимит 64 МБ, .tmp+fsync+rename), PlayerActivity
(AudioFocus, спиннер, освобождение на onStop), Capabilities,
Knowledge, Pairing (pair_secret), TvAccessibilityService (фильтр
Toast/IME), receivers (RECEIVER_NOT_EXPORTED), Home-модули,
ModuleCatalog (семантическое сравнение JSON). A11yRepair.java НЕ
тронут: его правки agy адресовали механизм Trip/settingsEvent,
который реwork 0.3.6 уже заменил — неприменимо. AgentService и
TvAccessibilityService разрешены вручную (по одному конфликтному
ханку), остальные применены чисто. Сборка — build-tv1.sh (javac по
всем исходникам — успешно). Relay-hardening agy к этому моменту уже
стоял в проде (relay.py +339/−87, memory_gate.py, /healthz; бэкапы
*.bak-hardening-20261229T174113Z на rs8000); живые файлы relay
синхронизированы в репозиторий вместе с test_relay_hardening.py
(11/11 в изолированном окружении; полный suite 48 тестов — 1
известный pre-existing failure test_home_winter). Сертификат
cf90bb7d…. Опубликовано в канал relay 2026-12-29: versionCode 40,
versionName 0.4.0, sha256 APK
7c146d8f93b520605365e9d4bbc0dfd175e9f732b6ed61c1899ec7f142525909,
размер 1 488 223 байта. Установка на ТВ — кнопка владельца; после
замены пакета, возможно, понадобится переподключить службу
специальных возможностей. Откат: переопубликовать 0.3.6 (sha256
f47e95d23fc1ff7f5d92750076cb437b70c622e57e17725089a7f0e3fc8ccebb)
с versionCode 39 нельзя поверх 40 — откат только переустановкой
или публикацией 0.3.6-содержимого под versionCode 41.

## 0.3.6 · Служба спец. возможностей: разбор фото владельца и авто-переход в настройки

Код версии 39. Повод: фото владельца (TCL, tv-1) — «Специальные
возможности → Установленные службы»: TV Agent в списке есть, статус
«Выключено»; требование — чтобы служба появлялась при установке, как
ATV Launcher (на том же фото тоже «Выключено»).

**Живое состояние tv-1 до релиза** (relay /devices + capabilities,
2026-12-24): на ТВ стоит 0.3.5 (watch взведён на код 38,
capsule_pubkey отдаётся). Тройка A11yHealth: secure_enabled=true,
service_connected=false, control_ok=false; pre_update — все три true.
То есть разрешение в Secure **сохранилось**, система после замены
пакета службу **не переподключила** — классическая отвязка при
обновлении, а не отсутствие службы в списке и не дефект объявления.

**Разбор опубликованного артефакта** (канал relay до публикации
0.3.6 отдавал sha256 b5a19b41… — байт-в-байт локальный app-tv1.apk
0.3.5; aapt2 dump по нему): служба объявлена полностью корректно —
`.TvAccessibilityService`, label «TV Agent», exported=true,
permission BIND_ACCESSIBILITY_SERVICE, intent-filter
android.accessibilityservice.AccessibilityService, meta-data
android.accessibilityservice → @xml/accessibility_config; скомпили-
рованный конфиг в APK цел (eventTypes, feedbackGeneric, flags,
canRetrieveWindowContent, canRequestFilterKeyEvents,
canPerformGestures, canTakeScreenshot, notificationTimeout=100,
description). То же объявление дословно в артефакте 0.3.2
(versionCode 36, /tmp/app-tv1-0.3.2.apk) и в 0.2.1 — имя компонента
между релизами не менялось. Артефакт 0.3.4 отдельно не сохранялся;
0.3.4 и 0.3.5 собраны из того же единственного исходного манифеста.
Вывод: появляться в «Установленных службах» службе ничто не мешает —
она там и появляется (фото владельца). Включает службу только
владелец: обычному приложению Android включать собственную службу
доступности не даёт, у ATV Launcher на фото тот же статус.

**Найденный дефект — не объявление, а доведение до включения.**
Механизм 0.3.2 (A11yRepair) предлагает диалог только внутри
10-минутного окна от старта watch (A11yRepair.session: now-start >
600 000 → 0) и только по клику в диалоге; уведомление — в том же
окне. Владелец, открывший TV Agent позже, предложения не получает
никогда; на живом tv-1 repair_settings_opened=false. Плюс агент сам
настройки не открывал ни в одном сценарии.

**Исправление (0.3.6):** новый чистый класс решения `A11yAutoOpen`
(без Android-зависимостей) + `A11yRepair.maybeAutoOpen()`, вызов из
MainActivity.onWindowFocusChanged. Когда владелец открывает TV
Agent и служба не подключена, агент сам открывает
ACTION_ACCESSIBILITY_SETTINGS — один раз на версию (метка
Prefs.a11y_auto_opened_for_code пишется до запуска, цикла нет) —
если: разрешение есть, но система не переподключила (secure=true),
либо истории настройки нет вовсе (первый запуск после чистой
установки). Не срабатывает: служба подключена; владелец уже ходил
в настройки внутри текущего watch; разрешение было и владелец его
снял (есть история, нет разрешения) — там остаются ручная кнопка и
однострочная подсказка a11yHint на экране MainActivity. В
a11y_recovery добавлено поле auto_opened_for_code. Диалог 0.3.2 и
уведомление не тронуты.

Тесты: A11yAutoOpenTest — чистый JUnit (JUnit 4.13.2 из дистрибутива
Gradle, без Robolectric), 5/5. Robolectric-набор в песочнице по-
прежнему не запускается (среда, как у 0.3.2). Сборка — ручным путём
(build-tv1.sh). Сертификат сверен с установленным: cf90bb7d….
Опубликовано в канал relay 2026-12-24: versionCode 39,
versionName 0.3.6, sha256 APK
f47e95d23fc1ff7f5d92750076cb437b70c622e57e17725089a7f0e3fc8ccebb,
размер 1 480 031 байт; манифест GET /agent/update.json внутри хоста
совпал. Установка на ТВ — кнопка владельца; после установки открыть
TV Agent один раз — он сам перейдёт в «Специальные возможности»,
где останется ровно один переключатель владельца: выключить и
включить службу (TCL после замены пакета переподключает службу по
переключателю, не по факту разрешения в Secure).

## 0.3.5 · Шифрованные капсулы команд

Код версии 38. Агент принимает действие `capsule.deliver {blob}` —
зашифрованную капсулу команды по фиксированному контракту
`tv-agent-capsule-v1`: blob = base64(JSON `{v:1, eph, nonce, ct}`),
ключ = SHA-256(X25519(my_priv, eph_pub) || "tv-agent-capsule-v1"),
AEAD ChaCha20-Poly1305 с AAD "tv-agent-capsule-v1". Открытый текст —
JSON `{kind, payload, created_at, expires_at, nonce}`; kind ∈
play / youtube_search / type_text / launch исполняются существующими
примитивами (media.play / app.youtube_search / ui.type / app.launch).
Проверки до исполнения: подлинность AEAD, срок (окно ≤ 300 000 мс,
created_at не в будущем > 30 с), антиповтор по nonce (последние 64,
запись только после успешной проверки подлинности и срока), белый
список kind, живая доступность нужной capability. Любой провал —
`{ok:false, error:"capsule_<причина>"}`, ничего не исполняется.

Крипто — чистая Java без Android API, по одному вендорному файлу
(`org.tvagent.capsule.X25519` — RFC 7748, `ChaCha20Poly1305` —
RFC 8439; источники и лицензии — комментариями в файлах), плюс
`Capsule` (контракт, разбор и валидация). Ключ капсул — отдельная
пара X25519: генерируется при первом старте (SecureRandom),
приватный — только в SharedPreferences приложения, публичный —
в capabilities как `capsule_pubkey`; в `capabilities_state`
добавлено `capsule: available|unavailable`. Ключ подписи каталога
не затронут.

Тесты — на JVM напрямую (JUnit из дистрибутива Gradle), 12/12:
X25519 — векторы RFC 7748 §5.2 (оба) и §6.1 (Alice/Bob, общий
секрет); ChaCha20-Poly1305 — AEAD-вектор RFC 8439 §A.5 (key
808182…, nonce 070000004041424344454647, AAD 50515253c0c1c2c3c4c5c6c7,
тег 1ae10b594f09e26a7e902ecbd0600691) и случаи порчи; Capsule —
round-trip всех kind, срок/окно/будущее, повтор nonce, порча,
чужой kind. Кросс-тест (часть D контракта): фикстура родительского
агента `~/workspace/capsule-xcheck/fixture.json` — Java расшифровала
blob байт-в-байт до `expected_plaintext` и прошла полный `open()`
(kind youtube_search, payload query "cross-check"); плюс собственная
эквивалентная фикстура, сгенерированная независимой Python-реализацией
контракта в ходе работы, — CapsuleTest 6/6 на обеих.

Сборка — ручным путём (`build-manual.sh` и `build-tv1.sh`, Gradle в
песочнице недоступен по сети). Сертификат APK сверен с опубликованным
0.3.4 по живому APK 0.3.4: совпал, SHA-256 сертификата cf90bb7d….
Опубликовано в канал обновлений relay 2026-12-24: versionCode 38,
versionName 0.3.5, sha256 APK
b5a19b419c1fc371befc7a13afeec3ef5cd2efcfd84f91ab4e821bf257c23b40,
размер 1 480 031 байт; манифест `GET /agent/update.json` внутри
хоста (с токеном устройства) совпал с локальной сборкой. Установка
на ТВ — кнопка владельца; команд на реальный ТВ не отправлялось.

## 0.3.4 · Подпись каталога модулей на стороне агента

Код версии 37. Агент проверяет Ed25519-подпись каждой записи каталога
модулей вшитым публичным ключом (`CatalogSignature`,
`key_id ed25519-9620e88016cb1398`), сверяет sha256 тела и держит
антиоткат по монотонной `catalog_version`. Приватный ключ — только
`~/.tv-agent-signing/catalog-signing.key` на сборочной машине, на relay
уезжает готовая оболочка `relay/modules.signed.json` (подписывать:
`tools/sign_catalog.py sign --version N`). Relay при этом остаётся
совместим с агентом 0.3.2: пакет по-прежнему `v=1`, поля подписи —
добавочные. Описание — PROTOCOL.md §6.3.

Плюс: в `capabilities` добавлена явная карта `capabilities_state`
(accessibility / screenshot / home_keys / navigation / media / volume →
available | unavailable) из тех же фактов здоровья.

Сборка — как 0.3.2, ручным путём (`build-tv1.sh` / `build-manual.sh`,
Gradle в песочнице недоступен по сети). Новые крипто-классы — чистая
Java без Android API, их тесты (`Ed25519VerifyTest`,
`CatalogSignatureTest`) прогнаны на JVM напрямую: 10/10, включая
вектор RFC 8032 и end-to-end проверку боевого пакета relay.
Robolectric-набор в песочнице не запускается (та же среда, что у
0.3.2); `ModuleCatalogSignedTest` — для Gradle-окружения.

Сертификат APK сверен с опубликованным 0.3.2 (манифест relay,
sha256 e408f8df…): совпал, SHA-256 сертификата cf90bb7d….
Опубликовано в канал обновлений relay 2026-12-24: versionCode 37,
sha256 APK 53557015ee7e558e7e02ffdde16180d6270348c1dbbe5775180b8e47feda330f.
Установка на ТВ — кнопка владельца; после замены пакета, возможно,
понадобится переподключить службу специальных возможностей.

## 0.3.3 · Relay: протокол 1.1 (health и жизненный цикл команд)

Релиз только relay, APK не меняется: агент 0.3.2 совместим без
изменений, новая сборка APK не выпускается и канал обновлений не
задействован. В relay добавлены: поле `health` и `protocol_version`
в `GET /devices` и `hello_ok`; журнал команд `commands.jsonl`
(идемпотентность по `cmd_id`, `ttl_ms`, статусы
accepted/executed/failed/timeout/expired); `GET /cmd_status/<cmd_id>`
с гостевой областью видимости. Офлайн-очереди по-прежнему нет —
осознанный дизайн. Описание — PROTOCOL.md §12, тесты —
`relay/test_protocol_v11.py`.

Проверки из корня репозитория

```sh
(cd relay && python3 -B -m unittest)
```

## 0.3.2 · Возврат из специальных возможностей

Код версии 36. Изменения касаются Android-клиента. Версия relay от 0.3.1
совместима. Перед обновлением убедитесь, что у TV Agent есть разрешение
и служба подключена. Установите поверх версии 35 с той же подписью.
Приёмка на телевизоре описана в [MODULES.md](MODULES.md).
Службу подключает Android. Проверка на стенде охватывает переход в настройки,
возврат и запоздалые события окон. Проверка на TCL требуется отдельно.

## 0.3.1 · EnterCord Home

Код версии 35. Для загрузки коллекции разместите обновлённый `relay.py`
вместе с каталогом `relay/home_winter/` рядом с ним. В каталоге находятся
индекс и 20 изображений WebP. Изображения созданы для проекта генератором
изображений. Они не входят в APK. Каталог нужен для тестов Gradle.
На старом relay работает встроенное озеро. Клиент загружает дополнительные
пейзажи по выбору владельца через HTTPS.

Проверки из корня репозитория

```sh
(cd relay && python3 -B -m unittest -q)
(cd agent && gradle :app:assembleDebug :app:testDebugUnitTest)
```

Для обновления используйте сертификат установленной версии `org.tvagent`.
Проверьте подпись APK и сценарии из [MODULES.md](MODULES.md) до публикации.

## 0.3.0 · Каталог модулей

Код версии 34. Для сервера нужны `relay.py`, `module_catalog.py`,
`modules.json` и действующий `memory_gate.py`. При сборке контейнера включите
новые файлы в тот же каталог. Сначала проверьте совместимость на стенде.
Старый агент продолжает обмен по прежнему протоколу. На новом агенте со
старым сервером остаются доступны встроенные модули.

Из каталога relay запустите `python3 -B -m unittest`. В каталоге agent
проверьте `gradle :app:assembleDebug :app:testDebugUnitTest`. Сверьте сертификат
с установленным APK. Для приёмки используйте [MODULES.md](MODULES.md).
Изменения совместимых описаний после установки этой версии требуют только
обновления серверного файла каталога.

## 0.2.30 · EnterCord Home 0.2.6

Код версии 33. Сверьте подпись с 0.2.29 и установите поверх версии 32
с сохранением данных. На TCL проверьте подключение службы специальных
возможностей после обновления и при выходе из ожидания по [MODULES.md](MODULES.md).
При задержке подключения запишите время и укажите, переключал ли владелец
службу вручную. Само событие подключения не раскрывает причину.

В каталоге `agent` с Android SDK 34 выполните

```sh
gradle :app:assembleDebug :app:testDebugUnitTest
```

Используйте доверенное окружение JDK. Настройку корпоративных сертификатов
оставляйте в личном Gradle-конфиге. Зависимости Robolectric и JUnit относятся
только к тестам. Инструкции для проверки на пульте приведены в [MODULES.md](MODULES.md).

Прежде чем обновлять работающий телевизор, сравните сертификаты старого и нового
APK с помощью `apksigner verify --print-certs`. Для установки поверх действующего
агента используйте исходный ключ подписи и больший versionCode. При несовпадении
ключа остановитесь. Удаление приложения очистит его локальную память и настройки.
Секреты и ключи в Git не добавляйте. Вариант `build-tv1.sh` предназначен только
для доверенной сборочной среды владельца. Тестовые сборки в relay не публикуются.

## Историческая сборка 0.1.0

- APK: `app/build/outputs/apk/debug/app-debug.apk`
- Размер: **1 155 723 байта**
- sha256: **98524b0781d3c37c9496388a0d322e366098a2f3cd164773b63a4cd2e6c9514e**
- Пакет `org.tvagent`, versionName 0.1.0, minSdk 26, targetSdk 34
- Проверено `apksigner verify` (debug-подпись) и `aapt2 dump badging`:
  есть и обычная, и leanback launchable-activity (MainActivity).

### Честно про Gradle в этой песочнице

`./gradlew assembleDebug` в этой VM **не проходит не из-за проекта**, а из-за
среды: JVM-демон Gradle запускается рантаймом в изолированном сетевом
неймспейсе — его HTTP-запросы к репозиториям (через локальный прокси) получают
connection reset, не доходя до прокси (проверено: тот же прокси из curl,
HttpURLConnection и Apache HttpClient 4/5 в обычных процессах работает;
sdkmanager падает так же). Плюс egress-прокси делает TLS-MITM, поэтому Java
нужен кастомный truststore с CA песочницы.

Проект при этом полноценный Gradle-проект (AGP 8.3.2, Gradle 8.7,
`gradlew`/`gradlew.bat`/wrapper jar и properties на месте): на обычной
машине или в CI `./gradlew assembleDebug` должен собираться как есть.

### Как собран APK здесь

`./build-manual.sh` — те же шаги, что делает AGP, штатными инструментами
SDK: aapt2 compile/link → javac (UTF-8, против android.jar + OkHttp 4.12.0 /
Okio / kotlin-stdlib, скачанных с Maven Central) → d8 → zipalign →
apksigner (debug keystore). BuildConfig в скрипте повторяет дефолты из
`app/build.gradle` один в один.

### Окружение сборки (всё в ~/workspace/tools/android-tv/)

- JDK: Temurin 17.0.21 (`jdk/`)
- Android SDK: platforms;android-34 + build-tools;34.0.0 (`sdk/`, расставлены
  вручную из официальных zip с dl.google.com — sdkmanager в песочнице недоступен)
- Gradle 8.7 (`gradle/gradle-8.7/`) — для wrapper и обычной машины
