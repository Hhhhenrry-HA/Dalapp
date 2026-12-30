package com.henry.dalapp.feature.settings


import com.henry.dalapp.speech.FishVoice
import com.henry.dalapp.speech.FishVoiceQuery
import com.henry.dalapp.speech.FishVoiceType

// Curated Fish catalog from LittleWhiteBox. The voice names and tags are searchable catalog data.
private val recommendations = mapOf(
    FishVoiceType.FEMALE to listOf(
        FishVoice("7f92f8afb8ec43bf81429cc1c9199cb1", "AD学姐", "御姐 · 女友感"),
        FishVoice("fbe02f8306fc4d3d915e9871722a39d5", "嘉岚3.0", "柔和 · 顺滑"),
        FishVoice("faccba1a8ac54016bcfc02761285e67f", "温柔动听女声", "温柔 · 舒缓"),
        FishVoice("6ce7ea8ada884bf3889fa7c7fb206691", "御女茉莉", "御女 · 轻柔"),
        FishVoice("5c353fdb312f4888836a9a5680099ef0", "女大学生", "日常 · 明亮"),
        FishVoice("a1417155aa234890aab4a18686d12849", "毕业季温情女学生", "温情 · 柔和"),
        FishVoice("bf6c479f5a384b8d857310030035824b", "活力女声", "自然 · 叙事"),
        FishVoice("57eab548c7ed4ddc974c4c153cb015b2", "女主播", "亲切 · 清晰"),
        FishVoice("b7f6ea6bf21246de894f6b9b499add43", "陶衿", "沉稳 · 温柔"),
        FishVoice("e46d11a7ce9147de9eca8f4c778d1883", "工商旅游001女", "清晰 · 专业"),
        FishVoice("c5c17c9709384ba9a4b294662a2af0b1", "千早爱音", "清亮 · 少女"),
        FishVoice("0eb38bc974e1459facca38b359e13511", "赛马娘", "元气 · 偏快"),
    ),
    FishVoiceType.MALE to listOf(
        FishVoice("54a5170264694bfc8e9ad98df7bd89c3", "丁真", "温和 · 松弛"),
        FishVoice("c7cbda1c101c4ce8906c046f01eca1a2", "董宇辉", "温暖 · 沉稳"),
        FishVoice("4f201abba2574feeae11e5ebf737859e", "王琨声音模型", "清晰 · 干练"),
        FishVoice("59cb5986671546eaa6ca8ae6f29f6d22", "央视配音", "专业 · 旁白"),
        FishVoice("dd43b30d04d9446a94ebe41f301229b5", "宣传片（大气浑厚）", "低沉 · 浑厚"),
        FishVoice("6fc59d2b56cf402eb572934114c8d8aa", "仿真人男声（故事旁白）", "沉稳 · 叙事"),
        FishVoice("21082ac382d945e29aea354e90380f11", "仿真人男声（日常活力）", "自然 · 热情"),
        FishVoice("b4bdf5dc66004241a21ff2df165bf442", "影视解说", "有张力 · 自信"),
        FishVoice("bbfff76fd7c74f35a04a33366574f2d6", "江湖", "沉稳 · 书卷气"),
        FishVoice("80cf680e668c44fc8d5795f80d903f7a", "贾小军", "纪录片 · 低沉"),
        FishVoice("ca8fb681ce2040958c15ede5eef86177", "郑翔洲", "干练 · 有力"),
        FishVoice("7c66db6e457c4d53b1fe428a8c547953", "郭德纲", "松弛 · 口语"),
    ),
)

internal fun recommendedFishVoices(query: FishVoiceQuery): List<FishVoice> {
    val keyword = query.keyword.trim()
    return recommendations.flatMap { (type, voices) ->
        if (query.type != FishVoiceType.ALL && type != query.type) return@flatMap emptyList()
        val tag = if (type == FishVoiceType.FEMALE) "女声" else "男声"
        voices.filter { "${it.title} $tag ${it.description}".contains(keyword, ignoreCase = true) }
            .map { it.copy(tags = listOf(tag)) }
    }
}
