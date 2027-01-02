package cn.xihan.qdds.hooks

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** 起点 QDBookCopyrightItem 对应的 TXT 排版。非版权页交回普通正文流程。 */
internal object ShelfCopyrightText {
    fun format(title: String, body: String): String? {
        val source = body.trim { it.isWhitespace() || it == '\uFEFF' }
        if (!source.startsWith('{') || !source.endsWith('}')) return null
        val page = try {
            val parser = JSONTokener(source)
            val obj = parser.nextValue() as? JSONObject ?: return null
            if (parser.nextClean() != '\u0000') return null
            obj
        } catch (_: JSONException) {
            return null
        }
        val namedPage = title.trim().removeSurrounding("【", "】") in setOf("版权信息", "版权页", "版权声明")
        val hasNotice = page.has("Copyright") || page.has("PunishInfo")
        if (!namedPage && !(hasNotice && page.has("BookName") && page.has("Author"))) return null

        val lines = mutableListOf<String>()
        fun add(key: String, label: String) {
            val value = page.field(key)
            if (value.isNotEmpty()) lines.add("$label：$value")
        }
        add("BookName", "书名")
        add("Author", "作者")
        add("CategoryName", "类型")
        add("BookStatus", "状态")
        add("WordsCnt", "字数")
        add("PunishTime", "上架时间")
        add("ISBN", "ISBN")
        add("AuthorWords", "作者寄语")
        val paragraphs = mutableListOf<String>()
        if (lines.isNotEmpty()) paragraphs.add(lines.joinToString("\n"))
        for (key in listOf("PunishInfo", "Copyright", "WelcomeSpeech")) {
            val notice = page.field(key)
            if (notice.isNotEmpty() && notice !in paragraphs) paragraphs.add(notice)
        }
        page.optJSONArray("FansList")?.let { fans ->
            val names = mutableListOf<String>()
            for (index in 0 until fans.length()) {
                val fan = fans.optJSONObject(index) ?: continue
                val name = fan.field("NickName")
                if (name.isEmpty()) continue
                val rank = fan.field("RankName")
                names.add(if (rank.isEmpty()) name else "[$rank] $name")
            }
            if (names.isNotEmpty()) paragraphs.add(names.joinToString("、"))
        }
        return paragraphs.joinToString("\n\n").ifEmpty { null }
    }

    private fun JSONObject.field(key: String): String {
        val value = opt(key)
        if (value !is String && value !is Number) return ""
        return value.toString().replace("\r\n", "\n").replace('\r', '\n')
            .replace("&nbsp;", " ").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">")
            .trim().takeUnless { it == "null" }.orEmpty()
    }
}
