package dev.nightjar.mast.core.api.analyzer.descriptor

import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * A guard expression that passed the reference parser.
 *
 * Analyzer descriptors use guard expressions in sequence transitions (`if`), in signature
 * predicates (`predicate`) and in conditional emit severities ([EmitSeverity.Conditional]). The grammar is `schema/guard-expr.ebnf`. It has literals, `event` and
 * `ctx` fields, comparison and boolean operators, the ternary operator and a fixed list of
 * functions ([GuardFunction]). It has no loops, no recursion and no user functions. A parsed
 * expression has at most [MAX_NODES] nodes and a depth of at most [MAX_DEPTH].
 *
 * This parser checks syntax and limits only. The detection runtime compiles the tree and checks
 * field names and types.
 *
 * @property source The expression text.
 * @property root The root node of the tree.
 * @property nodeCount The number of nodes in the tree.
 * @property depth The number of nodes on the longest path from the root to a leaf.
 * @since apiLevel 1
 */
public class GuardExpr private constructor(
    public val source: String,
    public val root: GuardNode,
    public val nodeCount: Int,
    public val depth: Int,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is GuardExpr && source == other.source && root == other.root)

    override fun hashCode(): Int = 31 * source.hashCode() + root.hashCode()

    override fun toString(): String = "GuardExpr($source)"

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The longest expression text, in characters.
         *
         * @since apiLevel 1
         */
        public const val MAX_LENGTH: Int = 1024

        /**
         * The largest number of nodes in one expression.
         *
         * @since apiLevel 1
         */
        public const val MAX_NODES: Int = 64

        /**
         * The largest depth of one expression. A single leaf has depth 1.
         *
         * @since apiLevel 1
         */
        public const val MAX_DEPTH: Int = 16

        /**
         * The longest duration literal, and the longest window of `recentLongDisconnect` and
         * `selfInducedNetTypeChange`. A guard looks back at most one year.
         *
         * @since apiLevel 1
         */
        public val MAX_DURATION: Duration = 365.days

        /**
         * Parses [text].
         *
         * @throws GuardExprException when the text is not a valid guard expression or breaks a
         *   limit. The exception gives the position of the problem.
         * @since apiLevel 1
         */
        public fun parse(text: String): GuardExpr {
            if (text.length > MAX_LENGTH) {
                throw GuardExprException(MAX_LENGTH, "The expression is longer than $MAX_LENGTH characters.")
            }
            val tokens = Lexer(text).tokens()
            val root = Parser(tokens).parseAll()
            firstTooDeep(root, 1)?.let { node ->
                throw GuardExprException(node.position, "The expression is deeper than $MAX_DEPTH levels.")
            }
            return GuardExpr(text, root, countNodes(root), depthOf(root))
        }

        // The node limit keeps every tree at 64 nodes or fewer, so these recursions stay shallow.
        private fun countNodes(node: GuardNode): Int = 1 + node.children().sumOf { countNodes(it) }

        private fun depthOf(node: GuardNode): Int = 1 + (node.children().maxOfOrNull { depthOf(it) } ?: 0)

        private fun firstTooDeep(node: GuardNode, level: Int): GuardNode? {
            if (level > MAX_DEPTH) return node
            return node.children().firstNotNullOfOrNull { firstTooDeep(it, level + 1) }
        }
    }
}

/**
 * The text is not a valid guard expression.
 *
 * @property position The offset of the problem in the text, counted from 0. It equals the text
 *   length when the text ends too early.
 * @property detail What is wrong, without the position.
 * @since apiLevel 1
 */
public class GuardExprException(
    public val position: Int,
    public val detail: String,
) : IllegalArgumentException("Position $position: $detail")

private enum class TokenKind {
    NUMBER, DURATION, STRING, IDENTIFIER,
    EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL,
    AND, OR, NOT, QUESTION, COLON, LEFT_PAREN, RIGHT_PAREN, COMMA, DOT,
    END,
}

private class Token(
    val kind: TokenKind,
    val text: String,
    val position: Int,
    val number: Double = 0.0,
    val duration: Duration = Duration.ZERO,
    val string: String = "",
) {
    fun describe(): String = when (kind) {
        TokenKind.END -> "the end of the expression"
        else -> if (text.length <= 24) "\"$text\"" else "\"${text.take(24)}...\""
    }
}

private class Lexer(private val text: String) {
    private var i = 0

    fun tokens(): List<Token> {
        val out = mutableListOf<Token>()
        while (true) {
            skipSpace()
            if (i >= text.length) break
            out += next()
        }
        if (out.isEmpty()) throw GuardExprException(0, "The expression is empty.")
        out += Token(TokenKind.END, "", text.length)
        return out
    }

    private fun skipSpace() {
        while (i < text.length && text[i].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) i++
    }

    private fun next(): Token {
        val start = i
        val c = text[i]
        return when {
            c.isAsciiDigit() || (c == '-' && text.getOrNull(i + 1)?.isAsciiDigit() == true) -> number(start)
            c.isAsciiLetter() || c == '_' -> identifier(start)
            c == '"' || c == '\'' -> string(start, c)
            else -> operator(start, c)
        }
    }

    private fun number(start: Int): Token {
        val negative = text[i] == '-'
        if (negative) i++
        while (i < text.length && text[i].isAsciiDigit()) i++
        var whole = true
        if (i + 1 < text.length && text[i] == '.' && text[i + 1].isAsciiDigit()) {
            whole = false
            i++
            while (i < text.length && text[i].isAsciiDigit()) i++
        }
        val numberText = text.substring(start, i)
        if (i < text.length && text[i].isAsciiLetter()) {
            val unitStart = i
            while (i < text.length && text[i].isAsciiLetter()) i++
            val unitText = text.substring(unitStart, i)
            if (i < text.length && (text[i].isAsciiDigit() || text[i] == '_')) {
                throw GuardExprException(i, "Unexpected character after the duration \"${text.substring(start, i)}\".")
            }
            return duration(start, numberText, unitText, unitStart, negative, whole)
        }
        if (i < text.length && text[i] == '_') {
            throw GuardExprException(i, "Unexpected \"_\" after the number \"$numberText\".")
        }
        val value = numberText.toDouble()
        if (value.isInfinite()) throw GuardExprException(start, "The number is too large.")
        return Token(TokenKind.NUMBER, numberText, start, number = value)
    }

    private fun duration(
        start: Int,
        numberText: String,
        unitText: String,
        unitStart: Int,
        negative: Boolean,
        whole: Boolean,
    ): Token {
        val unit = DURATION_UNITS[unitText]
            ?: throw GuardExprException(unitStart, "Unknown duration unit \"$unitText\". Use ms, s, m, h or d.")
        if (negative) throw GuardExprException(start, "A duration cannot be negative.")
        if (!whole) throw GuardExprException(start, "A duration needs a whole number, for example 90s.")
        val limit = GuardExpr.MAX_DURATION.toLong(unit)
        val amount = numberText.toLongOrNull()
        if (amount == null || amount > limit) {
            throw GuardExprException(start, "The duration is longer than ${GuardExpr.MAX_DURATION}.")
        }
        if (amount == 0L) throw GuardExprException(start, "A duration must be more than zero.")
        return Token(TokenKind.DURATION, numberText + unitText, start, duration = amount.toDuration(unit))
    }

    private fun identifier(start: Int): Token {
        while (i < text.length && (text[i].isAsciiLetterOrDigit() || text[i] == '_')) i++
        return Token(TokenKind.IDENTIFIER, text.substring(start, i), start)
    }

    private fun string(start: Int, quote: Char): Token {
        i++
        val contentStart = i
        while (i < text.length && text[i] != quote) {
            val c = text[i]
            if (c == '\n' || c == '\r') throw GuardExprException(start, "The text in quotes is not closed on its line.")
            if (c == '\\') throw GuardExprException(i, "A backslash is not allowed in quoted text.")
            i++
        }
        if (i >= text.length) throw GuardExprException(start, "The text in quotes is not closed.")
        val content = text.substring(contentStart, i)
        i++
        return Token(TokenKind.STRING, text.substring(start, i), start, string = content)
    }

    private fun operator(start: Int, c: Char): Token {
        val pair = if (i + 1 < text.length) text.substring(i, i + 2) else ""
        val two = TWO_CHAR_OPERATORS[pair]
        if (two != null) {
            i += 2
            return Token(two, pair, start)
        }
        val one = ONE_CHAR_OPERATORS[c]
        if (one != null) {
            i++
            return Token(one, c.toString(), start)
        }
        val hint = when (c) {
            '=' -> " Use == to compare."
            '&' -> " Use && for and."
            '|' -> " Use || for or."
            '+', '-', '*', '/', '%' -> " Arithmetic is not allowed."
            else -> ""
        }
        val shown = if (c.code in 0x21..0x7E) "\"$c\"" else "U+" + c.code.toString(16).uppercase().padStart(4, '0')
        throw GuardExprException(start, "Unexpected character $shown.$hint")
    }

    private companion object {
        val DURATION_UNITS = mapOf(
            "ms" to DurationUnit.MILLISECONDS,
            "s" to DurationUnit.SECONDS,
            "m" to DurationUnit.MINUTES,
            "h" to DurationUnit.HOURS,
            "d" to DurationUnit.DAYS,
        )
        val TWO_CHAR_OPERATORS = mapOf(
            "==" to TokenKind.EQUAL,
            "!=" to TokenKind.NOT_EQUAL,
            "<=" to TokenKind.LESS_OR_EQUAL,
            ">=" to TokenKind.GREATER_OR_EQUAL,
            "&&" to TokenKind.AND,
            "||" to TokenKind.OR,
        )
        val ONE_CHAR_OPERATORS = mapOf(
            '<' to TokenKind.LESS,
            '>' to TokenKind.GREATER,
            '!' to TokenKind.NOT,
            '?' to TokenKind.QUESTION,
            ':' to TokenKind.COLON,
            '(' to TokenKind.LEFT_PAREN,
            ')' to TokenKind.RIGHT_PAREN,
            ',' to TokenKind.COMMA,
            '.' to TokenKind.DOT,
        )
    }
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun Char.isAsciiLetterOrDigit(): Boolean = isAsciiDigit() || isAsciiLetter()

/** Recursive descent over the token list. The grammar is `schema/guard-expr.ebnf`. */
private class Parser(private val tokens: List<Token>) {
    private var index = 0
    private var nodes = 0
    private var nesting = 0

    fun parseAll(): GuardNode {
        val root = parseExpression()
        val t = peek()
        if (t.kind != TokenKind.END) fail(t, "Unexpected ${t.describe()}. Expected an operator or the end of the expression.")
        return root
    }

    // Every nested expression and every "!" passes through here or parseNot, so the nesting
    // counter bounds the recursion depth of the parser, also for redundant parentheses.
    private fun parseExpression(): GuardNode {
        nesting++
        if (nesting > MAX_NESTING) fail(peek(), "The expression is nested too deeply.")
        val result = parseTernary()
        nesting--
        return result
    }

    private fun parseTernary(): GuardNode {
        val condition = parseOr()
        if (peek().kind != TokenKind.QUESTION) return condition
        val question = advance()
        val ifTrue = parseExpression()
        expect(TokenKind.COLON, "\":\"", " A ternary is written condition ? a : b.")
        val ifFalse = parseExpression()
        return add(Ternary(condition, ifTrue, ifFalse, question.position))
    }

    private fun parseOr(): GuardNode {
        var left = parseAnd()
        while (peek().kind == TokenKind.OR) {
            val op = advance()
            val right = parseAnd()
            left = add(Binary(GuardOperator.OR, left, right, op.position))
        }
        return left
    }

    private fun parseAnd(): GuardNode {
        var left = parseNot()
        while (peek().kind == TokenKind.AND) {
            val op = advance()
            val right = parseNot()
            left = add(Binary(GuardOperator.AND, left, right, op.position))
        }
        return left
    }

    private fun parseNot(): GuardNode {
        if (peek().kind != TokenKind.NOT) return parseComparison()
        val bang = advance()
        nesting++
        if (nesting > MAX_NESTING) fail(bang, "The expression is nested too deeply.")
        val operand = parseNot()
        nesting--
        return add(Not(operand, bang.position))
    }

    private fun parseComparison(): GuardNode {
        val left = parsePrimary()
        val operator = COMPARISONS[peek().kind] ?: return left
        val op = advance()
        val right = parsePrimary()
        val next = peek()
        if (COMPARISONS.containsKey(next.kind)) {
            fail(next, "Comparisons cannot be chained. Join them with && instead.")
        }
        return add(Binary(operator, left, right, op.position))
    }

    private fun parsePrimary(): GuardNode {
        val t = peek()
        return when (t.kind) {
            TokenKind.LEFT_PAREN -> {
                advance()
                val inner = parseExpression()
                expect(TokenKind.RIGHT_PAREN, "\")\"")
                inner
            }
            TokenKind.NUMBER -> add(NumberLiteral(advance().number, t.text, t.position))
            TokenKind.DURATION -> add(DurationLiteral(advance().duration, t.text, t.position))
            TokenKind.STRING -> add(StringLiteral(advance().string, t.position))
            TokenKind.IDENTIFIER -> parseName()
            TokenKind.END -> fail(t, "The expression ends too early. Expected a value.")
            else -> fail(t, "Unexpected ${t.describe()}. Expected a value.")
        }
    }

    private fun parseName(): GuardNode {
        val t = peek()
        val name = t.text
        val followedByParen = tokens.getOrNull(index + 1)?.kind == TokenKind.LEFT_PAREN
        return when {
            name == "true" || name == "false" -> add(BooleanLiteral(advance().text == "true", t.position))
            name == FieldScope.EVENT.keyword || name == FieldScope.CTX.keyword -> parseFieldRef()
            name == BASELINE && followedByParen -> parseBaseline()
            followedByParen -> parseCall()
            ENUM_CONSTANT.matches(name) -> add(EnumLiteral(advance().text, t.position))
            TYPE_NAME.matches(name) -> fail(t, "An event type such as \"$name\" is allowed only as the first argument of seen or count.")
            else -> fail(t, "Unknown name \"$name\". Use event.<field>, ctx.<field>, a constant in upper case or a guard function.")
        }
    }

    private fun parseFieldRef(): GuardNode {
        val scopeToken = advance()
        val scope = if (scopeToken.text == FieldScope.EVENT.keyword) FieldScope.EVENT else FieldScope.CTX
        val path = mutableListOf<String>()
        do {
            expect(TokenKind.DOT, "\".\"", " Write ${scope.keyword}.<field>.")
            val field = peek()
            if (field.kind != TokenKind.IDENTIFIER || !FIELD_NAME.matches(field.text)) {
                fail(field, "Expected a field name in lower snake case after \"${scope.keyword}.\".")
            }
            path += advance().text
        } while (peek().kind == TokenKind.DOT)
        if (peek().kind == TokenKind.LEFT_PAREN) fail(peek(), "A field cannot be called. Only the guard functions can be called.")
        return add(FieldRef(scope, path, scopeToken.position))
    }

    private fun parseCall(): GuardNode {
        val nameToken = advance()
        val function = FUNCTIONS[nameToken.text]
            ?: fail(nameToken, "Unknown function \"${nameToken.text}\". Only the guard functions are allowed.")
        advance() // "("
        val hint = " The function is ${function.signature}."
        val arguments = mutableListOf<GuardNode>()
        when (function) {
            GuardFunction.SEEN -> {
                arguments += typeArgument(function)
                if (peek().kind == TokenKind.COMMA) {
                    advance()
                    arguments += durationArgument(function)
                }
            }
            GuardFunction.COUNT -> {
                arguments += typeArgument(function)
                expect(TokenKind.COMMA, "\",\"", hint)
                arguments += durationArgument(function)
            }
            GuardFunction.HOME_PLMN -> {
                val t = peek()
                if (t.kind != TokenKind.IDENTIFIER || (t.text != FieldScope.EVENT.keyword && t.text != FieldScope.CTX.keyword)) {
                    fail(t, "Expected a tower field, for example event.cell.$hint")
                }
                arguments += parseFieldRef()
            }
            GuardFunction.RECENT_LONG_DISCONNECT ->
                arguments += wholeNumberArgument(function, GuardExpr.MAX_DURATION.inWholeMinutes)
            GuardFunction.SELF_INDUCED_NET_TYPE_CHANGE ->
                arguments += wholeNumberArgument(function, GuardExpr.MAX_DURATION.inWholeSeconds)
            GuardFunction.HOME_NETWORK, GuardFunction.ROAMING, GuardFunction.TWO_G_NORMAL_HERE,
            GuardFunction.FAMILIAR_AREA, GuardFunction.ATTACH_WINDOW, GuardFunction.SECURITY_STATE,
            -> Unit
            GuardFunction.BASELINE_TAIL, GuardFunction.BASELINE_RATIO ->
                error("The baseline functions are parsed by parseBaseline.")
        }
        expect(TokenKind.RIGHT_PAREN, "\")\"", hint)
        return add(Call(function, arguments, nameToken.position))
    }

    private fun parseBaseline(): GuardNode {
        val nameToken = advance()
        advance() // "("
        val hint = " Write baseline(metric).tail(x) or baseline(metric).ratio(x)."
        val metricToken = peek()
        if (metricToken.kind != TokenKind.IDENTIFIER || !FIELD_NAME.matches(metricToken.text)) {
            fail(metricToken, "Expected a metric name in lower snake case.$hint")
        }
        val metric = add(MetricRef(advance().text, metricToken.position))
        expect(TokenKind.RIGHT_PAREN, "\")\"", hint)
        expect(TokenKind.DOT, "\".\"", hint)
        val operation = peek()
        val function = when {
            operation.kind == TokenKind.IDENTIFIER && operation.text == "tail" -> GuardFunction.BASELINE_TAIL
            operation.kind == TokenKind.IDENTIFIER && operation.text == "ratio" -> GuardFunction.BASELINE_RATIO
            else -> fail(operation, "Expected tail or ratio.$hint")
        }
        advance()
        expect(TokenKind.LEFT_PAREN, "\"(\"", hint)
        val value = peek()
        val argument = when {
            value.kind == TokenKind.NUMBER -> add(NumberLiteral(advance().number, value.text, value.position))
            value.kind == TokenKind.IDENTIFIER &&
                (value.text == FieldScope.EVENT.keyword || value.text == FieldScope.CTX.keyword) -> parseFieldRef()
            else -> fail(value, "Expected a number or a field as the value.$hint")
        }
        expect(TokenKind.RIGHT_PAREN, "\")\"", hint)
        return add(Call(function, listOf(metric, argument), nameToken.position))
    }

    private fun typeArgument(function: GuardFunction): GuardNode {
        val t = peek()
        if (t.kind != TokenKind.IDENTIFIER || !TYPE_NAME.matches(t.text)) {
            fail(t, "Expected an event type name such as IdentityRequested. The function is ${function.signature}.")
        }
        return add(TypeRef(advance().text, t.position))
    }

    private fun durationArgument(function: GuardFunction): GuardNode {
        val t = peek()
        if (t.kind != TokenKind.DURATION) {
            fail(t, "Expected a duration such as 10m. The function is ${function.signature}.")
        }
        return add(DurationLiteral(advance().duration, t.text, t.position))
    }

    private fun wholeNumberArgument(function: GuardFunction, max: Long): GuardNode {
        val t = peek()
        val amount = if (t.kind == TokenKind.NUMBER) t.text.toLongOrNull() else null
        if (amount == null || amount < 1 || amount > max) {
            fail(t, "Expected a whole number from 1 to $max. The function is ${function.signature}.")
        }
        return add(NumberLiteral(advance().number, t.text, t.position))
    }

    private fun add(node: GuardNode): GuardNode {
        nodes++
        if (nodes > GuardExpr.MAX_NODES) {
            throw GuardExprException(node.position, "The expression has more than ${GuardExpr.MAX_NODES} nodes.")
        }
        return node
    }

    private fun peek(): Token = tokens[index]

    // The END token is last and is never consumed, so index stays inside the list.
    private fun advance(): Token {
        val t = tokens[index]
        if (t.kind != TokenKind.END) index++
        return t
    }

    private fun expect(kind: TokenKind, what: String, hint: String = "") {
        val t = peek()
        if (t.kind != kind) fail(t, "Expected $what but found ${t.describe()}.$hint")
        advance()
    }

    private fun fail(token: Token, detail: String): Nothing = throw GuardExprException(token.position, detail)

    private companion object {
        const val MAX_NESTING = 64
        const val BASELINE = "baseline"
        val ENUM_CONSTANT = Regex("^[A-Z][A-Z0-9_]*$")
        val TYPE_NAME = Regex("^[A-Z][A-Za-z0-9]*[a-z][A-Za-z0-9]*$")
        val FIELD_NAME = Regex("^[a-z][a-z0-9_]*$")
        val FUNCTIONS: Map<String, GuardFunction> = mapOf(
            "seen" to GuardFunction.SEEN,
            "count" to GuardFunction.COUNT,
            "homePlmn" to GuardFunction.HOME_PLMN,
            "homeNetwork" to GuardFunction.HOME_NETWORK,
            "roaming" to GuardFunction.ROAMING,
            "recentLongDisconnect" to GuardFunction.RECENT_LONG_DISCONNECT,
            "twoGNormalHere" to GuardFunction.TWO_G_NORMAL_HERE,
            "familiarArea" to GuardFunction.FAMILIAR_AREA,
            "attachWindow" to GuardFunction.ATTACH_WINDOW,
            "securityState" to GuardFunction.SECURITY_STATE,
            "selfInducedNetTypeChange" to GuardFunction.SELF_INDUCED_NET_TYPE_CHANGE,
        )
        val COMPARISONS: Map<TokenKind, GuardOperator> = mapOf(
            TokenKind.EQUAL to GuardOperator.EQUAL,
            TokenKind.NOT_EQUAL to GuardOperator.NOT_EQUAL,
            TokenKind.LESS to GuardOperator.LESS,
            TokenKind.LESS_OR_EQUAL to GuardOperator.LESS_OR_EQUAL,
            TokenKind.GREATER to GuardOperator.GREATER,
            TokenKind.GREATER_OR_EQUAL to GuardOperator.GREATER_OR_EQUAL,
        )
    }
}
