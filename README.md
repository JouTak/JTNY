# JTNY

Новогодний плагин для JouTak SMP на Paper 26.3.

## Сборка

В IntelliJ IDEA выбери JDK 25 для Gradle. Конфигурация `JTNY [release]` собирает `build/libs/JTNY.jar`. Конфигурация `JTNY [snapshot]` кладёт JAR в папку `plugins` тестового сервера, указанного в переменной `SERVER_PATH`.

Из консоли — `./gradlew build` или `gradlew.bat build` на Windows.
