# android-ai-kit

ИИ-ассистент внутри вашего Android-приложения, без своего сервера. Отвечает облачный провайдер с ключом пользователя или модель прямо на телефоне.

[![Release](https://img.shields.io/github/v/release/iampopovich/android-ai-kit)](https://github.com/iampopovich/android-ai-kit/releases)
[![JitPack](https://jitpack.io/v/iampopovich/android-ai-kit.svg)](https://jitpack.io/#iampopovich/android-ai-kit)
[![CI](https://github.com/iampopovich/android-ai-kit/actions/workflows/ci.yml/badge.svg)](https://github.com/iampopovich/android-ai-kit/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

<p align="center">
  <img src="docs/screenshots/chat.webp" width="200" alt="Чат с ответом в Markdown">
  <img src="docs/screenshots/approval.webp" width="200" alt="Подтверждение действия в приложении">
  <img src="docs/screenshots/memory.webp" width="200" alt="Память ассистента">
  <img src="docs/screenshots/connection.webp" width="200" alt="Выбор провайдера">
</p>
<p align="center"><sub>Приложение <a href="sample">sample</a>: список книг с ассистентом. Ответы даёт сервер-заглушка.</sub></p>

Вызвать LLM из Kotlin умеют многие библиотеки. Дольше делается всё вокруг вызова: выбор провайдера, понятные ошибки ключа, шифрование, согласие на отправку данных, стриминг, история, память. `aikit` закрывает эту часть готовыми экранами на Material 3. Приложение описывает только своё: кто такой ассистент, какие данные ему видны и что он может сделать.

На нём работают [ECULense](https://github.com/iampopovich/ECULense) (диагностика автомобиля) и [Myoframe](https://github.com/iampopovich/myoframe) (тренировки). До версии 1.0 API может меняться, все изменения есть в [CHANGELOG](CHANGELOG.md).

## Быстрый старт

Нужны minSdk 26 и Compose Material 3. Модуль собран с compileSdk 37 и Kotlin 2.4.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroup("com.github.iampopovich") } }
    }
}

// app/build.gradle.kts
implementation("com.github.iampopovich:android-ai-kit:0.1.0")
```

```kotlin
@Serializable
class NewBook(@AiDescription("Title and author") val title: String, val pages: Int)

val pack = DomainPack(
    instructions = "You help the user choose what to read.",
    experts = listOf(
        Expert("critic", "Critic", focus = "quality and style", instructions = "You judge books by their text."),
        Expert("librarian", "Librarian", focus = "what to read next", instructions = "You start from what the user has read."),
    ),
    knowledge = listOf(Knowledge("lengths", "Reading times", "how long a book takes") { assetText("lengths.md") }),
    skills = listOf(Skill("reading-plan", "When the user wants a plan.", "1. Ask how many evenings a week…")),
    tools = listOf(aiTool<NewBook>("add_book", "Adds a book to the list.", needsApproval = true) { books.add(it); "Added." }),
)

val kit = AiKit.create(context, AiKitConfig(languageTag = { Locale.getDefault().toLanguageTag() }))
val agent = kit.agent(pack, appScope, sources = listOf(contextSource("books", "Reading list") { books.asText() }))
val chat = AiChatController(agent.gateway, kit.chatPrefs, appScope, onAnswer = agent::onAnswer)

// Compose
AiChatScreen(chat, onOpenSettings = { /* AiSettingsScreen(kit, onBack) */ }, toolLabel = agentToolLabels(agent))
```

`kit`, `agent` и `chat` создаются один раз на процесс; с Hilt или Koin это три синглтона. Остальные экраны: `AiMemoryScreen`, `AiSkillsScreen`, `AiArtifactsScreen`, `AiConversationsScreen`. Рабочий пример целиком: [`SampleApp.kt`](sample/src/main/kotlin/io/github/iampopovich/aikit/sample/SampleApp.kt).

## Что внутри

| | |
|---|---|
| **Провайдеры** | OpenRouter, OpenAI, Anthropic, Gemini, DeepSeek, Mistral, Ollama, любой OpenAI-совместимый сервер. Список моделей живой. Неверный ключ, блокировка региона, нехватка денег и отсутствие сети показываются как разные ошибки |
| **Модели на телефоне** | Каталог Google AI Edge Gallery, поиск на Hugging Face, свой файл `.litertlm`. Оценка до скачивания, докачка, тест скорости на CPU, GPU и NPU |
| **Чат** | Стриминг Markdown, остановка, повтор, список диалогов с поиском |
| **Инструменты** | Модель вызывает функции приложения. Опасные пользователь подтверждает каждый раз |
| **Эксперты** | Роли со своими инструкциями, инструментами и заметками. На сложный вопрос ассистент спрашивает нескольких и сводит ответ |
| **Знания и навыки** | Справочные тексты с поиском и инструкции «как делать задачу», которые модель открывает по необходимости |
| **Память** | Модель сама ведёт заметки и записывает удачные способы как навыки. Пользователь всё видит, правит и откатывает |
| **Артефакты** | Планы и отчёты с версиями, отдельно от чата |
| **Ответ объектом** | `gateway.structured<Plan>(system, question)` вместо текста |

Запрос собирается под контекст выбранной модели, лишнее отбрасывается по приоритету. Маленькая модель на телефоне не вызывает функции, поэтому получает данные прямо в запросе. Раз в 10 ответов ассистент в фоне разбирает диалог ради памяти: это ещё один платный запрос, отключается в `LearningOptions`.

Пока нет картинок и файлов в сообщениях, голоса и моделей GGUF.

## Приватность

- Данные лежат в приватных файлах приложения и уходят только провайдеру, которому пользователь дал согласие. Смена адреса своего сервера отзывает согласие.
- API-ключ зашифрован ключом Android Keystore, прочитать его обратно через API нельзя. Диалоги, память и профиль шифрует `AiStorage(encryptFiles = true)`.
- `exportUserData()`, `importUserData()`, `deleteUserData()`: перенос и «забудь меня». Ключ в экспорт не попадает.

## Что проверить в своём приложении

- **Разрешение `INTERNET`** объявляет приложение, библиотека этого не делает.
- **Размер APK.** Движок локальных моделей добавляет около 25 МБ и работает только на arm64. Копии для эмулятора можно убрать: `packaging { jniLibs.excludes += setOf("lib/x86_64/libLiteRt.so", "lib/x86_64/libLiteRtClGlAccelerator.so", "lib/x86_64/liblitertlm_jni.so") }`.
- **`Application.onCreate`** вызывается и в процессе `:aikit_bench` (тест скорости): тяжёлую инициализацию там лучше пропустить.
- **Объём данных.** У модели на телефоне контекст около 4 000 токенов, точный размер вернёт `kit.engine.limits()`.
- **Бэкап.** Исключите `datastore/llm_settings.preferences_pb`: ключ шифрования остаётся на старом телефоне.
- **Серверы в домашней сети по http** требуют `usesCleartextTraffic`. Адреса в интернете без https модуль отклоняет.
- **Прямые запросы** `stream()` и `structured()` согласие не спрашивают, это делает только чат.

## Что можно заменить

| Что | Чем |
|---|---|
| Цвета, шрифты, формы | `MaterialTheme` приложения |
| Любой текст | строка с тем же именем `aikit_…` в приложении |
| Части чата: шапка, сообщения, поле ввода, пустой экран, кнопки под ответом | `AiChatSlots` |
| Список провайдеров, рекомендуемые модели | `AiKitConfig.providers`, `LlmProviderKind.openAiCompatible`, `customized` |
| Температура, лимит ответа, поля запроса | `GenerationOptions` |
| Выбор экспертов | `route` в `kit.agent` |
| Сборка промпта целиком | свой `TurnPlanner` |
| Кто отвечает: свой бэкенд или другой движок | свой `LlmEngine` |
| Хранилища и шифрование | `AiStores` |
| Несколько аккаунтов | `AiStorage().forUser(id)` |

---

## Для разработчиков

```bash
./gradlew :aikit:testDebugUnitTest :aikit:lintDebug   # тесты и lint
./gradlew :sample:installDebug                        # пример на телефон
python3 tools/mock_openai_server.py                   # сервер-заглушка: без ключа и расходов
adb reverse tcp:8089 tcp:8089
```

Сборка идёт на Java 25, её Gradle скачает сам. Чтобы править модуль вместе с приложением, подключите копию репозитория вместо версии с JitPack:

```kotlin
// settings.gradle.kts приложения
includeBuild("../android-ai-kit") {
    dependencySubstitution { substitute(module("com.github.iampopovich:android-ai-kit")).using(project(":aikit")) }
}
```

Выпуск: `VERSION` в `gradle.properties`, раздел в `CHANGELOG.md`, тег с тем же номером. Дальше CI прогоняет тесты, ждёт сборку JitPack и создаёт релиз с AAR.

Правила, на которых держится модуль:

1. **Ни слова о предметной области.** За этим следит `DomainFreeTest`.
2. **Koog виден только в `KoogEngine.kt` и `ConnectionChecker.kt`, LiteRT-LM только в трёх файлах пакета `local`.** JetBrains больше не развивает Koog, поэтому цикл инструментов, контекст и история написаны поверх своего `LlmEngine`.
3. **Имена на диске не меняются.** Имена файлов, ключи настроек, `LlmProviderKind.name` и id источников уже лежат у пользователей.
4. **Данные закрыты по умолчанию.** Инструмент считается читающим личные данные, пока не сказано обратное. Текст чужого исключения модели не отправляется.
5. **Тексты для модели английские**, язык ответа задаёт первая строка промпта. Тексты интерфейса лежат в `values` и `values-ru`.

| Пакет | Что внутри |
|---|---|
| `local` | модели на телефоне: каталог, загрузка, оценка, тест скорости, запуск |
| `core` | `AiKit`, провайдеры, движок, шлюз, инструменты, история, экспорт |
| `agent` | пакет области, эксперты, знания, навыки, артефакты, обучение |
| `context` | профиль, источники, сборка контекста |
| `memory` | память с версиями, обновление после ответа, бюджет запроса |
| `ui` | экраны и `AiChatController` |

## Лицензия

[Apache-2.0](LICENSE)
