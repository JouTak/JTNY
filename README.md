# JTNY

Тайный Санта для JouTak SMP на Paper 26.3.

## Как играть

Положи подарок в мешочек, переименуй его на наковальне и нажми на результат. В подсказке будут примерные очки за подарок, бонус активного дня и подсказка при насыщении.

Подарки вручаются онлайн-игрокам из очереди с паузами и кулдаунами. Даритель получает очки при вручении. По истечении срока подарок возвращается. ПКМ по ёлке показывает личное место, очки, активные дни и прогресс до следующей ступени (`rank-tiers`).

## Запуск на dev

1. Положи `JTNY.jar` в `plugins`, а `config/values.yml` из репозитория — в `plugins/JTNY/`.
2. Заполни `database.jdbcUrl`, `database.username` и `database.password` в `plugins/JTNY/config.yml`. За основу можно взять `src/main/resources/config.yml`. Плагин сам создаст таблицы в MariaDB.
3. Посмотри по очереди на противоположные углы ёлки и выполни `/jtny settree pos1` и `/jtny settree pos2`. Для одного блока есть `/jtny settree`. Если нужны только определённые блоки области, перечисли их в `tree-blocks`.
4. Запусти ивент командой `/jtny start`. Команда `/jtny stop` завершает ивент и ставит невручённые подарки на возврат. Команда `/jtny reload` на лету перечитывает `config.yml` и `values.yml` без остановки ивента (при ошибке старые настройки сохраняются). Для тонкой подстройки интервалов в `config.yml` вместо `*-hours` можно указать `pair-cooldown-minutes`, `delivery.min-recipient-cooldown-minutes` и `delivery.solo-recipient-cooldown-minutes`.

Для команд нужно право `joutak.newyear.admin`.

## Визуал

Отправка в `GiftAnvilListener`, вручение в `GiftDeliveryListener`, клик по ёлке в `GiftTreeListener`. Сейчас они показывают текстовые сообщения.

## Сборка

JDK 25 и `./gradlew build` (`gradlew.bat build` на Windows). Готовый JAR будет в `build/libs/JTNY.jar`. В IDEA `JTNY [snapshot]` может сразу положить его в `plugins` сервера из `SERVER_PATH`.
