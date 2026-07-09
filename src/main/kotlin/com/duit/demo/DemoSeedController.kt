package com.duit.demo

import com.duit.category.Category
import com.duit.category.CategoryRepository
import com.duit.merchant.Merchant
import com.duit.merchant.MerchantRepository
import com.duit.transaction.Transaction
import com.duit.transaction.TransactionRepository
import com.duit.user.User
import com.duit.user.UserRepository
import kotlinx.coroutines.flow.toList
import org.springframework.context.annotation.Profile
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.random.Random

@RestController
@RequestMapping("/api/demo")
@Profile("dev", "demo")
class DemoSeedController(
    private val userRepository: UserRepository,
    private val categoryRepository: CategoryRepository,
    private val merchantRepository: MerchantRepository,
    private val transactionRepository: TransactionRepository
) {
    private val passwordEncoder = BCryptPasswordEncoder(12)

    @PostMapping("/seed")
    suspend fun seed(): Map<String, String> {
        val email = "demo@duit.app"
        
        // 1. Setup User
        var user = userRepository.findByEmail(email)
        if (user == null) {
            user = userRepository.save(
                User(
                    email = email,
                    passwordHash = passwordEncoder.encode("demo"),
                    fullName = "Demo User"
                )
            )
        } else {
            // Clean up existing transactions for repeatable seed
            val existingTx = transactionRepository.findByUserIdFirstPage(user.id!!, 1000).toList()
            existingTx.forEach { transactionRepository.delete(it) }
        }

        // 2. Setup Categories
        val catNames = listOf("Food & Dining", "Transport", "Groceries", "Bills & Utilities", "Shopping", "Entertainment", "Income")
        val categoryMap = mutableMapOf<String, Category>()
        
        for (name in catNames) {
            var cat = categoryRepository.findByName(name)
            if (cat == null) {
                cat = categoryRepository.save(
                    Category(
                        name = name,
                        icon = getIconFor(name),
                        color = getColorFor(name)
                    )
                )
            }
            categoryMap[name] = cat
        }

        // 3. Setup Merchants
        val merchants = listOf(
            Pair("ZUS Coffee", "Food & Dining"),
            Pair("Tealive", "Food & Dining"),
            Pair("Grab", "Transport"),
            Pair("Shopee", "Shopping"),
            Pair("99 Speedmart", "Groceries"),
            Pair("TNB", "Bills & Utilities"),
            Pair("Touch 'n Go", "Transport"),
            Pair("McDonald’s", "Food & Dining"),
            Pair("AirAsia", "Transport")
        )
        
        val merchantMap = mutableMapOf<String, Merchant>()
        for ((mName, cName) in merchants) {
            var merchant = merchantRepository.findByCanonical(mName.lowercase())
            if (merchant == null) {
                merchant = merchantRepository.save(
                    Merchant(
                        name = mName,
                        canonical = mName.lowercase(),
                        categoryId = categoryMap[cName]?.id
                    )
                )
            }
            merchantMap[mName] = merchant
        }

        // 4. Generate Transactions
        val now = Instant.now()
        val random = Random(42) // Seed for consistency
        
        // Income
        transactionRepository.save(
            Transaction(
                userId = user.id!!,
                amount = BigDecimal("5000.00"),
                currency = "MYR",
                amountMyr = BigDecimal("5000.00"),
                fxRate = BigDecimal.ONE,
                merchantId = null,
                categoryId = categoryMap["Income"]?.id,
                description = "Monthly Salary",
                occurredAt = now.minus(5, ChronoUnit.DAYS)
            )
        )

        // Normal Transactions (approx 40)
        for (i in 1..40) {
            val daysAgo = random.nextLong(0, 14) // Last 14 days
            val (mName, cName) = merchants.random(random)
            
            // Random amount between 5.0 and 150.0
            val amountValue = 5.0 + random.nextDouble() * 145.0
            val amount = BigDecimal(amountValue).setScale(2, RoundingMode.HALF_UP)
            
            transactionRepository.save(
                Transaction(
                    userId = user.id!!,
                    amount = amount.negate(),
                    currency = "MYR",
                    amountMyr = amount.negate(),
                    fxRate = BigDecimal.ONE,
                    merchantId = merchantMap[mName]?.id,
                    categoryId = categoryMap[cName]?.id,
                    description = mName,
                    occurredAt = now.minus(daysAgo, ChronoUnit.DAYS).minus(random.nextLong(0, 24), ChronoUnit.HOURS)
                )
            )
        }

        // 5. Anomalies
        transactionRepository.save(
            Transaction(
                userId = user.id!!,
                amount = BigDecimal("-2500.00"),
                currency = "MYR",
                amountMyr = BigDecimal("-2500.00"),
                fxRate = BigDecimal.ONE,
                merchantId = merchantMap["Shopee"]?.id,
                categoryId = categoryMap["Shopping"]?.id,
                description = "Shopee - Unusually Large Purchase",
                occurredAt = now.minus(1, ChronoUnit.DAYS)
            )
        )

        transactionRepository.save(
            Transaction(
                userId = user.id!!,
                amount = BigDecimal("-850.00"),
                currency = "MYR",
                amountMyr = BigDecimal("-850.00"),
                fxRate = BigDecimal.ONE,
                merchantId = merchantMap["TNB"]?.id,
                categoryId = categoryMap["Bills & Utilities"]?.id,
                description = "TNB - High Electricity Bill",
                occurredAt = now.minus(3, ChronoUnit.DAYS)
            )
        )

        return mapOf(
            "status" to "success",
            "message" to "Demo data seeded successfully for demo@duit.app"
        )
    }

    private fun getIconFor(name: String): String {
        return when (name) {
            "Food & Dining" -> "🍽️"
            "Transport" -> "🚗"
            "Groceries" -> "🛒"
            "Bills & Utilities" -> "💡"
            "Shopping" -> "🛍️"
            "Entertainment" -> "🎬"
            "Income" -> "💰"
            else -> "📦"
        }
    }

    private fun getColorFor(name: String): String {
        return when (name) {
            "Food & Dining" -> "#ef4444"
            "Transport" -> "#3b82f6"
            "Groceries" -> "#10b981"
            "Bills & Utilities" -> "#f59e0b"
            "Shopping" -> "#ec4899"
            "Entertainment" -> "#8b5cf6"
            "Income" -> "#22c55e"
            else -> "#64748b"
        }
    }
}
