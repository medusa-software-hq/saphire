package software.medusa.saphire.backend.agent

import java.math.BigDecimal
import java.math.MathContext

private const val maxExpressionLength = 1_000

private const val maxExponent = 1_000

/**
 * Evaluates arithmetic in decimal, to 34 significant digits, so `0.1 + 0.2` is `0.3`: numbers,
 * `+ - * / %`, `^` to a whole power, unary minus and parentheses.
 */
object Calculator {
  private val context = MathContext.DECIMAL128

  fun evaluate(expression: String): String {
    if (expression.length > maxExpressionLength) throw ToolException("The expression is too long")
    val parser = Parser(expression)
    val result = parser.parse()
    return result.round(context).stripTrailingZeros().toPlainString()
  }

  private class Parser(private val text: String) {
    private var position = 0

    fun parse(): BigDecimal {
      val value = sum()
      skipSpaces()
      if (position < text.length) fail("Unexpected `${text[position]}`")
      return value
    }

    // sum := product (('+' | '-') product)*
    private fun sum(): BigDecimal {
      var value = product()
      while (true) {
        value =
            when {
              eat('+') -> value.add(product(), context)
              eat('-') -> value.subtract(product(), context)
              else -> return value
            }
      }
    }

    // product := power (('*' | '/' | '%') power)*
    private fun product(): BigDecimal {
      var value = power()
      while (true) {
        value =
            when {
              eat('*') -> value.multiply(power(), context)
              eat('/') -> value.divide(nonZero(power()), context)
              eat('%') -> value.remainder(nonZero(power()), context)
              else -> return value
            }
      }
    }

    // power := unary ('^' power)?, so 2 ^ 3 ^ 2 is 2 ^ 9
    private fun power(): BigDecimal {
      val base = unary()
      if (!eat('^')) return base

      val exponent = power()
      val whole =
          try {
            exponent.intValueExact()
          } catch (_: ArithmeticException) {
            fail("A power must be a whole number")
          }
      if (whole !in -maxExponent..maxExponent) fail("The power is too large")
      if (whole < 0) return BigDecimal.ONE.divide(nonZero(base).pow(-whole, context), context)
      return base.pow(whole, context)
    }

    // unary := '-' unary | '+' unary | atom
    private fun unary(): BigDecimal =
        when {
          eat('-') -> unary().negate()
          eat('+') -> unary()
          else -> atom()
        }

    // atom := number | '(' sum ')'
    private fun atom(): BigDecimal {
      if (eat('(')) {
        val value = sum()
        if (!eat(')')) fail("A `)` is missing")
        return value
      }

      skipSpaces()
      val start = position
      while (position < text.length && (text[position].isDigit() || text[position] == '.')) {
        position++
      }
      if (start == position) {
        fail(
            if (position < text.length) "Unexpected `${text[position]}`" else "A number is missing"
        )
      }

      return text.substring(start, position).toBigDecimalOrNull()
          ?: fail("`${text.substring(start, position)}` isn't a number")
    }

    private fun nonZero(value: BigDecimal): BigDecimal {
      if (value.signum() == 0) fail("Division by zero")
      return value
    }

    private fun eat(char: Char): Boolean {
      skipSpaces()
      if (position < text.length && text[position] == char) {
        position++
        return true
      }
      return false
    }

    private fun skipSpaces() {
      while (position < text.length && text[position].isWhitespace()) position++
    }

    private fun fail(message: String): Nothing = throw ToolException(message)
  }
}
