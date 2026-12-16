# Squid Proxy

Минимальный Android-клиент для маршрутизации HTTP/HTTPS-трафика через Squid-прокси.

## Сборка

Требуется JDK 17 и Android SDK с API 35.

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew assembleDebug
```

Для локальной сборки создайте `local.properties`:

```properties
sdk.dir=/opt/android-sdk
```

Перед запуском на устройстве положите собранный `hev-socks5-tunnel.aar` в `app/libs/`. APK успешно собирается без этого внешнего артефакта, но при запуске нативный туннель не будет доступен без AAR и его JNI-библиотек.