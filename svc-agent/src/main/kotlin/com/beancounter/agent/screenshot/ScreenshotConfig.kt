package com.beancounter.agent.screenshot

import com.beancounter.agent.AgentModelTiers
import com.beancounter.agent.AgentProvider
import com.beancounter.agent.DeepSeekConnection
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.time.Duration

/**
 * Wires the vision model to the DeepSeek endpoint the agent already uses, asking for the
 * vision tier's model, and the screenshot reader to it.
 */
@Configuration
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
class ScreenshotConfig {
    @Bean
    fun deepSeekVision(
        connection: DeepSeekConnection,
        tiers: AgentModelTiers
    ): DeepSeekVision {
        val factory =
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(CONNECT_TIMEOUT)
                setReadTimeout(READ_TIMEOUT)
            }
        val http =
            RestClient
                .builder()
                .baseUrl(connection.baseUrl)
                .requestFactory(factory)
                .build()
        return DeepSeekVision(http, connection.apiKey, tiers.vision)
    }

    @Bean
    fun screenshotReader(vision: DeepSeekVision): ScreenshotReader = ScreenshotReader(vision)

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val READ_TIMEOUT: Duration = Duration.ofSeconds(90)
    }
}