# JTNY

Новогодний плагин для JouTak SMP на Paper 26.3.

## MariaDB

В `config.yml` заполни `database.jdbcUrl`, `database.username` и `database.password`. Можно указать ту же базу, что использует Joupen. JTNY создаёт в ней свои таблицы `jtny_state` и `jtny_gifts`.

## Ценность подарков

Перед запуском положи `values.yml` в `plugins/JTNY/`. Для тестового сервера можно взять `config/values.yml`. Локальный `values.yml` в корне репозитория игнорируется Git.

В `values.yml` у семейства есть потолок очков (`cap`) и количество единиц для половины потолка (`half`). В `items` задаются единицы за предмет, в `trims` — дополнительные единицы за узор на броне, а в `potions` — единицы за стрелу с указанным эффектом. Флакон того же эффекта стоит восемь таких единиц.

Семейства с `common: true` расходуют общий `common-cap` дарителя. У семейств с `bulk: true` очки до `bulk.full-points` засчитываются полностью, а прирост сверх порога делится на `bulk.divisor`. Порог общий для этих семейств за весь ивент.

В `enchantments` задаются уровень и множитель для зачарованного предмета. У книг можно указать `book-family` и `book-units` за уровень соответствующих чар.

## Сборка

В IntelliJ IDEA выбери JDK 25 для Gradle. Конфигурация `JTNY [release]` собирает `build/libs/JTNY.jar`. Конфигурация `JTNY [snapshot]` кладёт JAR в папку `plugins` тестового сервера, указанного в переменной `SERVER_PATH`.

Из консоли — `./gradlew build` или `gradlew.bat build` на Windows.
