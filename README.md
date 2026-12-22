# android-ai-kit

Модуль `aikit`: ИИ-ассистент для любого Android-приложения, с ключом самого пользователя и без своего сервера.

Вызвать LLM из Kotlin можно многими библиотеками. Дольше делается всё вокруг вызова: выбор провайдера, проверка ключа с понятной ошибкой, живой список моделей, шифрование, согласие на отправку данных, стриминг, история, память. `aikit` закрывает эту часть, а приложение добавляет только своё: кто такой ассистент, какие данные ему показать и что он может сделать.

> Версия 0.1.0. Покрыто тестами на JVM. Пример проверен на телефоне в release-сборке с сервером-заглушкой. API может меняться до 1.0.

## Что умеет

**Ассистент своей области**
- Приложение приносит `DomainPack`: инструкции, экспертов, знания, навыки и функции. Сам модуль ни про какую область не знает.
- Эксперты: роль со своим взглядом, границами, инструментами, знаниями и заметками. На простой вопрос отвечает сам ассистент, на сложный он спрашивает нескольких сразу и сводит ответ.
- Знания: справочные тексты, в которых модель ищет нужное.
- Навыки: как делать задачу. Модель видит список и открывает нужный.
- Артефакты: планы и отчёты с версиями, открываются отдельно от чата.

**Обучение по ходу дела**, по образцу Hermes Agent
- Память ограничена по размеру. Модель правит её сама: добавляет, исправляет, удаляет.
- Удачный способ сделать задачу она записывает как навык и потом улучшает.
- Раз в 10 ответов в фоне просматривает диалог и сохраняет полезное. Это ещё один платный запрос.
- Ищет по прошлым диалогам.
- `DomainPack.remember` подсказывает, что в этой области стоит запоминать, а что нельзя.
- Всё выученное видно пользователю, есть откат по версиям. `LearningOptions` включает подтверждение каждой записи или отключает фоновый разбор.

**Подключение**
- Мастер «провайдер → ключ → проверка → модель из живого списка». OpenRouter, OpenAI, Anthropic, Gemini, DeepSeek, Mistral, Ollama и любой OpenAI-совместимый сервер.
- Свои провайдеры приложения: адрес, заголовки, рекомендуемые модели.
- Ошибки различаются: неверный ключ, блокировка региона, нет денег, нет сети, не тот адрес.

**Чат**
- Стриминг Markdown, остановка, повтор, копирование, один диалог или список с поиском.
- Инструменты: модель вызывает функции приложения. Для опасных действий пользователь подтверждает каждый вызов.
- Ответ объектом Kotlin вместо текста: `gateway.structured<Plan>(system, question)`.

**Контекст пользователя**
- Профиль: поля задаёт приложение, заполняет только пользователь.
- Память: заметки пишет модель, пользователь их видит, правит, удаляет и откатывает по версиям.
- Источники: живые данные приложения, каждый можно отключить отдельно.
- Всё собирается в запрос под заданный размер. Лишнее отбрасывается по приоритету.

## Приватность

- Данные лежат в приватных файлах приложения и уходят только провайдеру, которому пользователь дал согласие. Смена адреса своего сервера отзывает согласие.
- API-ключ зашифрован ключом Android Keystore. Публичного способа прочитать его обратно нет.
- Диалоги, память и профиль тоже можно шифровать: `AiStorage(encryptFiles = true)`.
- `exportUserData()`, `importUserData()`, `deleteUserData()`: перенос и «забудь меня». Ключ в экспорт не попадает.

## Подключение

Нужны minSdk 26 и Compose Material 3. Рядом с приложением лежит копия этого репозитория:

```kotlin
// settings.gradle.kts
includeBuild("../android-ai-kit")

// app/build.gradle.kts
implementation("io.github.iampopovich:aikit")
```

Версии AGP и Kotlin в обоих проектах должны совпадать.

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

Другие экраны: `AiMemoryScreen`, `AiSkillsScreen`, `AiArtifactsScreen`, `AiConversationsScreen`. Без пакета области можно обойтись `kit.gateway(kit.contextPlanner(...))`.

`kit`, `agent` и `chat` создаются один раз на процесс. С Hilt или Koin это три синглтона. Полный пример: [`sample`](sample/src/main/kotlin/io/github/iampopovich/aikit/sample/SampleApp.kt).

Что остаётся на приложении:
- разрешение `INTERNET`: библиотека его не объявляет, чтобы офлайн-сборка осталась офлайн;
- `usesCleartextTraffic`, если нужны серверы в домашней сети по http. Адреса в интернете без https модуль отклонит сам;
- исключить из бэкапа `datastore/llm_settings.preferences_pb`: ключ шифрования остаётся на старом телефоне;
- согласие перед `stream()` и `structured()`: чат спрашивает сам, прямые запросы нет.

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
| Модель на устройстве или свой бэкенд | свой `LlmEngine` |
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

Правила, на которых держится модуль:

1. **Ни слова о предметной области.** За этим следит `DomainFreeTest`.
2. **Koog виден только в `KoogEngine.kt` и `ConnectionChecker.kt`.** JetBrains больше не развивает Koog, поэтому цикл инструментов, контекст и история написаны поверх своего `LlmEngine`.
3. **Имена на диске не меняются.** Имена файлов, ключи настроек, `LlmProviderKind.name` и id источников уже лежат у пользователей.
4. **Данные закрыты по умолчанию.** Инструмент считается читающим личные данные, пока не сказано обратное. Текст чужого исключения модели не отправляется.
5. **Тексты для модели английские**, язык ответа задаёт первая строка промпта. Тексты интерфейса лежат в `values` и `values-ru`.

| Пакет | Что внутри |
|---|---|
| `core` | `AiKit`, провайдеры, движок, шлюз, инструменты, история, экспорт |
| `agent` | пакет области, эксперты, знания, навыки, артефакты, обучение |
| `context` | профиль, источники, сборка контекста |
| `memory` | память с версиями, обновление после ответа, бюджет запроса |
| `ui` | экраны и `AiChatController` |

Пока нет: картинок и файлов в сообщениях, голоса, готового движка для модели на устройстве.

## Лицензия

[Apache-2.0](LICENSE)
