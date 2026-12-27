# JTNY

Новогодний плагин для JouTak SMP на Paper 26.3.

## MariaDB

В `config.yml` заполни `database.jdbcUrl`, `database.username` и `database.password`. Можно указать ту же базу, что использует Joupen. JTNY создаёт в ней свои таблицы `jtny_state` и `jtny_gifts`.

## Ценность подарков

На сервере положи `values.yml` в `plugins/JTNY/`. Плагин читает его при запуске. Для локальных тестов включи `use-example-values` в `config.yml`, чтобы загрузить заглушку из JAR.

В `values.yml` у каждого семейства свой потолок очков (`cap`) и количество единиц для половины потолка (`half`). Значения в `items` задают число единиц на один предмет. `common-cap` ограничивает суммарные очки дарителя за массовые предметы и всё, чего пока нет в каталоге.

## Сборка

В IntelliJ IDEA выбери JDK 25 для Gradle. Конфигурация `JTNY [release]` собирает `build/libs/JTNY.jar`. Конфигурация `JTNY [snapshot]` кладёт JAR в папку `plugins` тестового сервера, указанного в переменной `SERVER_PATH`.

Из консоли — `./gradlew build` или `gradlew.bat build` на Windows.
