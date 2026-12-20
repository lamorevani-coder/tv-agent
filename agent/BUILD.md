# TV Agent APK — сборка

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
