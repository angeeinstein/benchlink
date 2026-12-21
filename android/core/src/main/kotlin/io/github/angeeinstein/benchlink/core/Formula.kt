package io.github.angeeinstein.benchlink.core

import kotlin.math.PI
import kotlin.math.E

/**
 * The formulas of the measurement engine: arithmetic on numbers and named values, compiled once
 * into a function that runs for every sample. True is 1, false is 0; a missing value is NaN
 * (comparisons with it are false). No loops, no assignment: a formula always ends at once.
 *
 *     sqrt(acc.x^2 + acc.y^2 + acc.z^2) - 9.81
 *     mic.level > -20 && t > 1 ? 1 : 0
 *
 * Operators by precedence: `? :`, `||`, `&&`, comparisons (`< <= > >= == !=`), `+ -`, `* / %`,
 * unary `- !`, `^` (power, right to left). Names may have dots (`acc.x`, `hits.count`); the engine
 * says what each one is ([resolve]). Functions: see [FUNCTIONS].
 */
class Formula private constructor(val text: String, private val root: () -> Double, val names: Set<String>) {
    fun eval(): Double = root()

    override fun toString() = text

    companion object {
        const val MAX_LENGTH = 1000
        private const val MAX_DEPTH = 60

        /** Name -> (arguments allowed, implementation); a range of -1 means any number (at least one). */
        val FUNCTIONS: Map<String, Pair<IntRange, (DoubleArray) -> Double>> = mapOf(
            "sqrt" to (1..1 to { a -> kotlin.math.sqrt(a[0]) }),
            "abs" to (1..1 to { a -> kotlin.math.abs(a[0]) }),
            "sin" to (1..1 to { a -> kotlin.math.sin(a[0]) }),
            "cos" to (1..1 to { a -> kotlin.math.cos(a[0]) }),
            "tan" to (1..1 to { a -> kotlin.math.tan(a[0]) }),
            "asin" to (1..1 to { a -> kotlin.math.asin(a[0]) }),
            "acos" to (1..1 to { a -> kotlin.math.acos(a[0]) }),
            "atan" to (1..1 to { a -> kotlin.math.atan(a[0]) }),
            "atan2" to (2..2 to { a -> kotlin.math.atan2(a[0], a[1]) }),
            "exp" to (1..1 to { a -> kotlin.math.exp(a[0]) }),
            "ln" to (1..1 to { a -> kotlin.math.ln(a[0]) }),
            "log10" to (1..1 to { a -> kotlin.math.log10(a[0]) }),
            "log2" to (1..1 to { a -> kotlin.math.log2(a[0]) }),
            "pow" to (2..2 to { a -> Math.pow(a[0], a[1]) }),
            "floor" to (1..1 to { a -> kotlin.math.floor(a[0]) }),
            "ceil" to (1..1 to { a -> kotlin.math.ceil(a[0]) }),
            "round" to (1..2 to { a -> if (a.size == 1) Math.rint(a[0]) else Math.pow(10.0, a[1]).let { f -> Math.rint(a[0] * f) / f } }),
            "sign" to (1..1 to { a -> kotlin.math.sign(a[0]) }),
            "min" to (1..16 to { a -> a.minOrNull()!! }),
            "max" to (1..16 to { a -> a.maxOrNull()!! }),
            "hypot" to (1..16 to { a -> kotlin.math.sqrt(a.sumOf { it * it }) }),
            "clamp" to (3..3 to { a -> a[0].coerceIn(minOf(a[1], a[2]), maxOf(a[1], a[2])) }),
            "deg" to (1..1 to { a -> Math.toDegrees(a[0]) }),
            "rad" to (1..1 to { a -> Math.toRadians(a[0]) }),
            "valid" to (1..1 to { a -> if (a[0].isNaN()) 0.0 else 1.0 }),
            "or_else" to (2..2 to { a -> if (a[0].isNaN()) a[1] else a[0] }),
            "between" to (3..3 to { a -> if (a[0] >= minOf(a[1], a[2]) && a[0] <= maxOf(a[1], a[2])) 1.0 else 0.0 }),
            // pressure (hPa) to height (m) against a reference pressure: the international barometric formula
            "height" to (2..2 to { a -> 44330.0 * (1 - Math.pow(a[0] / a[1], 1 / 5.255)) }),
        )

        val CONSTANTS = mapOf("pi" to PI, "e" to E, "g0" to 9.80665, "nan" to Double.NaN)

        /**
         * Compiles [text]; [resolve] gives a name's current value as a function, or null for an unknown
         * name. Throws [FormulaException] with the place of the mistake.
         */
        fun compile(text: String, resolve: (String) -> (() -> Double)?): Formula {
            if (text.length > MAX_LENGTH) throw FormulaException("a formula may have at most $MAX_LENGTH characters")
            val p = Parser(text, resolve)
            val root = p.parse()
            return Formula(text, root, p.names)
        }

        /** The names [text] uses (without compiling it): to know which inputs a measurement needs. */
        fun namesIn(text: String): Set<String> {
            val names = mutableSetOf<String>()
            compile(text) { n -> names += n; { 0.0 } }
            return names
        }
    }

    private class Parser(val s: String, val resolve: (String) -> (() -> Double)?) {
        var i = 0
        var depth = 0
        val names = mutableSetOf<String>()

        fun parse(): () -> Double {
            val e = ternary()
            skip()
            if (i < s.length) fail("unexpected '${s[i]}'")
            return e
        }

        fun fail(msg: String): Nothing = throw FormulaException("$msg at position ${i + 1} of '$s'")

        fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun eat(op: String): Boolean {
            skip()
            if (!s.startsWith(op, i)) return false
            // "<" must not take the first half of "<=", "=" never stands alone, "|" and "&" only doubled
            if ((op == "<" || op == ">" || op == "!") && s.startsWith("=", i + 1)) return false
            i += op.length
            return true
        }

        inline fun nested(f: () -> (() -> Double)): () -> Double {
            if (++depth > MAX_DEPTH) fail("the formula is nested too deeply")
            try { return f() } finally { depth-- }
        }

        fun ternary(): () -> Double = nested {
            val c = or()
            if (eat("?")) {
                val a = ternary()
                if (!eat(":")) fail("':' expected")
                val b = ternary()
                val pick: () -> Double = { val v = c(); if (v != 0.0 && !v.isNaN()) a() else b() }
                pick
            } else c
        }

        fun or(): () -> Double {
            var l = and()
            while (eat("||")) { val a = l; val b = and(); l = { if (truth(a()) || truth(b())) 1.0 else 0.0 } }
            return l
        }

        fun and(): () -> Double {
            var l = cmp()
            while (eat("&&")) { val a = l; val b = cmp(); l = { if (truth(a()) && truth(b())) 1.0 else 0.0 } }
            return l
        }

        fun cmp(): () -> Double {
            val l = add()
            for (op in listOf("<=", ">=", "==", "!=", "<", ">")) {
                if (eat(op)) {
                    val r = add()
                    return when (op) {
                        "<=" -> { { if (l() <= r()) 1.0 else 0.0 } }
                        ">=" -> { { if (l() >= r()) 1.0 else 0.0 } }
                        "==" -> { { if (l() == r()) 1.0 else 0.0 } }
                        "!=" -> { { val a = l(); val b = r(); if (!a.isNaN() && !b.isNaN() && a != b) 1.0 else 0.0 } }
                        "<" -> { { if (l() < r()) 1.0 else 0.0 } }
                        else -> { { if (l() > r()) 1.0 else 0.0 } }
                    }
                }
            }
            return l
        }

        fun add(): () -> Double {
            var l = mul()
            while (true) {
                val a = l
                l = when {
                    eat("+") -> { val b = mul(); { a() + b() } }
                    eat("-") -> { val b = mul(); { a() - b() } }
                    else -> return l
                }
            }
        }

        fun mul(): () -> Double {
            var l = unary()
            while (true) {
                val a = l
                l = when {
                    eat("*") -> { val b = unary(); { a() * b() } }
                    eat("/") -> { val b = unary(); { a() / b() } }
                    eat("%") -> { val b = unary(); { a() % b() } }
                    else -> return l
                }
            }
        }

        fun unary(): () -> Double = nested {
            when {
                eat("-") -> { val a = unary(); { -a() } }
                eat("+") -> unary()
                eat("!") -> { val a = unary(); { if (truth(a())) 0.0 else 1.0 } }
                else -> pow()
            }
        }

        fun pow(): () -> Double {
            val base = atom()
            if (eat("^")) {
                val ex = unary()
                return { Math.pow(base(), ex()) }
            }
            return base
        }

        fun atom(): () -> Double = nested {
            skip()
            if (i >= s.length) fail("a value is missing")
            val c = s[i]
            when {
                c == '(' -> {
                    i++
                    val e = ternary()
                    if (!eat(")")) fail("')' expected")
                    e
                }
                c.isDigit() || c == '.' -> number()
                c.isLetter() || c == '_' -> name()
                else -> fail("unexpected '$c'")
            }
        }

        fun number(): () -> Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                val save = i
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i < s.length && s[i].isDigit()) { while (i < s.length && s[i].isDigit()) i++ } else i = save
            }
            val v = s.substring(start, i).toDoubleOrNull() ?: run { i = start; fail("not a number") }
            return { v }
        }

        fun name(): () -> Double {
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || (s[i] == '.' && i + 1 < s.length && (s[i + 1].isLetter() || s[i + 1] == '_')))) i++
            val n = s.substring(start, i)
            skip()
            if (i < s.length && s[i] == '(') {
                val (arity, f) = FUNCTIONS[n] ?: run { i = start; fail("unknown function '$n' (there are ${FUNCTIONS.keys.sorted().joinToString(", ")})") }
                i++
                val args = mutableListOf<() -> Double>()
                if (!eat(")")) {
                    do { args += ternary() } while (eat(","))
                    if (!eat(")")) fail("')' expected after the arguments of $n")
                }
                if (args.size !in arity) { i = start; fail("$n takes ${if (arity.first == arity.last) "${arity.first}" else "${arity.first} to ${arity.last}"} argument(s), not ${args.size}") }
                if (n == "or_else") { val a = args[0]; val b = args[1]; return { val v = a(); if (v.isNaN()) b() else v } }
                val arr = args.toTypedArray()
                return when (arr.size) {
                    1 -> { val a = arr[0]; val buf = DoubleArray(1); { buf[0] = a(); f(buf) } }
                    else -> { { f(DoubleArray(arr.size) { k -> arr[k]() }) } }
                }
            }
            val r = resolve(n)
            if (r != null) { names += n; return r }
            CONSTANTS[n]?.let { v -> return { v } }
            i = start
            fail("unknown name '$n'")
        }

        fun truth(v: Double) = v != 0.0 && !v.isNaN()
    }
}

class FormulaException(message: String) : Exception(message)
