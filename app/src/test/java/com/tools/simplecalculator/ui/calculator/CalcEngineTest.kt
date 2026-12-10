package com.tools.simplecalculator.ui.calculator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 计算器外壳的回归测试。
 *
 * 这个测试的目的不是"算得对"这么简单，而是守住伪装不被破坏：
 *  - 纯数字输入必须原样输出（用户输入 1234 按 = 看到的就是 1234，
 *    否则"按完 = 结果变成 0"会立刻暴露这不是计算器）；
 *  - 小数不能出现浮点误差（0.1 + 0.2 = 0.30000000000000004 是最刺眼的破绽）。
 */
class CalcEngineTest {

    private fun value(expr: String): String {
        val outcome = CalcEngine.evaluate(expr)
        assertTrue("$expr 应该算得出结果，实际是 $outcome", outcome is CalcEngine.Outcome.Value)
        return (outcome as CalcEngine.Outcome.Value).text
    }

    @Test
    fun plainNumber_isIdentity() {
        assertEquals("1234", value("1234"))
        assertEquals("5", value("5"))
        assertEquals("0", value("0"))
        assertEquals("12345678", value("12345678"))
    }

    @Test
    fun basicArithmetic() {
        assertEquals("3", value("1+2"))
        assertEquals("10", value("2*3+4"))
        assertEquals("14", value("2+3*4"))
        assertEquals("2.5", value("10/4"))
        assertEquals("-2", value("-5+3"))
        assertEquals("9", value("(1+2)*3"))
        assertEquals("1", value("3-2"))
    }

    @Test
    fun decimalHasNoFloatNoise() {
        assertEquals("0.3", value("0.1+0.2"))
        assertEquals("0.6", value("0.2*3"))
        assertEquals("0.3333333333", value("1/3"))
    }

    @Test
    fun divisionByZero_isError() {
        assertTrue(CalcEngine.evaluate("1/0") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("1/(2-2)") is CalcEngine.Outcome.Error)
    }

    @Test
    fun malformed_isError() {
        assertTrue(CalcEngine.evaluate("") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("1+") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("(1+2") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("1+2)") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("()") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("(1)(2)") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("1+*2") is CalcEngine.Outcome.Error)
        assertTrue(CalcEngine.evaluate("..") is CalcEngine.Outcome.Error)
    }

    @Test
    fun looksLikePin_matchesOnlyFourToEightDigits() {
        assertTrue(CalcEngine.looksLikePin("1234"))
        assertTrue(CalcEngine.looksLikePin("12345678"))
        assertFalse(CalcEngine.looksLikePin("123"))
        assertFalse(CalcEngine.looksLikePin("123456789"))
        assertFalse(CalcEngine.looksLikePin("12+4"))
        assertFalse(CalcEngine.looksLikePin(""))
    }
}
