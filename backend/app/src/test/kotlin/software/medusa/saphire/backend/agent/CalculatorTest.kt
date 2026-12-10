package software.medusa.saphire.backend.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CalculatorTest {
  @Test
  fun `calculates in decimal`() {
    assertEquals("0.3", Calculator.evaluate("0.1 + 0.2"))
    assertEquals("31.5", Calculator.evaluate("(1.5 + 2) * 3 ^ 2"))
    assertEquals("512", Calculator.evaluate("2 ^ 3 ^ 2"))
    assertEquals("-1", Calculator.evaluate("-(3 - 2)"))
    assertEquals("1", Calculator.evaluate("7 % 3"))
    assertEquals("0.25", Calculator.evaluate("2 ^ -2"))
    assertEquals("0.3333333333333333333333333333333333", Calculator.evaluate("1 / 3"))
  }

  @Test
  fun `refuses what it can't calculate`() {
    for (expression in listOf("1 / 0", "2 ^ 0.5", "1 +", "(1", "x", "1 2")) {
      assertFailsWith<ToolException>(expression) { Calculator.evaluate(expression) }
    }
  }
}
