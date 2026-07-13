package com.pennywiseai.tracker.data.repository

import com.pennywiseai.tracker.data.database.entity.TransactionType
import com.pennywiseai.tracker.data.model.CategorySpending
import com.pennywiseai.tracker.data.model.ChatContext
import com.pennywiseai.tracker.data.model.MonthSummary
import com.pennywiseai.tracker.data.model.QuickStats
import com.pennywiseai.tracker.data.model.SubscriptionSummary
import com.pennywiseai.tracker.data.model.TransactionSummary
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Guards the privacy invariant that raw sms_body content never reaches the
 * on-device LLM: the system prompt is built exclusively from [ChatContext]
 * aggregates plus a currency code, and no ChatContext model is capable of
 * carrying an SMS body.
 */
class LlmSystemPromptPrivacyTest {

    private fun sampleContext() = ChatContext(
        currentDate = LocalDate.of(2026, 7, 13),
        monthSummary = MonthSummary(
            totalIncome = BigDecimal("125000.00"),
            totalExpense = BigDecimal("48000.00"),
            transactionCount = 42,
            daysInMonth = 31,
            currentDay = 13
        ),
        recentTransactions = listOf(
            TransactionSummary(
                merchantName = "Keells Super",
                amount = BigDecimal("4500.00"),
                category = "Groceries",
                daysAgo = 1,
                dateTime = LocalDateTime.of(2026, 7, 12, 18, 5),
                transactionType = TransactionType.EXPENSE
            )
        ),
        activeSubscriptions = listOf(
            SubscriptionSummary("Netflix", BigDecimal("1900.00"), nextPaymentDays = 5)
        ),
        topCategories = listOf(
            CategorySpending("Groceries", BigDecimal("18000.00"), 37.5f, 12)
        ),
        quickStats = QuickStats(
            avgDailySpending = BigDecimal("3690.00"),
            largestExpenseThisMonth = null,
            mostFrequentMerchant = "Keells Super",
            mostFrequentMerchantCount = 12
        )
    )

    @Test
    fun systemPromptIsBuiltOnlyFromAggregatedFields() {
        val prompt = LlmRepository.buildSystemPromptText(sampleContext(), "LKR")

        // Aggregated data is present…
        assertTrue(prompt.contains("Keells Super"))
        assertTrue(prompt.contains("Groceries"))

        // …and nothing SMS-shaped is. The only data inputs are ChatContext and
        // the currency code, neither of which carries message text.
        assertFalse(prompt.contains("sms", ignoreCase = true))
    }

    @Test
    fun chatContextModelsCannotCarryRawSmsBodies() {
        // Structural guard: if a field capable of holding raw SMS text is ever
        // added to ChatContext (or any model reachable from it), this fails and
        // forces a deliberate review of what gets sent to the LLM.
        val forbidden = Regex("sms|body|raw|message", RegexOption.IGNORE_CASE)
        val visited = mutableSetOf<Class<*>>()

        fun classesOf(type: Type): List<Class<*>> = when (type) {
            is Class<*> -> listOf(type)
            is ParameterizedType ->
                classesOf(type.rawType) + type.actualTypeArguments.flatMap { classesOf(it) }
            else -> emptyList()
        }

        fun inspect(clazz: Class<*>) {
            if (!clazz.name.startsWith("com.pennywiseai") || !visited.add(clazz)) return
            for (field in clazz.declaredFields) {
                if (field.isSynthetic) continue
                assertFalse(
                    "${clazz.simpleName}.${field.name} looks like it could carry raw SMS content",
                    forbidden.containsMatchIn(field.name)
                )
                classesOf(field.genericType).forEach { inspect(it) }
            }
        }

        inspect(ChatContext::class.java)
        assertTrue("expected to traverse the ChatContext model graph", visited.size >= 6)
    }
}
