package ai.walnut.app.phone.core

import org.json.JSONArray
import org.json.JSONObject

data class ChoiceOption(val label: String, val clone: Boolean?)

data class LaunchChoice(val packageName: String, val options: List<ChoiceOption>) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("package", packageName)
        put("options", JSONArray().apply {
            for (o in options) {
                put(JSONObject().apply {
                    put("label", o.label)
                    o.clone?.let { put("clone", it) }
                })
            }
        })
    }
}

object LaunchChooser {
    fun options(appLabel: String, elements: List<UiElement>, profiles: List<String>): List<ChoiceOption>? {
        val picked = optionIndices(appLabel, elements)?.map { elements[it] } ?: return null
        val label = key(appLabel)
        val others = profiles.map(::key).filter { it.isNotEmpty() }
        val counts = picked.groupingBy { key(it.name) }.eachCount()
        return picked.map { e ->
            val name = key(e.name)
            val clone = when {
                others.any { name.contains(it) } -> true
                counts.getValue(name) > 1 -> null
                name == label -> false
                else -> null
            }
            ChoiceOption(e.name.replace('\n', ' ').trim(), clone)
        }
    }

    fun optionIndices(appLabel: String, elements: List<UiElement>): List<Int>? {
        val label = key(appLabel)
        if (label.isEmpty()) return null
        return elements.indices.filter { elements[it].let { e -> e.clickable && e.name.isNotBlank() && key(e.name).contains(label) } }.ifEmpty { null }
    }

    private fun key(s: String) = s.filterNot(Char::isWhitespace).lowercase()
}

data class UserProfile(val id: Int, val name: String, val running: Boolean)

object AppProfiles {
    private val USER = Regex("""UserInfo\{(\d+):(.*):[0-9a-fA-F]+\}(\s+running)?""")
    private val PACKAGE = Regex("""^package:([A-Za-z0-9_.]+)\s*$""")

    fun parseUsers(output: String): List<UserProfile> = output.lineSequence().mapNotNull { line ->
        val m = USER.find(line) ?: return@mapNotNull null
        UserProfile(m.groupValues[1].toInt(), m.groupValues[2].trim(), m.groupValues[3].isNotEmpty())
    }.toList()

    fun parsePackages(output: String): Set<String> =
        output.lineSequence().mapNotNull { PACKAGE.find(it.trim())?.groupValues?.get(1) }.toSet()

    fun alsoIn(others: Map<UserProfile, Set<String>>): Map<String, List<String>> {
        val out = linkedMapOf<String, MutableList<String>>()
        for ((user, packages) in others) for (p in packages) out.getOrPut(p) { mutableListOf() } += user.name.ifEmpty { "user ${user.id}" }
        return out
    }
}
