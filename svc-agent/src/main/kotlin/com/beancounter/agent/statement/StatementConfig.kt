package com.beancounter.agent.statement

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.vision.DeepSeekVision
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Reads and classifies statements with the vision model the screenshot reader uses: a page
 * with text as text, a scanned page as its image.
 */
@Configuration
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
class StatementConfig {
    @Bean
    fun statementModel(vision: DeepSeekVision): StatementModel =
        StatementModel { instruction, page ->
            when (page) {
                is StatementPage.Text -> vision.ask(instruction, page.text)
                is StatementPage.Image -> vision.ask(instruction, listOf(page.image))
            }
        }

    @Bean
    fun statementReader(model: StatementModel): StatementReader = StatementReader(model)

    @Bean
    fun statementClassifier(model: StatementModel): StatementClassifier = StatementClassifier(model)
}