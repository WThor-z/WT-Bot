package dev.wthor.wtbot

data class Person(
    val name: String,
    val description: String,
    val starters: List<String>,
    val members: List<String> = emptyList(),
) {
    val group get() = members.isNotEmpty()
}

val contacts = linkedMapOf(
    "isle" to Person("小屿", "日常搭档", listOf("周末去海边走走", "帮我列一份行李清单", "给我一个写作灵感")),
    "club" to Person("周末计划", "一起定路线、选照片", listOf("沿途哪里适合拍照？", "封面要不要加地名？"), listOf("isle", "lens")),
    "leaf" to Person("知页", "读书与笔记", listOf("把这段展开讲讲", "给我一个阅读计划")),
    "lens" to Person("拾光", "摄影与构图", listOf("日落时怎么拍人像？", "帮我选个封面")),
    "code" to Person("阿栈", "编程与调试", listOf("给我一个代码例子", "表格里怎么比较两条路线？")),
)

data class Stop(val time: String, val title: String, val text: String)

object Guide {
    const val title = "海边散步指南"
    fun subtitle(version: Int) = if (version == 2) "从白沙湾走到灯塔" else "从灯塔走到白沙湾"
    fun stops(version: Int) = if (version == 2) listOf(
        Stop("15:30", "白沙湾", "从靠海的木栈道出发。退到树荫下，回头能拍到整条弧形的海岸线。"),
        Stop("16:10", "沿海松林", "沿步道往北，走到第二个观景台。这里有长椅，可以歇一会儿，等光线柔和下来。"),
        Stop("17:00", "白色灯塔", "从西侧的小坡看过去，把灯塔放在画面右边。看完日落，留二十分钟走回车站。"),
    ) else listOf(
        Stop("14:30", "白色灯塔", "从灯塔下的观景台出发，往南沿着木栈道散步。"),
        Stop("15:20", "沿海松林", "在松林边的长椅休息，留半小时喝杯咖啡。"),
        Stop("16:30", "白沙湾", "傍晚抵达白沙湾，在沙滩上等日落，再沿原路折返。"),
    )
    fun feedback(version: Int) = if (version == 2) "想在灯塔看日落，出发时间也晚一点。" else "下午沿海走走，安排三站就好。"
    fun plain(version: Int) = buildString {
        appendLine("$title · 第 ${version} 版")
        appendLine(subtitle(version))
        stops(version).forEach { appendLine("\n${it.time}  ${it.title}\n${it.text}") }
        append("\nWT-Bot · 本地示例路线")
    }
}

object SampleContent {
    private const val day = 86_400_000L
    private const val minute = 60_000L

    fun initial(at: Long = now()): Workspace {
        val home = Conversation("isle", at - 4 * minute, lines = listOf(
            Line(time = at - 8 * minute, text = "周六想去海边走走，别太赶。", mine = true),
            Line(time = at - 7 * minute, text = "从白沙湾走到灯塔吧。沿海岸走三公里，中途有片松林，可以停下来喝杯咖啡。", guide = 2,
                reasoning = "把原来的三站倒过来，终点就能看到日落。步行留出一小时，松林休息和拍照再留半小时。路线和时间均为本地示例。"),
            Line(time = at - 5 * minute, text = "想在灯塔看日落，几点出发好？", mine = true),
            Line(time = at - 4 * minute, text = "下午三点半吧。慢慢走，五点左右就能到灯塔，正好坐下来等日落。"),
        ))
        val club = Conversation("club", at - 65 * minute, lines = listOf(
            Line(time = at - 67 * minute, text = "相册封面要不要写上地名？", mine = true),
            Line(time = at - 66 * minute, text = "我想留下地名和日期。以后再翻开，就知道是哪年去的了。", author = "isle",
                reasoning = "封面负责第一眼的氛围，扉页适合记录时间和地点。这两件事可以分开做。"),
            Line(time = at - 65 * minute, text = "可以写在扉页上，封面就留给海面的光。", author = "lens", approval = "cover"),
        ))
        val book = Conversation("leaf", at - 190 * minute, lines = buildList {
            add(Line(time = at - 195 * minute, text = "看一张趋势图，怎样才不容易读错？", mine = true))
            reading.forEachIndexed { i, paragraph ->
                add(Line(time = at - (194 - i) * minute, text = paragraph))
            }
            add(Line(time = at - 180 * minute, text = "要把读图方法放进这次的笔记里吗？", approval = "notes"))
        })
        val code = Conversation("code", at - day, lines = listOf(
            Line(time = at - day, text = "用表格和一段代码展示两条路线吧。", mine = true),
            Line(time = at - day, text = sampleCode),
        ))
        val photos = Conversation("lens", at - 2 * day, lines = listOf(
            Line(time = at - 2 * day, text = "逆光的时候怎么拍？", mine = true),
            Line(time = at - 2 * day, text = photoTip),
        ))
        return Workspace(
            chats = listOf(home, club, book, code, photos).associateBy { it.contact }, active = home.contact,
            approvals = listOf(
                Approval("cover", "club", "分享「海岸相册 · 第一版」", "仅读取这份相册，发给周末计划群的小屿和拾光。", at + day),
                Approval("notes", "leaf", "将读图方法追加到「研读笔记」", "只写入笔记末尾，保留原来的内容。", at + 2 * day),
            ),
            memories = listOf(
                Memory("isle", "喜欢慢慢走，一次行程最多安排三站。", "海边散步指南"),
                Memory("leaf", "读图时先讲结论，再解释坐标和单位。", "读图时先看什么"),
                Memory("club", "相册用竖版封面，地点放在扉页。", "相册封面怎么选"),
            ),
        )
    }

    private const val photoTip = "让人站在太阳侧前方，用肩膀挡住一部分光。先点一下脸部对焦，再把曝光稍微往下拉，头发边缘会留下一圈暖光。"
    private const val packingList = "**随身带**\n水、薄外套、防晒霜和充电宝。\n\n**拍照用**\n擦镜布和一个能封口的小袋子，海风大时可以挡住细沙。"
    private val sampleCode = """
        想看日落就选第二条。路程相同，区别在终点。

        | 版本 | 起点 | 途经 | 终点 | 出发时间 | 距离 |
        | 第一版 | 灯塔 | 沿海松林 | 白沙湾 | 14:30 | 3 公里 |
        | 第二版 | 白沙湾 | 沿海松林 | 灯塔 | 15:30 | 3 公里 |

        用 Kotlin 可以直接反转站点顺序。

        ```kotlin
        val stops = listOf("白色灯塔", "沿海松林", "白沙湾")
        val sunset = stops.reversed()
        println(sunset.joinToString(" → "))
        ```
    """.trimIndent()
    private val reading = listOf(
        "**先读标题，再看横纵轴。**\n先弄清楚图里是谁、在什么时间、发生了什么变化。遮住图注，试试能不能用一句话复述这件事。",
        "**看清单位**\n例如两条线都在往上走，其中一条表示人数，另一条表示占比。如果它们用的是左右两套刻度，就不能用线的高低判断谁更多。",
        "**找到比较的起点**\n从零开始和从九十开始，十个单位的变化看起来完全不同。把起点、终点和变化量写下来，会比盯着斜率更直观。",
        "**检查时间间隔**\n有的图前半段按年，后半段按月。两段在画面上的距离一样，实际跨过的时间却不同。先把它们换算到相同的时间跨度。",
        "**回到原始数据**\n挑一个最显眼的拐点，再选前后各一个点。对照表格看是否有缺失值、采样方式调整，或统计范围变化。",
        "**最后再下结论**\n试着把「我看到的变化」和「我猜测的原因」分两行写。第一行可以直接从图上核对，第二行还需要额外的证据。",
    )

    // These examples exercise the client locally. No model or service is contacted.
    fun replies(chat: Conversation, message: Line, at: Long): List<Line> {
        val members = chat.person.members
        val named = members.filter { message.text.contains("@${contacts.getValue(it).name}") }
        if (members.isNotEmpty() && message.files.isEmpty() &&
            (named.size > 1 || "分别" in message.text || (named.isNotEmpty() && "封面" in message.text))) {
            val authors = if (named.size == 1) named else members
            return authors.map { author ->
                val text = when {
                    "封面" in message.text || "地名" in message.text ->
                        if (author == "lens") "我想保留干净的海面，把地名放在扉页，封面只放照片。"
                        else "我会保留地名，放在封面左下角。几年后翻看，一眼就能认出这次旅行。"
                    author == "lens" -> photoTip
                    else -> "我建议从白沙湾出发，经过松林，傍晚在灯塔边留半小时慢慢拍照。"
                }
                Line(text = text, author = author, time = at)
            }
        }
        return listOf(reply(chat, message, at))
    }

    private fun reply(chat: Conversation, message: Line, at: Long): Line {
        val q = message.text
        fun has(vararg words: String) = words.any(q::contains)
        val member = chat.person.members.firstOrNull { q.contains("@${contacts.getValue(it).name}") }
        var version = 0
        val text = when {
            message.files.isNotEmpty() -> "已在本机保存${message.files.size} 份附件。你可以点开预览，也可以从对话详情里找回来。演示模式不会把文件传给其他人。"
            has("阅读计划") -> "**第一遍 · 先看结构**\n花十分钟读标题和图注，把不懂的词圈出来。\n\n**第二遍 · 找一个问题**\n挑一张图，试着用自己的话解释。\n\n**第二天 · 回忆**\n合上书写三句话，再回到原文核对。"
            has("展开", "详细", "长文", "读图", "曲线") -> reading.joinToString("\n\n")
            has("代码", "表格", "Kotlin") -> sampleCode
            has("清单", "带什么", "行李") -> packingList
            has("拍照点", "哪里拍", "哪里适合拍照", "机位") -> "**白沙湾** 适合拍远景，站在木栈道尽头，把海岸线放在画面下方。\n\n**松林** 可以拍树影。到灯塔后再往西走几步，正好能让夕阳落在塔的旁边。"
            has("拍", "人像", "逆光") -> photoTip
            has("封面", "地名") -> "我会把海面留给封面，在扉页印上地点和日期。这样既留住了当时的光，也记得是哪一天。"
            has("海边", "灯塔", "散步", "路线", "第一版", "日落") -> {
                version = if (has("第一版", "原版")) 1 else 2
                "可以试试这条路线，${Guide.subtitle(version)}。中间有一段松林，走累了就停下来坐一会儿。"
            }
            has("灵感", "写作") -> "写一封从灯塔寄出的信吧。第一句可以是「每天傍晚，我都把同一束光送到海的另一边。」"
            has("谢谢", "好的", "你好", "在吗") -> "我在。想继续聊海边的路线，还是看看周末要带什么？"
            message.quote.isNotBlank() -> "这段引用已经和你的问题保存在一起了。点开原消息，还可以换一段继续问。"
            else -> "已保存在这台设备上。当前是本地演示，只能回答预设的问题。"
        }
        return Line(time = at, text = text, author = member ?: chat.person.members.firstOrNull().orEmpty(), guide = version)
    }
}
