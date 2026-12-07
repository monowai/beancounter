package com.beancounter.agent.statement

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.screenshot.DeepSeekVision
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
    fun statementReader(vision: DeepSeekVision): StatementReader = StatementReader(model(vision))

    @Bean
    fun statementClassifier(vision: DeepSeekVision): StatementClassifier = StatementClassifier(model(vision))

    private fun model(vision: DeepSeekVision) =
        StatementModel { instruction, document ->
            when (document) {
                is StatementDocument.Text -> vision.ask(instruction, text = document.text)
                is StatementDocument.Pages -> vision.ask(instruction, images = document.pages)
            }
        }
}