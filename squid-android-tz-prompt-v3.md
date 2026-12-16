# Системный промпт и ТЗ (v3): Android-клиент (API 34+) для Squid-прокси

Финальный пакет инструкций для передачи в LLM с целью генерации и сборки проекта (IPv4-only, без туннелирования DNS, доменная проверка `NO_PROXY` по `Host:` / TLS SNI, нестандартные TCP-порты напрямую).

## Часть 1. Короткий системный промпт для LLM

```text
Ты — senior Android-инженер. Генерируй минимальный, сразу собираемый проект на Kotlin + Jetpack Compose (Material 3) строго по ТЗ пользователя (namespace/applicationId = ru.local.squidproxy, minSdk = 34, compileSdk = 35, targetSdk = 35, Gradle Kotlin DSL + gradle/libs.versions.toml, только IPv4).

Жёсткие ограничения:
1. Держи весь код в 5 Kotlin-файлах: MainActivity.kt, SettingsStore.kt, ProxyBridge.kt, ProxyVpnService.kt, Screens.kt. Без Hilt/Dagger, Room, Retrofit, OkHttp, kotlinx-serialization, Navigation Compose, BroadcastReceiver, bindService и RECEIVE_BOOT_COMPLETED.
2. Шифруй настройки (org.json.JSONObject с полями protocol, host, port, username, password, noProxy) только через AndroidKeyStore (alias squid_proxy_aes_key, AES-256-GCM, новый случайный 12-байтный IV на каждое сохранение) и сохраняй Base64(IV + ciphertext) в DataStore Preferences (squid_settings.preferences_pb). Не используй EncryptedSharedPreferences и androidx.security:security-crypto. При AEADBadTagException, GeneralSecurityException или битом JSON очищай запись и возвращай настройки по умолчанию.
3. IPv6 полностью отключён: в VpnService.Builder вызывай allowFamily(OsConstants.AF_INET), addAddress("10.8.0.2", 32), addRoute("0.0.0.0", 0), excludeRoute(IpPrefix) только для валидных IPv4 CIDR из NO_PROXY и addDisallowedApplication(packageName). Не вызывай allowFamily(AF_INET6), allowBypass() и addDnsServer(). Для подключения к Squid выбирай Inet4Address.
4. DNS не туннелировать (mapdns не включать, UDP в hev-socks5-tunnel отключить). Доменные правила NO_PROXY проверять по заголовку Host: для TCP 80 и по SNI из первого TLS ClientHello для TCP 443, а IPv4/CIDR — по адресу назначения. Через Squid отправлять только TCP 80 (HTTP absolute-URI + Proxy-Authorization: Basic + Connection: close и Proxy-Connection: close на первом запросе) и TCP 443 (CONNECT + Proxy-Authorization: Basic); нестандартные TCP-порты и совпадения NO_PROXY открывать напрямую через vpnService.protect(raw). При двунаправленной пересылке выставлять soTimeout = 60_000 и делать shutdownOutput() на EOF в каждую сторону.
5. Для обоих протоколов до Squid (HTTP и HTTPS) делай двухшаговое подключение: неподключённый Socket() -> vpnService.protect(raw) -> connect(InetSocketAddress(ipv4, port), 5_000), и для HTTPS оборачивай его через SSLSocketFactory.getDefault().createSocket(raw, host, port, true) с SNIHostName(host), endpointIdentificationAlgorithm = "HTTPS" и startHandshake().
6. Состояние храни в object TunnelState (MutableStateFlow) внутри ProxyVpnService.kt; при старте сервиса без Intent extras (например, Always-on VPN) читай настройки напрямую из SettingsStore. Реальную проверку статуса (HEALTHCHECK_TARGET = "example.com:443") выполняй при подключении, каждые 15 секунд и при смене сети через protect-нутый сокет: 407 -> Ошибка авторизации (407), любой другой валидный HTTP-статус (включая 200 и 403) -> Подключено, сетевая/TLS-ошибка -> Нет связи с прокси.
7. Подключай hev-socks5-tunnel через app/libs/*.aar (abiFilters: arm64-v8a, x86_64) и JNI-обёртку hev.htproxy.TProxyService (TProxyStartService(configPath: String, fd: Int): Int и TProxyStopService()). Для Android 14+ укажи FOREGROUND_SERVICE_SPECIAL_USE, android:foregroundServiceType="specialUse", PROPERTY_SPECIAL_USE_FGS_SUBTYPE, канал squid_vpn_channel, drawable ic_vpn.xml и PendingIntent кнопки «Отключить» с FLAG_IMMUTABLE. Выстави android:allowBackup="false" и исключи datastore/squid_settings.preferences_pb в data_extraction_rules.xml. Никогда не логируй пароль и Proxy-Authorization.
8. В форме настроек показывай одну строку ошибки над кнопкой «Сохранить» при невалидных полях и автоматически возвращайся на Экран 1 после успешного сохранения. Выводи полный код каждого файла без сокращений, TODO, заглушек и выдуманных версий зависимостей; все тексты UI — на русском языке. Перед ответом проверь совпадение пакетов, импортов и сигнатур между файлами.
```

---

## Часть 2. Техническое задание (v3)

### 1. Цель, идентификаторы и принцип минимализма

Разработать максимально лёгкое нативное Android-приложение на Kotlin + Jetpack Compose для маршрутизации HTTP- (TCP `80`) и HTTPS-трафика (TCP `443`) приложений устройства через внешний прокси-сервер Squid с базовой авторизацией (`Proxy-Authorization: Basic`).

* `namespace` и `applicationId`: `ru.local.squidproxy`.
* Файл DataStore Preferences: `squid_settings.preferences_pb`.
* Alias ключа в `AndroidKeyStore`: `squid_proxy_aes_key`.
* Сериализация настроек: встроенный `org.json.JSONObject` с полями `protocol`, `host`, `port`, `username`, `password`, `noProxy` (без `kotlinx-serialization` и плагинов компилятора).
* Без Hilt/Dagger, Room, Retrofit, OkHttp, Navigation Compose, `BroadcastReceiver`, `bindService`, `RECEIVE_BOOT_COMPLETED` и `androidx.security:security-crypto` — только стандартный SDK (`AndroidKeyStore`, `javax.net.ssl`, `java.net.Socket`, `android.net.VpnService`), Jetpack Compose (Material 3), `DataStore Preferences` и нативный `hev-socks5-tunnel`.
* Весь Kotlin-код размещается ровно в 5 файлах: `MainActivity.kt`, `SettingsStore.kt`, `ProxyBridge.kt`, `ProxyVpnService.kt`, `Screens.kt`.

### 2. Целевая платформа и сборка

* **Язык:** Kotlin, `minSdk = 34` (Android 14), `compileSdk = 35`, `targetSdk = 35`.
* **ABI-фильтры:** в `defaultConfig.ndk` указать `abiFilters += listOf("arm64-v8a", "x86_64")`.
* **Нативный TUN-стек:** подключать локальный AAR `hev-socks5-tunnel` из `app/libs/` через `implementation(fileTree("libs") { include("*.aar") })` с JNI-обёрткой в пакете `hev.htproxy.TProxyService` и точными сигнатурами:
  * `external fun TProxyStartService(configPath: String, fd: Int): Int`
  * `external fun TProxyStopService()`
  * Не выдумывать несуществующие Maven-координаты; в инструкции по сборке явно указать, что перед запуском APK на устройстве собранный `hev-socks5-tunnel.aar` должен лежать в `app/libs/` (иначе в рантайме будет `ClassNotFoundException` / `UnsatisfiedLinkError`).
* **UI:** Jetpack Compose + Material 3, одно `Activity`, переключение между 2 экранами через состояние (`enum class Screen { Main, Settings }`).
* **Сборка:** Gradle Kotlin DSL (`build.gradle.kts`) + `gradle/libs.versions.toml` с реально существующими совместимыми версиями зависимостей.

### 3. Архитектура маршрутизации, IPv4-only и протокол до Squid

* **Полное отключение IPv6 (IPv4-only):**
  * В `VpnService.Builder` задать адрес интерфейса `10.8.0.2/32`, MTU `1500`, вызвать `builder.allowFamily(OsConstants.AF_INET)` и `builder.addRoute("0.0.0.0", 0)`.
  * Не вызывать `allowFamily(OsConstants.AF_INET6)`, не добавлять IPv6-адреса/маршруты и не вызывать `allowBypass()`.
  * При резолве имени Squid выбирать `Inet4Address`.
  * Локальный `SOCKS5`-мост принимает только IPv4 (`ATYP = 0x01`) и доменные имена (`ATYP = 0x03`), отклоняя IPv6 (`ATYP = 0x04`).
* **DNS не туннелировать:**
  * Не вызывать `builder.addDnsServer(...)`, не включать `mapdns` в конфиге `hev-socks5-tunnel` и отключить туннелирование UDP в конфиге `hev-socks5-tunnel`, чтобы UDP/53 не уходил в Squid и системный DNS продолжал работать штатно.
* **Исключение петли маршрутизации и двухшаговый `protect(socket)`:**
  * Обязательно вызвать `builder.addDisallowedApplication(packageName)`.
  * Для каждого исходящего TCP-соединения (как к Squid, так и прямого) соблюдать строгий порядок:
    1. Создать неподключённый `val raw = Socket()`.
    2. Вызвать `vpnService.protect(raw)` (при `false` сразу закрыть сокет и вернуть ошибку).
    3. Отобрать `Inet4Address` целевого хоста и вызвать `raw.connect(InetSocketAddress(ipv4, port), 5_000)`.
    4. Если выбран канал `HTTPS` до Squid, обернуть уже подключённый `raw` через `(SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket`, явно задать `SSLParameters.serverNames = listOf(SNIHostName(host))` и `endpointIdentificationAlgorithm = "HTTPS"`, затем вызвать `startHandshake()`.
* **Разделение портов, keep-alive и half-close (`ProxyBridge.kt`):**
  * `hev-socks5-tunnel` получает `tunFd = pfd.detachFd()` и YAML-конфиг (`tunnel.mtu: 1500`, `tunnel.ipv4: 10.8.0.2`, `socks5.address: 127.0.0.1`, `socks5.port: <ephemeral>`, без `mapdns` и без UDP-релея).
  * **TCP-порт `80` (если цель не в `NO_PROXY`):** прочитать заголовки первого запроса, извлечь `Host:` для проверки доменных правил `NO_PROXY`, переписать стартовую строку в HTTP absolute-URI (`GET http://<host><path> HTTP/1.1`), добавить `Proxy-Authorization: Basic <base64(username:password)>` (UTF-8, `Base64.NO_WRAP`) и принудительно выставить `Connection: close` и `Proxy-Connection: close` (чтобы второй запрос в том же keep-alive соединении не ушёл без авторизации).
  * **TCP-порт `443` (если цель не в `NO_PROXY`):** считать первый TLS-пакет `ClientHello` (с буферизацией и последующей отправкой без изменений) для извлечения расширения SNI и проверки доменных правил `NO_PROXY`; если совпадения нет — выполнить `CONNECT <sni_or_ipv4>:443 HTTP/1.1` с `Proxy-Authorization: Basic <base64(username:password)>`, дождаться ответа `200`, переслать буферизованный `ClientHello` и прозрачно проксировать байты без расшифровки клиентского TLS.
  * **Нестандартные TCP-порты (любой порт, кроме `80` и `443`):** не отправлять в Squid — открывать прямое TCP-соединение стандартным маршрутом через `vpnService.protect(raw)`.
  * **Двунаправленная пересылка (`copyTo`):** задавать `soTimeout = 60_000` на обоих сокетах, при достижении EOF в одном направлении вызывать `shutdownOutput()` на противоположном сокете (корректный half-close) и гарантированно закрывать оба сокета в `finally`.
* **Обработка списка `NO_PROXY`:**
  * Разбирать строку/многострочный список по запятым, пробелам и переводам строк (регистронезависимо, с очисткой пробелов).
  * Поддерживать точные имена хостов (`localhost`, `internal.local`), суффиксы доменов с ведущей точкой или без (`.ru`, `example.com`), IPv4-адреса и IPv4 CIDR-подсети (`127.0.0.1`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`).
  * IPv4 и IPv4 CIDR проверяются сразу по адресу назначения `SOCKS5`; доменные правила проверяются по заголовку `Host:` (для TCP `80`) и по TLS SNI (для TCP `443`).
  * Невалидные токены, IPv6-записи (содержащие `:`) и маски вне `0..32` тихо пропускать без блокировки сохранения.
  * После вызова `builder.addRoute("0.0.0.0", 0)` для всех валидных IPv4 CIDR из `NO_PROXY` вызывать `builder.excludeRoute(IpPrefix(InetAddress.getByName(ip), prefixLen))`.
  * При совпадении с `NO_PROXY` в `ProxyBridge.kt` открывать прямое соединение через `vpnService.protect(raw)` (с отправкой уже прочитанного заголовка или `ClientHello`) в обход Squid.
* **Состояние, Always-on VPN и реальная проверка подключения (health-check):**
  * Общий `object TunnelState` внутри `ProxyVpnService.kt` с `MutableStateFlow<StatusState>` (`Отключено`, `Проверка...`, `Подключено`, `Ошибка авторизации (407)`, `Нет связи с прокси` и опциональная короткая строка причины). `Screens.kt` подписывается через `collectAsState()`.
  * Если `ProxyVpnService` запущен системой без пользовательских `extras` (например, в режиме Always-on VPN), читать настройки напрямую из `SettingsStore`.
  * Вынести хост пробы в константу `HEALTHCHECK_TARGET = "example.com:443"` в верхней части `ProxyBridge.kt`.
  * При подключении, далее каждые 15 секунд при активном VPN и сразу при смене сети (`ConnectivityManager.NetworkCallback`) отправлять `CONNECT $HEALTHCHECK_TARGET HTTP/1.1` с `Proxy-Authorization` по выбранному протоколу (`HTTP` или `HTTPS`) через двухшаговый `protect`-нутый сокет с таймаутом `5` секунд и читать строку HTTP-статуса:
    * `407` — **Ошибка авторизации (407)**;
    * любой другой валидный HTTP-статус от Squid (включая `200` и `403`) — **Подключено** (канал и логин/пароль приняты прокси);
    * таймаут, отказ TCP или ошибка TLS — **Нет связи с прокси** с коротким текстом причины.
* **Foreground Service (Android 14+):**
  * В `AndroidManifest.xml`: `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` (без `RECEIVE_BOOT_COMPLETED`).
  * На `<service>`: `android:permission="android.permission.BIND_VPN_SERVICE"`, `android:exported="false"`, `android:foregroundServiceType="specialUse"`, `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="vpn_http_proxy_tunnel" />`.
  * Канал уведомлений `squid_vpn_channel` (`NotificationManager.IMPORTANCE_LOW`), векторная иконка `res/drawable/ic_vpn.xml` (`24dp`, белый силуэт) для `setSmallIcon(R.drawable.ic_vpn)`, кнопка «Отключить» через `PendingIntent.getService` (`action = ACTION_STOP`, `PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT`).
  * Запуск через `startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`, корректная остановка по кнопке и в `onRevoke()`.

### 4. Интерфейс (минималистичный, 2 экрана)

#### Экран 1: Подключение

* **В самом верху экрана** — компактная строка реального статуса подключения с цветной точкой-индикатором (`Отключено`, `Проверка...`, `Подключено`, `Ошибка авторизации (407)`, `Нет связи с прокси`) и справа кнопка-иконка настроек.
* По центру экрана — одна кнопка переключения **«Подключить»** / **«Отключить»**.
* Под кнопкой — при наличии ошибки одна короткая строка причины (без диалогов, карточек и графиков).
* Перед запуском проверять заполненность обязательных полей и вызывать `VpnService.prepare(context)`.

#### Экран 2: Настройки

1. **Протокол** — компактный переключатель из двух пунктов: `HTTP` | `HTTPS` (по умолчанию `HTTP`).
2. **Сервер** — домен или IP прокси (обязательное, по умолчанию пусто).
3. **Порт** — число `1..65535` (обязательное, по умолчанию `3128`).
4. **Имя пользователя** — логин Squid (обязательное, по умолчанию пусто).
5. **Пароль** — скрытый ввод с иконкой показать/скрыть (обязательное, по умолчанию пусто).
6. **NO_PROXY** — многострочное поле для доменов, IPv4 и IPv4 CIDR через запятую или с новой строки (необязательное, по умолчанию `localhost, 127.0.0.1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16`).
7. Кнопка **«Сохранить»** — при ошибке валидации показывает одну короткую строку ошибки прямо над кнопкой; при успехе шифрует и сохраняет настройки, автоматически возвращает на Экран 1 и, если VPN активен, сразу переподключает туннель с проверкой статуса.

### 5. Шифрование и безопасность

* Хранить настройки в одном JSON (`org.json.JSONObject`) внутри `DataStore Preferences` (`squid_settings.preferences_pb`) в виде Base64 от `12-байтный IV + ciphertext`.
* Ключ AES-256-GCM с alias `squid_proxy_aes_key` создавать и хранить только в `AndroidKeyStore` (`BLOCK_MODE_GCM`, `ENCRYPTION_PADDING_NONE`, новый случайный IV на каждое сохранение).
* При `AEADBadTagException`, `GeneralSecurityException` или повреждённом JSON очищать запись в `DataStore` и возвращать настройки по умолчанию без падения приложения.
* Не использовать `EncryptedSharedPreferences`.
* Не писать пароль, `Proxy-Authorization` и содержимое запросов в `Logcat`.
* В `AndroidManifest.xml` задать `android:allowBackup="false"`, а в `res/xml/data_extraction_rules.xml` добавить `<exclude domain="file" path="datastore/squid_settings.preferences_pb" />`.

### 6. Требования к ответу LLM

1. Вывести дерево проекта и полный исходный код каждого файла без сокращений, `TODO` и заглушек.
2. Соблюсти минимальный объём кода и строгую согласованность пакетов, импортов и версий в `gradle/libs.versions.toml`.
3. Все подписи интерфейса — на русском языке.
4. В конце указать команду сборки `./gradlew assembleDebug` и короткое напоминание положить собранный `hev-socks5-tunnel.aar` в `app/libs/` перед запуском на устройстве.
