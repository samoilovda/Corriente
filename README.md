# Corriente

## English

Corriente is a personal, fully offline finance tracker for Android (a Monefy
replacement): multi-currency accounting with **no currency conversion**
(each currency is its own closed loop — ADR-012), a home-screen widget,
one-time Monefy migration via JSON backup restore, and local backups. Single-user, no server component,
**no network code at all** — no networking library and no `INTERNET`
permission in the built app (ADR-013/I-24; the build checks the merged manifest; see
[`PRIVACY.md`](PRIVACY.md) for what that means for your data).

* **License:** [MIT](LICENSE).
* **Privacy:** [`PRIVACY.md`](PRIVACY.md) — the app sends nothing anywhere,
  because it has no way to.
* **Status:** `BUILD_PLAN.md` stages 1–5, all of `FIX_PLAN.md`, and
  `ROADMAP.md` stages R1–R6 are closed. All modules (`:core:money`,
  `:core:data`, `:core:data-jvm`, `:app`, `:widget`, `:desktop`) build and are tested.
* **Versioning:** `versionCode`/`versionName` live in
  `gradle/libs.versions.toml`; the rule and history are in the "Версии"
  section below and in [`CHANGELOG.md`](CHANGELOG.md).
* **Localization:** the UI ships in English (default, `values/`), Russian
  (`values-ru/`) and Spanish (`values-es/`); a device in any other language
  gets English. Number and date formatting stay locale-independent by
  design (I-25) — every language gets the same number formatting.
* **Dependencies:** Kotlin stdlib/coroutines, AndroidX (Compose, Room,
  Navigation, Lifecycle, WorkManager, DataStore, Biometric, Glance,
  ui-test), `kotlinx-serialization`, and `kotlin-csv-jvm` for CSV
  export — all open source (Apache-2.0/MIT-style licenses), none of
  it Play Services, Firebase, or any other proprietary or networking SDK.
  The full, current list is `gradle/libs.versions.toml`'s `[libraries]`
  table; `docs/BUILD_PLAN.md` §1.3 is the policy that keeps it that way (new
  dependencies need an explicit justification, networking libraries are
  banned outright).
* **Building:** see "Сборка" below (the commands are plain `./gradlew`
  invocations, readable regardless of language) for the standard build, and
  "Релизная сборка" for a signed, minified release APK — you'll need a
  keystore of your own; no signing key is or ever will be committed to this
  repository.
* **Deliberately out of scope for this pass:** screenshots (needs a running
  emulator) and F-Droid `fastlane` metadata (only worth adding once F-Droid
  is an actual target — not decided yet).

The rest of this README, and all of `docs/`, are in Russian — that's the
project's working language. The documents are thorough and structured
(headers, tables, code blocks) even if you don't read Russian, and the
architecture/ADR reasoning in `docs/ARCHITECTURE.md` is worth machine-
translating if you're evaluating the project seriously.

---

Личный офлайн-трекер финансов для Android (замена Monefy): мультивалютный учёт
без конвертации между валютами (каждая валюта — свой контур, ADR-012), виджет
на домашний экран, перенос истории из Monefy через восстановление JSON-бэкапа, локальные бэкапы. Один пользователь,
без серверной части и без сети вообще (ADR-013 — в приложении нет ни одной сетевой
библиотеки и разрешения `INTERNET`).

Статус: все этапы `BUILD_PLAN.md` (1–5) и `FIX_PLAN.md` закрыты, `ROADMAP.md` — R1–R6
(R6.5, профиль запуска, отложен: берётся только по факту измерения холодного старта,
не превентивно). Все модули (`:core:money`, `:core:data`, `:core:data-jvm`, `:app`, `:widget`, `:desktop`) собираются
и тестируются. Лицензия — [`LICENSE`](LICENSE) (MIT); политика приватности —
[`PRIVACY.md`](PRIVACY.md).

* [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — архитектурный документ: разбор открытых
  аналогов, ADR по модели денег и валют, схема данных, виджет, слои, риски и этапы работ.
* [`docs/BUILD_PLAN.md`](docs/BUILD_PLAN.md) — пошаговый план разработки: этапы, задачи,
  критерии приёмки, правила для исполнителя.
* [`docs/FIX_PLAN.md`](docs/FIX_PLAN.md) — план исправления дефектов, найденных сплошным
  разбором кода: задачи `Fx.y` с приоритетами P0–P3, критериями приёмки и ручными сценариями.
* [`docs/ROADMAP.md`](docs/ROADMAP.md) — дорожная карта развития: этапы `R1`–`R6`, правила
  добавления зависимостей, и явные списки того, что отложено и что отвергнуто.
* [`docs/INVARIANTS.md`](docs/INVARIANTS.md) — короткий чек-лист инвариантов для ревью кода.
* [`docs/MONEFY_IMPORT.md`](docs/MONEFY_IMPORT.md) — историческая (импорт удалён 19.10.2026) спецификация формата экспорта Monefy,
  проверенная на реальном файле, и алгоритм импорта.
* [`testdata/`](testdata) — синтетический экспорт Monefy (парсер удалён вместе с импортом; образец строк для теста остатков)
  (личных данных не содержит).

## Сборка

Требуется JDK 17+, Android SDK (platform 37, build-tools 36), доступ к Google Maven.
Путь к SDK — в `local.properties` (`sdk.dir=...`, файл не коммитится) или переменной
`ANDROID_HOME`.

```
./gradlew check assembleDebug     # юнит-тесты всех модулей, lint, verifyInvariantGuards, debug APK
```

`verifyInvariantGuards` (корневой `build.gradle.kts` поверх `InvariantGuards` из `buildSrc`) —
файловый скан **всего репозитория** на запрещённые конструкции (деньги через `Double`/`Float`,
locale-зависимый разбор, `fallbackToDestructiveMigration`, `uses-permission` в манифестах,
арифметика сумм в обход `Money` — ссылка на `Long::plus/minus/times` рядом с минорными единицами, I-3).
Сделан скан-задачей, а не Detekt-правилом, специально: читает `.kt` и `AndroidManifest.xml`
с диска, поэтому не зависит от того, конфигурируется ли модуль; плагин Detekt к тому же
отстаёт от версии Kotlin. Логика скана покрыта `InvariantGuardsTest` (buildSrc гоняет его
на каждой сборке). Подключён к `check`.

### Установка на телефон по Wi-Fi

Один раз: на телефоне «Настройки → Для разработчиков → Беспроводная отладка» → включить →
«Подключить устройство по коду сопряжения»; на компьютере (телефон и компьютер в одной сети):

```
scripts/deploy.sh pair <ip:порт_сопряжения> <код>
scripts/deploy.sh connect <ip:порт>      # адрес с главного экрана «Беспроводной отладки»
```

Дальше обновление — одной командой (сборка `daily`, установка поверх с сохранением данных, запуск). `daily` — как
release (R8, не debuggable, поэтому заметно плавнее debug), но подписана debug-ключом этого компьютера: ставится поверх
прежней debug-установки без потери данных. Для публикации она не годится — для этого `assembleRelease` со своим ключом.

```
scripts/deploy.sh
```

Порт подключения меняется при перезагрузке телефона или переключении отладки; сопряжение остаётся, а
сопряжённый телефон обычно находится сам — если нет, повторите `connect` с новым портом.

### Релизная сборка

`app/build.gradle.kts` объявляет `buildTypes.release` (R6.1, ROADMAP.md §8):
`isMinifyEnabled = true`, `isShrinkResources = true`, правила R8 в `app/proguard-rules.pro`
(kotlinx-serialization — явный keep для `BackupPayload` и других `@Serializable`-моделей;
Room с KSP правил не требует; `androidx.work.ListenableWorker` — явный keep, иначе
`AutoBackupWorker`/`RecurrenceWorker`/`WidgetMidnightWorker` не поднимутся рефлексией
WorkManager на реальном устройстве).

**Подпись.** Ключ и пароли в репозиторий не попадают никогда. Источник — `local.properties`
(гитигнорится) с ключами:

```properties
RELEASE_STORE_FILE=/absolute/path/to/release.keystore
RELEASE_STORE_PASSWORD=...
RELEASE_KEY_ALIAS=...
RELEASE_KEY_PASSWORD=...
```

Либо те же значения — переменными окружения `CORRIENTE_RELEASE_STORE_FILE`,
`CORRIENTE_RELEASE_STORE_PASSWORD`, `CORRIENTE_RELEASE_KEY_ALIAS`,
`CORRIENTE_RELEASE_KEY_PASSWORD` (`local.properties` в приоритете, если задано и там,
и там). Если не задано ни то, ни другое — `./gradlew assembleRelease` падает с понятной
ошибкой ещё до сборки; отката на debug-подпись нет намеренно (I-24 по духу — раз уж
ничего не уходит в сеть, то и подписанный чем попало APK ставить некому, кроме
вас самих, но путать «релизный» и «debug»-ключ всё равно не стоит). Обычные задачи
(`check`, `assembleDebug`, юнит-тесты) ключа не требуют — проверка привязана только к
задачам вида `*Release` в `:app`.

```
./gradlew assembleRelease         # подписанный, минифицированный APK (требует ключ выше)
```

**Размер APK.** Не измерен в этой сессии — песочница не имеет доступа к Google Maven,
поэтому `./gradlew assembleRelease` здесь не запускался ни разу (см. также раздел
«Известные ограничения» в конце этого файла). Ориентир для Compose-приложения такого
размера (без картинок/шрифтов, один экран на модуль) — обычно единицы МБ после R8 и
shrinkResources; при первой реальной сборке вне песочницы впишите фактическое число сюда.

**`material-icons-extended`.** Каждая иконка в этой библиотеке — отдельный top-level
`val` в своём файле (не Android-ресурс), поэтому `isShrinkResources` (он про `res/`) её не
трогает — тримминг делает R8 обычным удалением недостижимого кода (`isMinifyEnabled`) на
уровне обычных Kotlin-свойств. Это должно работать «из коробки» без дополнительных keep-
правил, но не проверено реальной сборкой; если после первого `assembleRelease` вне
песочницы иконки заметно раздувают APK — см. `-printusage`/APK Analyzer и, при необходимости,
замену на `-core` + горстку точечных иконок.

### Версии

`versionCode`/`versionName` живут в `gradle/libs.versions.toml` (ключи `appVersionCode`,
`appVersionName`), а не в `app/build.gradle.kts` — вся числовая конфигурация проекта в
одном месте (R6.2, ROADMAP.md §8). Правило:

* `versionCode` — целое, растёт **на 1 с каждым релизным APK** (в том числе внутренним),
  никогда не переиспользуется и не уменьшается;
* `versionName` — семантический `MAJOR.MINOR.PATCH`; `MAJOR` = 0, пока приложение не
  прошло открытую публикацию (`docs/ROADMAP.md`), `MINOR` — за этап (`R`-серию) с заметными
  для пользователя изменениями, `PATCH` — за точечные фиксы между этапами.

Первый релиз после закрытия `BUILD_PLAN.md`/`FIX_PLAN.md`/`R1`–`R6` выпущен как
`versionCode = 2`, `versionName = "0.2.0"` (было `1` / `"0.1"`, ни разу не менявшееся). Затем
`versionCode = 3`, `versionName = "0.3.0"` — пост-релизные правки, схема БД v6→v7 и аудит 2026-09-23 (A3.2:
в 0.2.0 успела попасть только схема v5, а бэкап более новой схемы отвергается как «новее»).
`versionCode = 4`, `versionName = "0.4.0"` — схема БД v8, синхронизация через Syncthing, иконки категорий, окно для компьютера.
Версия пакета десктопа живёт отдельно (`desktopVersion` в `libs.versions.toml`, `1.x.y`: на macOS `MAJOR` пакета не может быть 0).
История изменений по коммитам `Tx.y`/`Fx.y`/`Rx.y` — в [`CHANGELOG.md`](CHANGELOG.md).

### Зависимости

Полный список — `gradle/libs.versions.toml`, таблица `[libraries]`; правило добавления
новых — `docs/BUILD_PLAN.md` §1.3 (явное обоснование каждой строки, сетевые библиотеки
запрещены категорически, ADR-013). R6.4 (ROADMAP.md §8): по состоянию на этот коммит
в проекте нет ни одной проприетарной зависимости и ни одной от Play Services/Firebase —
только открытый код:

* Kotlin stdlib, Coroutines, `kotlinx-serialization` — JetBrains/Kotlin Foundation,
  Apache-2.0.
* AndroidX: Compose (BOM, Material3, activity/navigation/lifecycle-compose,
  ui-test), Room + KSP-компилятор, WorkManager, DataStore, Biometric, Glance
  (appwidget + material3) — Google, но это открытый Jetpack (Apache-2.0), а не
  закрытые Play Services/Firebase (тех нет вообще, `com.google.android.gms.*`
  и `com.google.firebase.*` в зависимостях не встречаются — проверяется чтением
  `build.gradle.kts` всех модулей и самого `libs.versions.toml`).
* `kotlin-csv-jvm` (`com.github.doyaaaaaken`) — экспорт CSV, MIT.

В исходных манифестах (`app/`, `widget/`) нет ни одного `<uses-permission>` (I-24; допускается
только `tools:node="remove"` для лишних разрешений из зависимостей), а итоговый манифест каждого варианта сборки
проверяет задача `verify<Variant>MergedManifest` (входит в `check`): `INTERNET` и любое разрешение вне allowlist
(`buildSrc/.../MergedManifestGuard.kt`, список — в `PRIVACY.md`) валят сборку. Само отсутствие `INTERNET`
физически не даёт приложению открыть сетевое соединение. Проверить готовый APK:
`aapt2 dump permissions app/build/outputs/apk/release/app-release.apk`.

### Бэкап и настройки устройства

Настройки, привязанные к устройству (`auto_backup.*` — папка и статус автобэкапа, `app_lock.*` — блокировка приложения,
`recurrence.last_error.*`), в файл бэкапа не экспортируются и при восстановлении не переносятся: восстановление
бэкапа с другого устройства не подменяет папку автобэкапа и не снимает замок. Файлы старых версий, где эти ключи
были, читаются — ключи просто пропускаются.

### Инструментальные тесты

`AppDatabaseMigrationTest` (`core/data/src/androidTest`) требует подключённого
эмулятора или устройства (API 26+):

```
./gradlew connectedCheck
```

Образец AVD: `system-images;android-36;google_apis;arm64-v8a` (или любой API 26+).
Плагин `androidx.room` сам кладёт экспортированные схемы в assets этих тестов.

### Совместимость версий

AGP 9 использует встроенный Kotlin (built-in Kotlin) — плагин `org.jetbrains.kotlin.android`
в Android-модулях не применяется, KGP приходит транзитивно с AGP. `:core:money` —
чистый Kotlin/JVM (`org.jetbrains.kotlin.jvm`), не зависит от Android SDK
(ARCHITECTURE.md §5.1). `:widget` появится на этапе 4 (BUILD_PLAN.md §6).

### Схема БД (`:core:data`)

Плагин `androidx.room` с `room { schemaDirectory(...) }` (ADR-008, I-20) пишет схему
в `core/data/schemas/` при каждой сборке — файлы коммитятся. Они дают
`MigrationTestHelper` эталон, с которым сверяется схема при каждой следующей миграции.

Текущая версия схемы — `AppDatabase.SCHEMA_VERSION` (сейчас **9**). Миграции — `AppDatabase.ALL_MIGRATIONS`
(`AppDatabaseAndroid.kt`), тесты — `AppDatabaseMigrationTest`; список по версиям — в `CHANGELOG.md`.

`fallbackToDestructiveMigration` запрещён навсегда (I-20). Перед применением миграции
`PreMigrationBackup` копирует файл БД в `databases/pre-migration/`.

### Бэкап

Экспорт/восстановление — полный JSON БД в файл, выбранный пользователем (SAF, без сети, I-24).
Автобэкап (`AutoBackupWorker`) пишет в выбранную папку раз в сутки и хранит последние
`retention` файлов (3/7/14/30 на выбор). Экран показывает дату и итог последнего запуска
(ключи `auto_backup.last_run_at` / `last_result` в `app_setting`); при потере доступа к папке
автобэкап выключается и показывает ошибку. Первый бэкап после включения запускается сразу
отдельным one-time воркером, а не начальной задержкой периодического (F1.3).

Восстановление (`BackupRepository.restore`) сначала прогоняет `BackupRepository.validate` —
чистую проверку целостности полезной нагрузки (валюты, ссылки счетов/категорий/батчей, знак
сумм, обе стороны у перевода, разбор дат). Непустой список проблем = отказ **до** удаления
текущих данных; экран показывает первые три причины. Перед фактическим замещением снимается
копия текущей БД в `databases/pre-migration/` (`PreMigrationBackup.copyDatabaseFile`,
`reason = "pre-restore"`) — тем же механизмом, что и перед миграцией схемы (F1.4).

Из экрана «Автобэкап» файлы выбранной папки можно перечислить и восстановиться из любого без
файлового менеджера («Восстановить», с тем же подтверждением, что и в «Настройках»), а также
проверить файл без риска для текущих данных («Проверить файл» — восстановление во временную
in-memory БД и сравнение контрольных сумм, реальные данные не трогаются, R1.3/R1.4). Если
бэкапа не было дольше 14 дней (или автобэкап выключен) при более чем 50 операциях в базе —
на «Настройках» и «Счетах» появляется плашка-напоминание (`shouldWarnAboutBackup`, R1.5).

### Как складывать бэкапы в облако

Приложение никогда не ходит в сеть само (I-24, ADR-013) — синхронизацию с любым облаком делают
чужими руками. Два способа, которые не требуют кода в приложении:

1. **Отправить бэкап** («Настройки» → «Отправить бэкап», R1.2) — одноразовая выгрузка через
   системный лист «Поделиться» (`ACTION_SEND` + `FileProvider`): выбираете Google Диск,
   Telegram, почту — что угодно, что умеет принимать файл. Сеть используется тем приложением,
   которому вы отдали файл, а не Corriente.
2. **Автобэкап в папку + сторонний синхронизатор** («Настройки» → «Автобэкап») — приложение
   пишет JSON-файлы в папку, выбранную через системный SAF-пикер
   (`ACTION_OPEN_DOCUMENT_TREE`); наверх в облако её поднимает отдельное приложение:
   Autosync/FolderSync, Syncthing, или любой другой синхронизатор, которому вы дали доступ
   к той же локальной папке.

**Про сам Google Диск как источник SAF-дерева — требуется проверка на устройстве.**
Исторически клиент Google Диска **не** отдавал себя как источник в `ACTION_OPEN_DOCUMENT_TREE`
(тот пикер отдаёт **дерево** с правом создания/удаления файлов, а не отдельный файл) — Диск
показывался только в пикерах на **выбор одного файла** (`ACTION_OPEN_DOCUMENT`/`ACTION_GET_CONTENT`,
т.е. в сценарии «Отправить бэкап», но не «Автобэкап»). Эта работа делалась в песочнице без
реального устройства с установленным клиентом Google Диска, поэтому явную проверку (появляется
ли Диск в пикере дерева на актуальной версии приложения; работает ли он там на запись и на
удаление, что нужно `SafBackupFolder.writeNewBackup`/`prune`) сделать не удалось — при
сомнениях считайте связку «Автобэкап → сам Google Диск» **неподтверждённой** и используйте
локальную папку + сторонний синхронизатор, либо ручную отправку через шеринг.

**Что точно работает:**
* Локальная папка (в том числе на SD-карте) как цель автобэкапа — `SafBackupFolder` умеет
  только создавать, перечислять и удалять файлы через `DocumentsContract`, никаких
  специфичных для Диска API не используется.
* Локальная папка + Autosync/FolderSync/Syncthing, настроенные на ту же папку, — обычная
  файловая синхронизация, к SAF-дереву приложения отношения не имеет.
* Ручная отправка отдельного файла бэкапа в Диск через системный шеринг (R1.2).

**Что не работает или не подтверждено:**
* Выбор самого Google Диска как папки для автобэкапа через `ACTION_OPEN_DOCUMENT_TREE` —
  исторически недоступно (см. выше); если на конкретном устройстве и версии клиента Диск
  всё же появился и работает on запись/удаление — обновите этот раздел, приложив версию
  клиента и модель/версию Android.
* Реальный Google Drive API — не будет реализован без отдельного ADR (нарушает I-24/ADR-013,
  см. `docs/ROADMAP.md` §8).

Если на экране «Автобэкап» пользователь выберет через пикер сам Google Диск и это не сработает
на запись — экран покажет поясняющий текст под выбором папки (см. `autobackup_drive_note`
в `strings.xml`).

### Синхронизация между устройствами

Corriente синхронизирует данные между своими Android-устройствами (телефон, планшет) **без сети в самом
приложении**: каждое устройство пишет журнал изменений в общую папку, а папку между устройствами переносит
[Syncthing](https://syncthing.net). Устройство пишет только свои файлы, поэтому конфликтов у Syncthing не бывает.
Устройство проекта — `docs/SYNC_DESIGN.md`.

Настройка (один раз):

1. Поставить Syncthing на каждое устройство: Android — **Syncthing-Fork** (F-Droid или APK с GitHub; работает и
   без Google-сервисов, т.е. на Huawei), macOS/Windows — официальная сборка.
2. На основном устройстве (телефон) создать папку, например `Corriente-sync` во внутренней памяти, и расшарить её в
   Syncthing на остальные устройства. На них Syncthing создаст такую же папку.
3. **Перед первым включением — экспорт JSON** («Настройки → Экспортировать данные»).
4. Основное устройство: «Настройки → Синхронизация» → выбрать папку → **«Начать синхронизацию с этого
   устройства»**. 
5. Остальные: дождаться, пока Syncthing перенесёт папку (в ней появятся `devices/` и `changes/`), затем
   «Настройки → Синхронизация» → выбрать ту же папку → **«Подключиться к синхронизации»**. Если на устройстве уже
   есть свои данные, приложение спросит: заменить их данными из папки (с копией базы перед этим) или объединить.

Дальше обмен идёт сам: через ~10 с после каждой записи, при открытии приложения и раз в 15 минут в фоне. Задержка
между устройствами — задержка Syncthing (секунды в одной сети). На всех устройствах должна стоять одна версия
приложения: если схема базы на одном новее, остальные покажут «обновите приложение» и подождут.

### Corriente для компьютера (macOS / Windows / Linux)

Окно на Compose Desktop (`:desktop`) поверх того же слоя данных, что на телефоне (`:core:data-jvm` компилирует
исходники `core/data`). Данные — в папке пользователя (macOS: `~/Library/Application Support/Corriente`), обмен с
телефоном — через ту же папку Syncthing («Синхронизация» → выбрать папку → «Подключиться к синхронизации»). Автобэкап,
замок и виджет — только на телефоне.

```
./gradlew :desktop:test           # UI-тесты окна (входят в ./gradlew check)
./gradlew :desktop:run            # запустить из исходников
./gradlew :desktop:packageDmg     # macOS: desktop/build/compose/binaries/main/dmg/Corriente-<версия>.dmg
./gradlew :desktop:packageMsi     # Windows (на Windows-машине)
./gradlew :desktop:packageDeb     # Linux (на Linux-машине)
```

Установщик собирается на той системе, для которой он (так устроен jpackage); Java встраивается в пакет.
Для проверки на чужих данных: `CORRIENTE_DATA_DIR=/путь ./gradlew :desktop:run`.

