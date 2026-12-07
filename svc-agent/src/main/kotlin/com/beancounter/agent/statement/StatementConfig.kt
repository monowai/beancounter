package com.beancounter.agent.statement

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.vision.DeepSeekVision
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Reads and classifies statements with the vision model the screenshot reader uses: a text
 * layer as text, a scan as page images.
 */
@Configuration
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
class StatementConfig {
    @Bean
    fun statementModel(vision: DeepSeekVision): StatementModel =
        StatementModel { instruction, document ->
            when (document) {
                is StatementDocument.Text -> vision.ask(instruction, document.text)
                is StatementDocument.Pages -> vision.ask(instruction, document.pages)
            }
        }

    @Bean
    fun statementReader(model: StatementModel): StatementReader = StatementReader(model)

    @Bean
    fun statementClassifier(model: StatementModel): StatementClassifier = StatementClassifier(model)
}