package io.github.iampopovich.aikit.core

import java.util.Locale

/** The answer language in prompts. Prompts of the kit are English, whatever language the app speaks. */
public object PromptLanguage {
    /** English name of the language of a BCP-47 tag: "ru-RU" -> "Russian". */
    public fun name(languageTag: String): String =
        Locale.forLanguageTag(languageTag).getDisplayLanguage(Locale.ENGLISH).ifBlank { "English" }

    /** The first line of a system prompt. */
    public fun answerLine(languageTag: String): String = "Always answer in ${name(languageTag)}, regardless of the language of the question, the earlier messages and the data."
}
