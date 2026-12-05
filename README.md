# VPNProxy

Android VPN-клиент на едином ядре **Sing-box / libbox 1.14.7** с VLESS/Reality (TCP, WS, gRPC, HTTPUpgrade, XHTTP через sing-box-lx), Hysteria2, TUIC и автоматическим выбором сервера.

## Брендинг

Оригинальный знак **vladossvpn** — объёмная геометрическая V в холодном cyan/blue градиенте. Исходники SVG хранятся в `docs/branding/`:

- [Иконка приложения (SVG)](docs/branding/vladossvpn-icon.svg)
- [Горизонтальный знак без текста (SVG)](docs/branding/vladossvpn-mark-horizontal.svg)
- [Уведомление об авторских правах и запрете несанкционированного копирования](docs/branding/NOTICE.md)

**Авторские права на оригинальную графику бренда vladossvpn заявлены за владельцем проекта.** Копирование, публикация, распространение, изменение или использование этих графических материалов без предварительного письменного разрешения запрещены, за исключением случаев, когда применимое законодательство предусматривает обязательные исключения.

Это ограничение относится к графике бренда, а не отменяет лицензию исходного кода или лицензии сторонних компонентов. Код проекта заявлен под GPL-3.0-or-later; эта лицензия разрешает копирование и изменение охватываемого ею кода. См. [LICENSE](LICENSE) и [уведомления о сторонних компонентах](THIRD_PARTY_NOTICES.md).

## Возможности

- **Протоколы:** VLESS + Reality (включая Vision flow и поддерживаемые upstream транспорты), Hysteria2, TUIC, WireGuard (импорт `.conf`, включая WARP от wgcf)
- **XHTTP:** используется sing-box-lx 1.14.7-lx.48; транспорт XHTTP работает совместно с TLS/Reality
- **Deep links:** `vless://`, `vmess://`, `trojan://`, `ss://`, `hysteria2://`, `tuic://` открываются в приложении; подписка — через `vpnproxy://add?url=…`
- **Единый процесс:** libbox запускается внутри процесса приложения; отдельного процесса `:singbox` нет
- **TUN:** создаётся через `VpnService.Builder` из `PlatformInterface.openTun()`
- **Split Tunneling:** режимы INCLUDE_SELECTED и EXCLUDE_SELECTED с исключением самого VPN-приложения
- **UDP:** native UDP relay и маршрутизация через TUN
- **Умный автовыбор:** latency/speed probes, скоринг и автопереключение
- **Подписки:** base64, JSON, Clash YAML и URI `vless://`, `hysteria2://`, `hy2://`, `tuic://`; остаток трафика и срок из `subscription-userinfo`; свои HTTP-заголовки
- **Безопасность:** EncryptedSharedPreferences, Android Keystore и маскировка UUID/ключей

## Быстрый старт

```bash
git clone https://github.com/valdissor1990-ui/vladossVPN.git
cd vladossVPN
chmod +x scripts/download_libbox.sh
./scripts/download_libbox.sh
./gradlew assembleDirectRelease
```

Полный `libbox.aar` скачивается скриптом из релиза `Leadaxe/sing-box-lx` `v1.14.7-lx.48`; SHA-256 проверяется до сборки, Go bridge-классы не удаляются. APK: `app/build/outputs/apk/direct/release/`.

## Архитектура

- `core/singbox/SingBoxCore.kt` — жизненный цикл `CommandServer` в основном процессе.
- `core/singbox/SingBoxPlatform.kt` — `PlatformInterface`, создание/закрытие TUN, маршруты, DNS и защита сокетов.
- `core/singbox/SingboxConfigBuilder.kt` — outbounds VLESS/Reality, Hysteria2, TUIC и VPN/probe-конфигурации.
- `core/splittunnel/SplitTunnelManager.kt` — per-app policy в том же `VpnService.Builder`.
- `service/VpnProxyService.kt` — foreground VPN service и сетевой reconnect.
- `smartconnect/DeepProbeEngine.kt` — временный proxy-only Sing-box для измерений.

## Документация

- [Архитектура](docs/ARCHITECTURE.md)
- [Стратегия продукта](docs/PRODUCT_STRATEGY.md)
- [Модель угроз и логирование](docs/THREAT_MODEL.md)
- [Контрибьютинг](docs/CONTRIBUTING.md)
- [Выпуск релиза](docs/RELEASING.md)
- [Протоколы](docs/PROTOCOLS.md)
- [Диагностика](docs/TROUBLESHOOTING.md)
- [Обновление тулчейна и зависимостей (2026-11)](docs/DEPENDENCY_UPGRADE_2026-11.md)
- [Сторонние лицензии и уведомления](THIRD_PARTY_NOTICES.md)
- [Аудит open-source лицензий и критерии завершения](docs/OPEN_SOURCE_COMPLIANCE.md)

## Disclaimer

Приложение предназначено для обеспечения приватности и обхода сетевых ограничений. Пользователь несёт ответственность за соблюдение местного законодательства.

## Лицензия

Проект заявлен под GPL-3.0-or-later; полный текст находится в [LICENSE](LICENSE). Уведомления для включённого sing-box-lx/libbox находятся в [app/src/main/assets/licenses](app/src/main/assets/licenses).

Для формирования отчёта по Gradle-зависимостям запустите `./gradlew generateLicenseReport`. Отчёт автоматизированного сканирования не заменяет проверку лицензий, встроенных в локальный `libbox.aar`.
