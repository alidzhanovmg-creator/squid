# Shmel Proxy

Минимальный Android-клиент для маршрутизации HTTP/HTTPS-трафика через Squid-прокси.

[История изменений](./CHANGELOG.md)

Последняя собранная версия: `1.0.219672040`

При успешной Gradle-сборке номер версии приложения меняется и эта строка автоматически обновляется.

В настройках можно экспортировать и импортировать конфигурацию JSON. Пароль Squid в файл не включается; после импорта его нужно ввести заново.

Под `NO_PROXY` есть неактивная опция загрузки исключений с сервера; адрес сервера будет добавлен позже.

## Сборка

Требуется JDK 17 и Android SDK с API 36 (Android 16).

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew assembleDebug
```

Готовый APK находится в `app/build/outputs/apk/debug/Shmel Proxy.apk`.

При удалении приложения из списка недавних VPN-служба останавливается вместе с TUN-интерфейсом.

Для локальной сборки создайте `local.properties`:

```properties
sdk.dir=/opt/android-sdk
```

`app/libs/hev-socks5-tunnel.aar` включён в проект. Это локальная сборка `heiher/hev-socks5-tunnel` (upstream commit `74a76b9eca60f34b72f333f8664d353a0c9adf20`) с JNI-классом upstream, ABI `arm64-v8a` и `x86_64`; native-библиотеки собраны NDK 28.2 с 16-КБ выравниванием страниц. Лицензии библиотеки и её подмодулей вложены в AAR в `assets/third_party_licenses/`.

Для старта native-моста используется фактический upstream JNI API, который возвращает `boolean`. Полноценное соединение с Squid всё равно требует корректных серверных настроек и проверки на устройстве.