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
import io.swagger.v3.oas.annotations.Hidden
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.random.Random

@RestController
@RequestMapping("/api/demo")
@Profile("dev", "demo")
@Hidden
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
                    passwordHash = requireNotNull(passwordEncoder.encode("demo")),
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
        
        // Normal Transactions (approx 40)
        for (i in 1..40) {
            val daysAgo = random.nextLong(0, 14) // Last 14 days
            val (mName, cName) = merchants.random(random)
            
            // Integer cents keep demo money exact while producing values from RM 5.00 to RM 150.00.
            val amount = BigDecimal.valueOf(random.nextLong(500, 15_001), 2).setScale(4)
            
            transactionRepository.save(
                Transaction(
                    userId = user.id!!,
                    amount = amount,
                    currency = "MYR",
                    amountMyr = amount,
                    fxRate = BigDecimal("1.000000"),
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
                amount = BigDecimal("2500.0000"),
                currency = "MYR",
                amountMyr = BigDecimal("2500.0000"),
                fxRate = BigDecimal("1.000000"),
                merchantId = merchantMap["Shopee"]?.id,
                categoryId = categoryMap["Shopping"]?.id,
                description = "Shopee - Unusually Large Purchase",
                occurredAt = now.minus(1, ChronoUnit.DAYS)
            )
        )

        transactionRepository.save(
            Transaction(
                userId = user.id!!,
                amount = BigDecimal("850.0000"),
                currency = "MYR",
                amountMyr = BigDecimal("850.0000"),
                fxRate = BigDecimal("1.000000"),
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
