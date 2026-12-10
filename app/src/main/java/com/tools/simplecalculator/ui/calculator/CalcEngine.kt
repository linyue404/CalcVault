package com.tools.simplecalculator.ui.calculator

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale

/**
 * 计算器求值引擎。
 *
 * 为什么自己写而不是用 ScriptEngine / Rhino / eval：
 * 这个 App 的核心卖点是"绝对断网、无后门"。塞一个 JS 引擎进去，
 * 等于给自己开了一个任意代码执行面，而且会引入一个巨大的第三方依赖。
 * 这里只做四则运算 + 括号外的一元负号，一百多行，可以逐行审。
 *
 * 用 BigDecimal 而不是 Double：0.1 + 0.2 显示 0.30000000000000004 会立刻露馅，
 * 一个"计算器"算错小数点是最刺眼的破绽。
 */
object CalcEngine {

    private val MC = MathContext(20, RoundingMode.HALF_UP)
    private val DISPLAY_MC = MathContext(10, RoundingMode.HALF_UP)

    private const val MAX_INPUT = 40

    private val PREC = mapOf("+" to 1, "-" to 1, "*" to 2, "/" to 2, "u-" to 3)

    sealed interface Outcome {
        data class Value(val text: String) : Outcome
        data object Error : Outcome
    }

    fun evaluate(expression: String): Outcome {
        if (expression.isBlank() || expression.length > MAX_INPUT) return Outcome.Error
        val tokens = tokenize(expression) ?: return Outcome.Error
        val rpn = toRpn(tokens) ?: return Outcome.Error
        val value = evalRpn(rpn) ?: return Outcome.Error
        return Outcome.Value(format(value))
    }

    /** 只判断"这段输入有没有可能是密码"：纯数字、4~8 位。不参与任何计算。 */
    fun looksLikePin(expression: String): Boolean =
        expression.length in 4..8 && expression.all { it.isDigit() }

    // ---- 词法 --------------------------------------------------------------

    private fun tokenize(src: String): List<String>? {
        val s = src.replace(" ", "")
        if (s.isEmpty()) return null

        val out = ArrayList<String>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isDigit() || c == '.' -> {
                    val start = i
                    var dot = false
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) {
                        if (s[i] == '.') {
                            if (dot) return null
                            dot = true
                        }
                        i++
                    }
                    val lit = s.substring(start, i)
                    if (lit == ".") return null
                    out.add(lit)
                }

                c == '+' || c == '-' || c == '*' || c == '/' || c == '×' || c == '÷' -> {
                    out.add(
                        when (c) {
                            '×', '*' -> "*"
                            '÷', '/' -> "/"
                            else -> c.toString()
                        }
                    )
                    i++
                }

                c == '(' || c == ')' -> {
                    out.add(c.toString())
                    i++
                }

                else -> return null
            }
        }

        // 结尾不能是运算符（"12+" 按 = 是无效输入）
        val last = out.lastOrNull() ?: return null
        if (last in PREC) return null
        return out
    }

    // ---- 调度场算法 → 逆波兰 ----------------------------------------------

    private fun toRpn(tokens: List<String>): List<String>? {
        val out = ArrayList<String>(tokens.size)
        val stack = ArrayDeque<String>()
        var prevWasOperand = false

        for (t in tokens) {
            when {
                t == "(" -> {
                    stack.addLast(t)
                    prevWasOperand = false
                }

                t == ")" -> {
                    // 一直弹到左括号；弹不到说明括号不配对
                    var matched = false
                    while (stack.isNotEmpty()) {
                        val top = stack.removeLast()
                        if (top == "(") {
                            matched = true
                            break
                        }
                        out.add(top)
                    }
                    if (!matched) return null
                    prevWasOperand = true
                }

                t in PREC -> {
                    // 出现在开头、紧跟运算符或紧跟左括号的 '-' 是一元负号
                    val op = if (t == "-" && !prevWasOperand) "u-" else t
                    val pCur = PREC.getValue(op)
                    while (true) {
                        val top = stack.lastOrNull() ?: break
                        if (top == "(") break
                        val pTop = PREC[top] ?: break
                        // 一元负号右结合：同优先级不弹出
                        val pop = pTop > pCur || (pTop == pCur && op != "u-")
                        if (!pop) break
                        out.add(stack.removeLast())
                    }
                    stack.addLast(op)
                    prevWasOperand = false
                }

                else -> {
                    out.add(t)
                    prevWasOperand = true
                }
            }
        }

        while (stack.isNotEmpty()) {
            val op = stack.removeLast()
            if (op == "(" || op !in PREC) return null   // 左括号没闭合
            out.add(op)
        }
        return out
    }

    // ---- 求值 --------------------------------------------------------------

    private fun evalRpn(rpn: List<String>): BigDecimal? {
        val st = ArrayDeque<BigDecimal>()

        for (t in rpn) {
            when (t) {
                "u-" -> {
                    val a = st.removeLastOrNull() ?: return null
                    st.addLast(a.negate())
                }

                "+", "-", "*", "/" -> {
                    val b = st.removeLastOrNull() ?: return null
                    val a = st.removeLastOrNull() ?: return null
                    val r = when (t) {
                        "+" -> a.add(b, MC)
                        "-" -> a.subtract(b, MC)
                        "*" -> a.multiply(b, MC)
                        else -> {
                            if (b.signum() == 0) return null   // 除以 0
                            a.divide(b, MC)
                        }
                    }
                    st.addLast(r)
                }

                else -> st.addLast(t.toBigDecimalOrNull() ?: return null)
            }
        }

        return if (st.size == 1) st.removeLast() else null
    }

    // ---- 显示 --------------------------------------------------------------

    private fun format(v: BigDecimal): String {
        val rounded = v.round(DISPLAY_MC).stripTrailingZeros()
        val plain = rounded.toPlainString()
        if (plain.length <= 16) return plain
        // 太长就像真计算器一样转科学计数法
        return String.format(Locale.US, "%.8E", rounded)
    }
}
