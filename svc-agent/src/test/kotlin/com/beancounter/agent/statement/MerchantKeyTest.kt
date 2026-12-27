package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** The same merchant gets the same key, whatever reference, phone number or country the bank prints beside it. */
class MerchantKeyTest {
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "TRANSIT 953257275|TRANSIT",
            "TRANSIT 948222330|TRANSIT",
            "STREAMER*P48693596D STREAMER.COM SE|STREAMER STREAMER.COM",
            "RIDE *TRIP 8005928996 CA|RIDE TRIP",
            "SOFTWARE CO 877-563-4078 CA|SOFTWARE CO",
            "  corner   cafe  |CORNER CAFE",
            "BURRITO BAR SG 3580|BURRITO BAR",
            "7-ELEVEN|7-ELEVEN",
            "PIZZERIA 1|PIZZERIA 1",
            "DELIVERY*FOOD APP|DELIVERY FOOD APP",
            "VIDEO PRIME*AB2CD3EF4 SHOP.COM/BILL WA|VIDEO PRIME SHOP.COM/BILL",
            "FARM SHOP - TP|FARM SHOP",
            "GROCER FINEST-100AM|GROCER",
            "Funds Trf - FAST PIB1234567890123456 John OTHR Transfer|FUNDS TRF FAST JOHN OTHR TRANSFER",
            "Funds Trf - FAST PIB1234567890123457 John & me OTHR Transfer|FUNDS TRF FAST JOHN ME OTHR TRANSFER",
            "FOOD HALL - 100AM|FOOD HALL"
        ]
    )
    fun `should key a merchant by its name alone`(
        description: String,
        key: String
    ) {
        assertThat(MerchantKey.of(description)).isEqualTo(key)
    }
}