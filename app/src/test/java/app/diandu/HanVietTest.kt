package app.diandu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class HanVietTest {
    private val sample = HanViet(
        mapOf(
            "中" to listOf("zhong1" to "trung", "zhong4" to "trúng"),
            "国" to listOf("guo2" to "quốc"),
            "國" to listOf("*" to "quốc"),
            "好" to listOf("hao3" to "hảo", "hao4" to "hiếu"),
            "爱" to listOf("ai4" to "ái"),
            "设" to listOf("she4" to "thiết"),
            "置" to listOf("*" to "trí"),
            "了" to listOf("liao3" to "liễu"),
        )
    )

    @Test
    fun polyphonicDisambiguation() {
        assertEquals("trung quốc", sample.reading("中国", "zhong1 guo2"))
        assertEquals("trúng", sample.reading("中", "zhong4"))
        assertEquals("ái hiếu", sample.reading("爱好", "ai4 hao4"))
        assertEquals("thiết trí", sample.reading("设置", "she4 zhi4"))
    }

    @Test
    fun neutralToneFallsBackToBaseSyllable() {
        assertEquals("liễu", sample.lookupChar("了", "liao5"))
        assertNull(sample.lookupChar("不存在", "bu4"))
    }

    @Test
    fun bundledAssetParsesAndResolvesCommonWords() {
        val asset = File("src/main/assets/hanviet.dat")
        if (!asset.exists()) return
        val hv = asset.inputStream().use { HanViet.parse(it) }
        assertEquals("thiết trí", hv.reading("设置", "she4 zhi4"))
        assertEquals("trung quốc", hv.reading("中国", "zhong1 guo2"))
        assertEquals("điện thoại", hv.reading("电话", "dian4 hua4"))
        assertEquals("học tập", hv.reading("学习", "xue2 xi2"))
    }

    @Test
    fun sentenceSpanExtractsClauseOrWholeShortRun() {
        assertEquals(0..4, extractSentenceSpan("连接与共享", 2))
        val para = "今天天气很好。我们去喝咖啡吧！明天见。" +
            "这是一段非常非常长的测试文章，用来超过默认的一百二十个字符限制，确保它会按句号自动截取当前点击的那一句话，" +
            "而不会把一整篇长文全部发给翻译接口导致界面显示过长或者延迟太久。再加上一些文字确保长度绝对大于一百二十个汉字。"
        assert(para.length > 120)
        val idx = para.indexOf("咖啡")
        val span = extractSentenceSpan(para, idx)
        assertEquals("我们去喝咖啡吧！", para.substring(span.first, span.last + 1))
    }

    @Test
    fun targetLangMapsCorrectly() {
        assertEquals("vi", OnlineTranslator.targetLangFor(Dictionary.LANG_VI))
        assertEquals("vi", OnlineTranslator.targetLangFor(Dictionary.LANG_VI_EN))
        assertEquals("en", OnlineTranslator.targetLangFor(Dictionary.LANG_EN))
        assertEquals("de", OnlineTranslator.targetLangFor(Dictionary.LANG_DE))
    }

    @Test
    fun groupEntriesMergesBilingualSameReading() {
        val entries = listOf(
            DictEntry("鎖屏", "锁屏", "suo3 ping2", listOf("màn hình khóa"), language = "VI"),
            DictEntry("鎖屏", "锁屏", "suo3 ping2", listOf("lock screen", "to lock screen"), language = "EN"),
        )
        val grouped = groupEntriesByReading(entries, traditional = false)
        assertEquals(1, grouped.size)
        assertEquals("锁屏", grouped[0].form)
        assertEquals(2, grouped[0].sections.size)
        assertEquals("VI", grouped[0].sections[0].first)
        assertEquals("EN", grouped[0].sections[1].first)
    }
}
