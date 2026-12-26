# Rain & Erosion

Мод для **Minecraft Forge 26.3 (`66.1.13`)**, объединяющий две механики:

1. **Орографическая влага и дождевая тень** (и сразу при генерации мира, и динамически при постройке преград ветру):
   - Основана на реальном направлении движения облаков в ванильном Minecraft (`net.minecraft.client.renderer.CloudRenderer`: `cloudX = cameraPosition.x + cloudOffset * 0.030000001F` при сдвиге меша `-xInCell`, скорость `0.6` бл/с) — облака идут **на Запад (`-X`)**, ветер дует **с Востока (`+X`)**.
   - **Ванильные биомы не изменяются** — меняются плотность и состав растительности внутри существующих биомов.
   - Над океаном/водой облака набирают влагу, на суше постепенно её теряют, на **восточных (наветренных) склонах гор** резко сбрасывают влагу (густые деревья/джунгли, кусты, лозы, крупные папоротники, моховой ковёр, бамбук, тростник), а за хребтами (**западная дождевая тень**) растительность и деревья исчезают (постройки защищены), уступая место редкой `short_dry_grass`, `tall_dry_grass`, `dead_bush` и редким кактусам на песке.
   - Поперечная диффузия пропускает влагу через **перевалы и щели** в горах/стенах.
   - **Динамическая адаптация со временем (`DynamicWindShadowManager`)**: при постройке высокой преграды из блоков местности/кладки (земля, снег/лёд, песок/гравий/глина, камень, кирпичи, сланец, терракота, бетон, обсидиан — от `8` блоков разницы; **деревья, брёвна, листва, доски, заборы и растения ветер не блокируют**) или прокопанном проходе в горе запускается волна с шагом **1 блок**. С наветренной (восточной) стороны постепенно появляются папоротники, трава, мох и саженцы; с подветренной (западной) — засыхают растения и опадает **только природная листва** (`PERSISTENT = false`). Постройки под сплошной крышей и декоративные листья игрока не трогаются.

2. **Постоянная водная эрозия**:
   - Текучая вода, водопады и кромки стоков (спокойный глубокий океан не размывается) постепенно углубляют русло и подмывают берега по стадиям:
     `grass_block` / `podzol` / `mycelium` / `moss_block` / `dirt_path` / `farmland` → `dirt` → `coarse_dirt` → `gravel` → навсегда размывается (без авто-восстановления).
   - Песок, красный песок, снег, ил, глина и хрупкая растительность смываются; дерево (доски, брёвна, заборы, лестницы, плиты, люки, двери) медленно разрушается при включённой опции `erodeWood = true`.
   - **Плотные материалы полностью защищены**: камень, булыжник, глубинный сланец, кирпичи, сланцевые кирпичи, терракота, бетон, стекло, обсидиан, песчаник, руды/металлы, блоки с тегом `minecraft:mineable/pickaxe` и любые блоки с `BlockEntity`.
   - **Укрепление корнями и хрупкость сухой почвы**: корни мангров / `muddy_mangrove_roots` замедляют эрозию в `4×`, `rooted_dirt` / брёвна / бамбук / тростник — в `3×`, густая трава / папоротники / кусты / мох — в `2×`; а голая сухая почва в дождевой тени размывается в `2×` быстрее.
   - **Седиментация (наносы)**: размытые песок, красный песок, гравий, ил и глина переносятся вниз по течению и оседают на мелководье / в медленной воде, намывая косы и отмели.
   - **Оползни на склонах**: подмытый или промокший от ливня крутой мягкий грунт сползает вниз (плотные подпорные стены из камня/кирпичей и корни останавливают обвал).
   - **Жизненный цикл грязи (`dirt ↔ mud ↔ packed_mud`)**: у воды и под ливнем на влажных склонах `dirt` постепенно размокает в `mud`, а в сухой дождевой тени `mud` высыхает в `packed_mud`.
   - **Настоящая дождевая тень в погоде (Mixin)**: в сильной дождевой тени прекращаются капли дождя/снега, брызги, звук дождя, наполнение котлов, промокание пашни и накопление снега (причём учитываются и горы, и построенные игроком стены).
   - **Атмосферные частицы ветра (`WindAtmosphereClient`)**: в сухой тени пыль/песок сносит строго на Запад (`-X`), на влажных склонах и у водопадов тянет лёгкую дымку, а дым от костров отклоняется по ветру.
   - **Связь обеих систем**: во время дождя (`rainRunoffErosion = true`) открытые склоны с мягкой почвой медленно выветриваются **только во влажных/наветренных зонах**, а в сухой дождевой тени смыв от дождя не идёт.
   - Обе динамические системы учитывают **`/tick`**: `/tick freeze` полностью ставит их на паузу, `/tick rate` и `/tick sprint` масштабируют скорость.
   - Прогресс эрозии сохраняется между перезаходами через `SavedData` (`rain_erosion:erosion_state`).

---

## Требования

- **Minecraft:** `26.3`
- **Forge:** `66.1.13` (или новее из ветки `66.x`)
- **Java:** `25`

## Установка

1. Установите профиль **Minecraft Forge 26.3**.
2. Скачайте готовый файл `rain_erosion-forge-26.3-1.0.0.jar` из раздела **Releases** и поместите в папку `.minecraft/mods/`.
3. Рекомендуется проверять на новом мире (при этом уже существующие миры также поддерживаются динамической адаптацией и эрозией).

---

## Команды

| Команда | Права | Описание |
| --- | --- | --- |
| `/rainwind info` | все | Направление облаков, базовая (при генерации) и текущая живая влажность, зона, расстояние до океана на востоке и высота пика с наветра |
| `/rainwind profile` | все | ASCII-разрез рельефа и зон `Восток (+X) → Запад (-X)` через текущую `Z`-координату |
| `/rainwind surfaceSoil` | все | Показать текущее значение `rain_erosion:modify_surface_soil` |
| `/rainwind surfaceSoil <true\|false>` | одиночка: владелец **без читов**; сервер: **админы (op 3+)** | Переключить изменение почвы (подсушивание в сильной дождевой тени / мох и подзол на влажных склонах) |
| `/rainwind windwave status` | все | Статус динамической адаптации и число активных ветровых волн |
| `/rainwind windwave refresh` | одиночка: владелец без читов; сервер: админы (op 3+) | Принудительно пересчитать живой ветер вокруг текущей точки |
| `/rainwind windwave toggle <true\|false>` | одиночка: владелец без читов; сервер: админы (op 3+) | Вкл/выкл динамическую реакцию на преграды ветру |
| `/rainwind erosion stats` | все | Статистика водной эрозии (отслеживаемые и размытые блоки, скорость, радиус) |
| `/rainwind erosion toggle <true\|false>` | `LEVEL_GAMEMASTERS` (op 2+) | Вкл/выкл водную эрозию |
| `/rainwind erosion speed <0.1..10.0>` | `LEVEL_GAMEMASTERS` (op 2+) | Множитель скорости эрозии |
| `/rainwind erosion radius <16..128>` | `LEVEL_GAMEMASTERS` (op 2+) | Радиус проверки воды вокруг игрока |

---

## GameRule

- `rain_erosion:modify_surface_soil` (по умолчанию `false`): если включено, в сильной дождевой тени трава/подзол/мицелий подсушиваются в `coarse_dirt` / `sand`, а на самых влажных наветренных склонах появляются участки `moss_block` / `podzol` (как при генерации новых чанков, так и в динамических волнах за постройками).
- В одиночном мире без читов и для строгой проверки админов (`op 3+`) на серверах используйте `/rainwind surfaceSoil <true|false>`. Ванильная команда `/gamerule` и экран правил мира в меню паузы используют ванильное ограничение (`op 2+` / включённые читы); при создании нового мира правило доступно сразу в экране **Game Rules**.

---

## Конфигурация (`config/rain_erosion-common.toml`)

- Секция `[orographic_rain_shadow]`:
  - `enableOrographicVegetation` (`true`) — вкл/выкл генерацию растительности по влажности облаков;
  - `sampleStep` (`8`), `upwindFetchCells` (`64`), `oceanEvapRate` (`0.14`), `baseInlandRainLoss` (`0.008`), `orographicLossPerBlock` (`0.024`), `lateralDiffusion` (`0.22`), `continentalBaseMoisture` (`0.68`);
  - `aridThreshold` (`0.20`), `semiAridThreshold` (`0.38`), `humidThreshold` (`0.62`), `jungleThreshold` (`0.78`);
  - `enableDynamicWindBarriers` (`true`), `minPlayerBarrierHeight` (`8`), `dynamicWindRange` (`96`), `dynamicWindIntervalTicks` (`6`), `dynamicAdaptationChance` (`0.45`);
  - `enableTrueWeatherRainShadow` (`true`), `enableWindParticles` (`true`).
- Секция `[water_erosion]`:
  - `enableWaterErosion` (`true`), `erosionIntervalTicks` (`10`), `erosionChecksPerPlayer` (`140`), `erosionRadius` (`48`), `erosionSpeedMultiplier` (`1.0`);
  - `enableSedimentation` (`true`), `sedimentDepositChance` (`0.45`), `enableRootStabilization` (`true`), `enableLandslides` (`true`), `maxLandslidesPerBurst` (`6`), `enableMudLifecycle` (`true`);
  - `erodeWood` (`true`), `rainRunoffErosion` (`true`), `dropErodedBlocks` (`false`), `dropErodedPlants` (`true`), `showCracksAndParticles` (`true`), `minErosionY` (`-58`).

---

## Сборка из исходников

Требуется JDK 17+ для запуска Gradle Wrapper (toolchain **Java 25** подтянется автоматически через `foojay-resolver-convention`, либо установите JDK 25 заранее).

Windows:
```powershell
.\gradlew.bat build
```

Linux / macOS:
```bash
./gradlew build
```

Готовый JAR появится в `build/libs/rain_erosion-forge-26.3-1.0.0.jar`.

---

## Структура проекта

```text
src/main/java/com/carmreal/rainerosion/
├── RainErosionMod.java              # Точка входа, регистрация FeatureType, GameRule и событий
├── RainErosionConfig.java           # ForgeConfigSpec (orographic_rain_shadow, water_erosion)
├── MoistureField.java               # Региональная симуляция влажности облаков (Восток -> Запад)
├── OrographicVegetationFeature.java # Генерация растительности в чанках без изменения биомов
├── DynamicWindShadowManager.java    # Живая адаптация к стенам и проходам (/tick-совместимая)
├── WeatherShadowHelper.java         # Кэшированная проверка дождевой тени (сервер + клиент)
├── WindAtmosphereClient.java        # Частицы пыли, тумана и дыма костров на Запад (-X)
├── WaterErosionManager.java         # Эрозия, корни, наносы, оползни и грязь (/tick-совместимая)
├── ErosionSavedData.java            # Сохранение прогресса эрозии в SavedData (Codec)
├── RainErosionCommands.java         # Команды /rainwind
└── mixin/
    ├── LevelWeatherMixin.java            # Подавление precipitationAt / isRainingAt на сервере
    ├── ServerLevelPrecipitationMixin.java # Подавление котлов и снега в дождевой тени
    └── ClientLevelWeatherMixin.java      # Подавление визуального дождя, брызг и звука на клиенте

src/main/resources/
├── META-INF/mods.toml
├── pack.mcmeta
├── rain_erosion.mixins.json
├── assets/rain_erosion/lang/{en_us,ru_ru}.json
└── data/rain_erosion/
    ├── forge/biome_modifier/add_orographic_vegetation.json
    └── worldgen/{feature,placed_feature}/orographic_vegetation.json
```

## Лицензия

MIT License — подробности в файле [LICENSE](LICENSE).
