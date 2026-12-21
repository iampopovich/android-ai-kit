package io.github.iampopovich.aikit.agent

import io.github.iampopovich.aikit.memory.MemoryStore
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Skills the assistant wrote or improved on this device, with versions. The skills of the pack are not here. */
public class SkillLibrary internal constructor(internal val store: MemoryStore) {
    public val learned: Flow<List<Skill>> = store.documents().map { it.skills() }

    public suspend fun learned(): List<Skill> = store.all().skills()

    public suspend fun save(skill: Skill) {
        store.save(skill.description + "\n" + skill.content, MemoryVersion.Source.UPDATE, skill.name)
    }

    /** A skill of the pack returns to its original. */
    public suspend fun delete(name: String): Unit = store.clear(name)

    private fun Map<String, List<MemoryVersion>>.skills() = mapNotNull { (name, versions) ->
        versions.firstOrNull()?.text?.let { runCatching { Skill(name, it.substringBefore('\n'), it.substringAfter('\n', "")) }.getOrNull() }
    }.sortedBy { it.name }
}

/** Results the assistant saved for the user, with versions. */
public class ArtifactLibrary internal constructor(internal val store: MemoryStore) {
    /** The last changed first. */
    public val artifacts: Flow<List<Artifact>> = store.documents().map { it.artifacts() }

    public suspend fun artifacts(): List<Artifact> = store.all().artifacts()

    public suspend fun save(id: String, title: String, content: String) {
        store.save(title.trim().replace('\n', ' ') + "\n" + content, MemoryVersion.Source.UPDATE, id)
    }

    public suspend fun delete(id: String): Unit = store.clear(id)

    private fun Map<String, List<MemoryVersion>>.artifacts() = mapNotNull { (id, versions) ->
        versions.firstOrNull()?.let { Artifact(id, it.text.substringBefore('\n'), it.text.substringAfter('\n', ""), it.at) }
    }.sortedByDescending { it.updatedAt }
}
