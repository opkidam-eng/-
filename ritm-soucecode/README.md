# Ритм

Нативный Android трекер привычек на Kotlin. Вход выполняется через Google, привычки, отметки и настройки хранятся в Firebase Cloud Firestore. Для работы нужен интернет. Постоянный кеш привычек на устройстве отключён.

## Сборка

Открой проект в Android Studio с JDK 17 и Android SDK 36 или выполни `gradlew.bat assembleDebug` на Windows. Конфигурация `app/google-services.json` подключает проект к Firebase `ritm-2791b`. Для другого Firebase-проекта замени этот файл своей конфигурацией.

Для подписанной release-сборки поддерживаются параметр Gradle `ritmSigningFile` и переменные окружения `RITM_SIGNING_PASSWORD` и `RITM_SIGNING_ALIAS`. Без них release собирается без подписи. Ключ подписи в архив не включён.

Минимальная версия Android 8.0. Системные уведомления по расписанию пока не реализованы.
