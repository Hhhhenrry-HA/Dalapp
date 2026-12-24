package com.henry.dalapp.speech

enum class FishVoiceType(internal val tag: String?) { ALL(null), FEMALE("female"), MALE("male") }
enum class FishLanguage(internal val code: String?) { CHINESE("zh"), ANY(null), JAPANESE("ja"), ENGLISH("en") }
enum class FishSort(internal val field: String) { POPULAR("task_count"), SCORE("score"), NEWEST("created_at") }

data class FishVoiceQuery(
    val keyword: String = "",
    val type: FishVoiceType = FishVoiceType.ALL,
    val language: FishLanguage = FishLanguage.CHINESE,
    val sort: FishSort = FishSort.POPULAR,
)

data class FishVoice(val id: String, val title: String, val description: String = "", val tags: List<String> = emptyList())
data class FishVoicePage(val voices: List<FishVoice>, val hasMore: Boolean)
