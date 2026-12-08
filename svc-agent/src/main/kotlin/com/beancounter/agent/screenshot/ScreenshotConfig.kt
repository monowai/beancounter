package com.beancounter.agent.screenshot

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.vision.DeepSeekVision
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Wires the screenshot reader to the vision model. */
@Configuration
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
class ScreenshotConfig {
    @Bean
    fun screenshotReader(vision: DeepSeekVision): ScreenshotReader = ScreenshotReader(vision)
}