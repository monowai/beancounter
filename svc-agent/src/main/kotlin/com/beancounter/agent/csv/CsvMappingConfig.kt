package com.beancounter.agent.csv

import com.beancounter.agent.AgentModelTiers
import com.beancounter.agent.AgentProvider
import com.beancounter.agent.DeepSeekConnection
import io.micrometer.observation.ObservationRegistry
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.deepseek.DeepSeekChatModel
import org.springframework.ai.deepseek.DeepSeekChatOptions
import org.springframework.ai.deepseek.api.DeepSeekApi
import org.springframework.ai.deepseek.api.ResponseFormat
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.retry.RetryPolicy
import org.springframework.core.retry.RetryTemplate
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.time.Duration

/**
 * Asks the fast (non-thinking) model tier on the DeepSeek endpoint the agent already uses, at
 * temperature 0 for a JSON reply. Its own model so a slow gateway is cut off at [READ_TIMEOUT]
 * with no retries: the caller can map the columns itself rather than wait.
 */
@Configuration
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
class CsvMappingConfig {
    @Bean
    fun csvMappingModel(
        connection: DeepSeekConnection,
        tiers: AgentModelTiers,
        observationRegistry: ObservationRegistry
    ): CsvMappingModel {
        val factory =
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(CONNECT_TIMEOUT)
                setReadTimeout(READ_TIMEOUT)
            }
        val api =
            DeepSeekApi
                .builder()
                .apiKey(connection.apiKey)
                .baseUrl(connection.baseUrl)
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build()
        val options =
            DeepSeekChatOptions
                .builder()
                .model(tiers.fast)
                .temperature(0.0)
                .maxTokens(connection.maxTokens)
                .responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build())
                .disableThinking()
                .build()
        val model =
            DeepSeekChatModel
                .builder()
                .deepSeekApi(api)
                .options(options)
                .retryTemplate(RetryTemplate(RetryPolicy.withMaxRetries(0)))
                .observationRegistry(observationRegistry)
                .build()
        return CsvMappingModel { system, user ->
            model
                .call(Prompt(listOf(SystemMessage(system), UserMessage(user))))
                .result
                ?.output
                ?.text
                .orEmpty()
        }
    }

    @Bean
    fun csvMappingSuggester(model: CsvMappingModel): CsvMappingSuggester = CsvMappingSuggester(model)

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val READ_TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}