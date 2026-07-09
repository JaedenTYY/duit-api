package com.duit.demo

import com.duit.category.CategoryRepository
import com.duit.merchant.MerchantRepository
import com.duit.transaction.TransactionRepository
import com.duit.user.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class DemoSeedControllerProfileTest {

    private val contextRunner = ApplicationContextRunner()
        .withUserConfiguration(DemoSeedController::class.java)
        .withBean(UserRepository::class.java, { Mockito.mock(UserRepository::class.java) })
        .withBean(CategoryRepository::class.java, { Mockito.mock(CategoryRepository::class.java) })
        .withBean(MerchantRepository::class.java, { Mockito.mock(MerchantRepository::class.java) })
        .withBean(TransactionRepository::class.java, { Mockito.mock(TransactionRepository::class.java) })

    @Test
    fun `DemoSeedController is registered in dev profile`() {
        contextRunner
            .withPropertyValues("spring.profiles.active=dev")
            .run { context ->
                assertThat(context).hasSingleBean(DemoSeedController::class.java)
            }
    }

    @Test
    fun `DemoSeedController is registered in demo profile`() {
        contextRunner
            .withPropertyValues("spring.profiles.active=demo")
            .run { context ->
                assertThat(context).hasSingleBean(DemoSeedController::class.java)
            }
    }

    @Test
    fun `DemoSeedController is NOT registered in prod profile`() {
        contextRunner
            .withPropertyValues("spring.profiles.active=prod")
            .run { context ->
                assertThat(context).doesNotHaveBean(DemoSeedController::class.java)
            }
    }

    @Test
    fun `DemoSeedController is NOT registered by default if no profile is set`() {
        contextRunner.run { context ->
            assertThat(context).doesNotHaveBean(DemoSeedController::class.java)
        }
    }
}
