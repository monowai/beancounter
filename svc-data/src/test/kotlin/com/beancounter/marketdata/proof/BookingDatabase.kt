package com.beancounter.marketdata.proof

import com.beancounter.common.config.QuotedSnakeCaseNamingStrategy
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Market
import com.beancounter.marketdata.assets.AssetCategoryConfig
import com.beancounter.marketdata.assets.AssetEntityListener
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.trn.TrnRepository
import jakarta.persistence.EntityManagerFactory
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.hibernate.SpringBeanContainer
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/** bc-data's trn queries over an in-memory database, without the rest of its Spring context. */
class BookingDatabase {
    private val factory: EntityManagerFactory =
        AnnotationConfigApplicationContext(BookingStore::class.java).getBean(EntityManagerFactory::class.java)
    private val entities = SharedEntityManagerCreator.createSharedEntityManager(factory)
    private val transaction = TransactionTemplate(JpaTransactionManager(factory))

    val trns: TrnRepository = JpaRepositoryFactory(entities).getRepository(TrnRepository::class.java)

    init {
        transaction.executeWithoutResult { CURRENCIES.forEach { entities.persist(Currency(it)) } }
    }

    fun keep(entity: Any) = entities.persist(entity)

    /** Runs [work] in one transaction and rolls it back, so each history starts from an empty database. */
    fun <T : Any> forgetting(work: () -> T): T =
        checkNotNull(
            transaction.execute {
                it.setRollbackOnly()
                work()
            }
        )

    companion object {
        private val CURRENCIES = listOf("USD", "NZD", "SGD", "GBP", "EUR", "JPY")
        private val EXCHANGES =
            mapOf("NYSE" to "USD", "NZX" to "NZD", "SGX" to "SGD", "LSE" to "GBP", "XETR" to "EUR", "TSE" to "JPY")

        /** An exchange deals in its own currency; the CASH and PRIVATE markets have none and are set up as USD. */
        fun market(
            code: String,
            currency: String = "USD"
        ): Market {
            check(EXCHANGES.getOrDefault(code, currency) == currency) { "$code does not deal in $currency" }
            return Market(code, currencyId = EXCHANGES.getOrDefault(code, "USD"))
        }

        fun exchange(code: String): Market = market(code, EXCHANGES.getOrDefault(code, "USD"))
    }
}

/** Not a `@Configuration`: bc-data's own component scan would take these beans into every Spring test. */
@Import(AssetEntityListener::class)
private class BookingStore {
    @Bean
    fun dataSource(): DataSource =
        SingleConnectionDataSource("jdbc:h2:mem:bookings;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", true)

    @Bean
    fun entityManagerFactory(
        dataSource: DataSource,
        beans: ConfigurableListableBeanFactory
    ) = LocalContainerEntityManagerFactoryBean().apply {
        setDataSource(dataSource)
        setPackagesToScan("com.beancounter.common.model", "com.beancounter.marketdata")
        jpaVendorAdapter = HibernateJpaVendorAdapter().apply { setGenerateDdl(true) }
        setJpaPropertyMap(
            mapOf(
                "hibernate.physical_naming_strategy" to QuotedSnakeCaseNamingStrategy::class.java.name,
                "hibernate.resource.beans.container" to SpringBeanContainer(beans)
            )
        )
    }

    @Bean
    fun marketService(): MarketService =
        mock(
            stubOnly = true
        ) { on { getMarket(any<String>()) } doAnswer { BookingDatabase.exchange(it.getArgument(0)) } }

    /** The categories bc-data is configured with. */
    @Bean
    fun assetCategoryConfig() =
        AssetCategoryConfig().apply {
            values =
                listOf(
                    AssetCategory("EQUITY", "Equity"),
                    AssetCategory(AssetCategory.CASH, "Cash"),
                    AssetCategory("ETF", "Exchange Traded Fund"),
                    AssetCategory(AssetCategory.MUTUAL_FUND, "Mutual Fund"),
                    AssetCategory(AssetCategory.RE, "Real Estate"),
                    AssetCategory(AssetCategory.ACCOUNT, "Bank Account"),
                    AssetCategory(AssetCategory.POLICY, "Retirement Fund")
                )
        }
}