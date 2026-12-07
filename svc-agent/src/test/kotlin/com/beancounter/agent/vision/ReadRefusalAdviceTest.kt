package com.beancounter.agent.vision

import com.beancounter.common.exception.GlobalExceptionHandler
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** A refused read reaches the client with its code, beside jar-common's catch-all advice. */
class ReadRefusalAdviceTest {
    @RestController
    class Refusing {
        @GetMapping("/refused")
        fun refused(): String =
            throw ReadRefusal(HttpStatus.BAD_GATEWAY, ReadGate.VISION_REFUSED, "The reader is not set up")
    }

    @Test
    fun `should answer a refused read with its code, not the default error body`() {
        MockMvcBuilders
            .standaloneSetup(Refusing())
            .setControllerAdvice(GlobalExceptionHandler(), ReadRefusalAdvice())
            .build()
            .perform(get("/refused"))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value(ReadGate.VISION_REFUSED))
            .andExpect(jsonPath("$.message").value("The reader is not set up"))
    }
}