package com.corriente.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * A2.13: наборы строк всех языков совпадают по ключам (`<string>` и `<plurals>`) — иначе новая строка
 * появляется только в одной локали, и в другой экран показывает fallback. `values` — английский (язык по умолчанию
 * для неподдержанных локалей), `values-ru` и `values-es` — переводы; виджет проверяется так же.
 */
class StringResourcesParityTest {

    private fun keys(path: String): Set<String> {
        val text = File(path).readText()
        return Regex("""<(?:string|plurals|string-array)\s+name="([^"]+)"""").findAll(text).map { it.groupValues[1] }.toSet()
    }

    private fun assertSameKeys(res: String) {
        val base = keys("$res/values/strings.xml")
        for (lang in listOf("ru", "es")) {
            val other = keys("$res/values-$lang/strings.xml")
            assertEquals("$res: нет в values-$lang", emptySet<String>(), base - other)
            assertEquals("$res: нет в values (есть в values-$lang)", emptySet<String>(), other - base)
        }
    }

    @Test
    fun `every language defines the same keys`() {
        assertSameKeys("src/main/res")
        assertSameKeys("../widget/src/main/res")
    }
}
