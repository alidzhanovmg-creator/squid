# Подготовка Codespace для Shmel Proxy

Этот список описывает среду разработки для Android-приложения Shmel Proxy и содержит готовый промт для настройки аналогичного Codespace. Каталог `.devcontainer/` закрепляет эту конфигурацию для автоматического создания Codespace.

## Обязательные пакеты и инструменты

### Системные пакеты Linux

Для Debian/Ubuntu-образа:

| Пакет | Для чего нужен |
|---|---|
| `openjdk-17-jdk` | JDK 17 для Gradle и Android Gradle Plugin |
| `git` | Получение исходников и работа с репозиторием |
| `curl` | Загрузка Android SDK Command-line Tools, если их нет в базовом образе |
| `unzip` | Распаковка Android SDK Command-line Tools |
| `zip` | Вспомогательный инструмент для архивов |
| `ca-certificates` | TLS-соединения с репозиториями и сервисами загрузки |

Названия пакетов приведены для Debian/Ubuntu. Если базовый Codespace-образ уже содержит нужный пакет, устанавливать его повторно не нужно.

### Android SDK

Установить Android SDK в `/opt/android-sdk` и сделать доступными `ANDROID_HOME` и `ANDROID_SDK_ROOT`, указывающими на этот каталог.

| Компонент SDK | Статус | Назначение |
|---|---|---|
| Android SDK Command-line Tools (`cmdline-tools;latest`) | Обязательно | `sdkmanager` и управление компонентами SDK |
| Android SDK Platform `android-36` | Обязательно | `compileSdk = 36` и `targetSdk = 36` |
| Android SDK Build-Tools `35.0.0` | Обязательно | Эту версию запрашивает Gradle при сборке текущего проекта |
| Android SDK Platform-Tools (`platform-tools`) | Рекомендуется | `adb`, установка APK и просмотр Logcat |
| Android Emulator (`emulator`) | Необязательно | Запуск Android-эмулятора, если образ Codespace поддерживает аппаратную виртуализацию |
| Образ эмулятора API 34+ с ABI `x86_64` | Необязательно | Базовая проверка установки и интерфейса |
| Android NDK `28.2` | Не требуется для обычной сборки | Нужен только при пересборке native AAR из исходников |

Компоненты SDK устанавливаются через `sdkmanager`; при установке нужно принять лицензии Android SDK.

## Инструменты и версии проекта

- **JDK:** 17; в текущей инструкции проекта используется `/usr/lib/jvm/java-17-openjdk-amd64`.
- **Gradle:** Wrapper 8.13 из репозитория (`./gradlew`); отдельный системный Gradle не нужен.
- **Android Gradle Plugin:** 8.13.2.
- **Kotlin:** 2.0.21, включая Kotlin Compose plugin.
- **Android SDK Platform:** API 36; минимальная версия приложения — API 34.
- **ABI приложения:** `arm64-v8a` и `x86_64`.
- **Зависимости:** загружаются Gradle из Google Maven, Maven Central и Gradle Plugin Portal; нужен сетевой доступ к этим репозиториям.
- **Native-компонент:** `app/libs/hev-socks5-tunnel.aar` уже находится в репозитории. NDK не нужен, чтобы собрать приложение с этим AAR.
- **SDK-путь:** проект ожидает `sdk.dir=/opt/android-sdk` в локальном `local.properties`. Это локальная настройка машины; не добавлять её в Git.

## Необязательные инструменты

- **Android Studio** — удобна для разработки, эмулятора и Logcat, но для сборки через терминал не требуется.
- **Физическое Android-устройство API 34+** с поддерживаемой ABI — необходимо для полноценной проверки VPN и сетевой работы.
- **Squid-прокси для тестирования** — нужен для функциональной проверки подключения; адрес и учётные данные не хранить в исходниках или конфигурации Codespace.

## Готовый промт для настройки Codespace

```text
Подготовь в этом репозитории GitHub Codespace для разработки и сборки Android-приложения Shmel Proxy.

Сначала изучи PASPORT.md, README.md, app/build.gradle.kts,
gradle/libs.versions.toml и gradle/wrapper/gradle-wrapper.properties.
Считай эти файлы источником истины для требований проекта. Не меняй исходный
код приложения, версии Gradle/плагинов/библиотек и уже существующие файлы,
не связанные с конфигурацией Codespace.

Создай минимальную конфигурацию .devcontainer, подходящую для текущего
Codespaces Linux-образа. Она должна:

1. Обеспечить JDK 17, git, curl, unzip, zip и ca-certificates.
2. Установить Android SDK в /opt/android-sdk (или использовать SDK,
   уже установленный базовым образом, если он доступен и соответствует требованиям).
3. Установить Android SDK Command-line Tools, платформу android-36,
   Build-Tools 35.0.0 и Platform-Tools. Принять лицензии SDK автоматически
   только в рамках штатной настройки devcontainer.
4. Настроить ANDROID_HOME и ANDROID_SDK_ROOT на каталог SDK и обеспечить
   использование JDK 17.
5. Создать локальный local.properties с sdk.dir=/opt/android-sdk только
   внутри Codespace; не коммитить его и не записывать в конфигурацию секреты.
6. Не устанавливать глобальный Gradle: проект использует ./gradlew
   (Wrapper 8.13). Не устанавливать NDK для обычной сборки: AAR уже включён
   в app/libs. NDK 28.2 нужен только для отдельной пересборки native AAR.
7. Сохранить короткую и повторно запускаемую настройку (без дублирования
   установок, если компоненты уже присутствуют). Использовать официальные
   Android SDK Command-line Tools и стандартные репозитории проекта.

После настройки проверь версии Java и SDK и доступность ./gradlew. Если
выполняешь ./gradlew assembleDebug, учитывай, что сборочная задача проекта
обновляет строку версии в README.md и архивирует APK в apk-archive/.
Проверь git status после проверки, не откатывай чужие изменения и не включай
сгенерированные артефакты в коммит. Если сборка не удалась из-за недоступного
интернета, SDK-компонента или ограничения эмуляции, сообщи точную причину,
а не скрывай ошибку.

В конце перечисли созданные файлы, установленные SDK-компоненты и результаты
проверок. Не выводи и не запрашивай секреты Squid-прокси.
```

## Проверка после создания Codespace

```bash
java -version
echo "$ANDROID_HOME"
test -x "$ANDROID_HOME/platform-tools/adb"
./gradlew --version
./gradlew assembleDebug
```

Сборка APK:

```text
app/build/outputs/apk/debug/Shmel Proxy-<версия>.apk
```

Обрати внимание: `assembleDebug` обновляет версию в `README.md` и архивирует APK в `apk-archive/`. Проверь `git status` после сборки и не коммить локально сгенерированные изменения без необходимости.

## Документы проекта

- [PASPORT.md](./PASPORT.md) — паспорт требований к устройству и инструментарию.
- [README.md](./README.md) — описание приложения и инструкция сборки.
- [app/build.gradle.kts](./app/build.gradle.kts) — Android SDK, ABI и зависимости приложения.
- [gradle/libs.versions.toml](./gradle/libs.versions.toml) — версии плагинов и библиотек.
- [gradle/wrapper/gradle-wrapper.properties](./gradle/wrapper/gradle-wrapper.properties) — версия Gradle Wrapper.
