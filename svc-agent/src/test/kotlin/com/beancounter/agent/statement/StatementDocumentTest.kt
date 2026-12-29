package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import javax.imageio.ImageIO

private val PNG = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 2)

class StatementDocumentTest {
    private fun textOf(page: StatementPage) = (page as StatementPage.Text).text

    @Test
    fun `should read the first page, and each page with transactions, as its own text`() {
        val document =
            checkNotNull(
                StatementDocument.of(
                    statementPdf(
                        listOf(
                            "CREDIT CARDS STATEMENT OF ACCOUNT",
                            "02 JAN SHOP A 12.50",
                            "REWARD POINTS 4119 0 0 0",
                            "03 JAN SHOP B 7.25"
                        )
                    )
                )
            )

        assertThat(document.pages.map { textOf(it).trim() })
            .containsExactly("CREDIT CARDS STATEMENT OF ACCOUNT", "02 JAN SHOP A 12.50", "03 JAN SHOP B 7.25")
    }

    @Test
    fun `should part a card carried over from the page before from the cards headed below it`() {
        val first = "VISA CARD NO.: 4000 1111 2222 3333\nPREVIOUS BALANCE 50.00\n02 JAN SHOP A 12.50"
        val second =
            "03 JAN CASHBACK 4.10 CR\nTOTAL: 58.40\nGOLD CARD NO.: 4000 1111 2222 4444\n04 JAN SHOP B 7.25\n" +
                "BLUE CARD NO.: 4000 1111 2222 5555\n05 JAN SHOP C 1.00"

        val document = checkNotNull(StatementDocument.of(statementPdf(listOf(first, second))))

        assertThat(document.pages.map { textOf(it).trim() }).containsExactly(
            "VISA CARD NO.: XXXX3333\nPREVIOUS BALANCE 50.00\n02 JAN SHOP A 12.50",
            "03 JAN CASHBACK 4.10 CR\nTOTAL: 58.40",
            "GOLD CARD NO.: XXXX4444\n04 JAN SHOP B 7.25\nBLUE CARD NO.: XXXX5555\n05 JAN SHOP C 1.00"
        )
    }

    @Test
    fun `should not part a page at a payment that names a card, with CR against its amount`() {
        val second = "03 JAN SHOP B 7.25\n04 JAN PAYMENT TO CARD NO.: 4000 1111 2222 4444 500.00CR\n05 JAN SHOP C 1.00"
        val document = checkNotNull(StatementDocument.of(statementPdf(listOf("02 JAN SHOP A 12.50", second))))

        assertThat(document.pages).hasSize(2)
    }

    @Test
    fun `should keep a page whole when nothing is carried over above its first card`() {
        val second = "STATEMENT OF ACCOUNT\nGOLD CARD NO.: 4000 1111 2222 4444\n04 JAN SHOP B 7.25"
        val document = checkNotNull(StatementDocument.of(statementPdf(listOf("02 JAN SHOP A 12.50", second))))

        assertThat(document.pages).hasSize(2)
    }

    @Test
    fun `should keep every page when none prints a transaction`() {
        val document =
            StatementDocument.of(
                statementPdf(listOf("STATEMENT OF ACCOUNT FOR JANUARY", "STATEMENT PAGE TWO OF TWO"))
            )

        assertThat(document?.pages).hasSize(2)
    }

    @Test
    fun `should give the model no name, address or full card number from a page of text`() {
        val page =
            """
            MR JOHN EXAMPLE
            123 SAMPLE STREET #05-67
            SINGAPORE 238888
            STATEMENT DATE 15 OCT 2026
            VISA PLATINUM 4111 2222 3333 4444
            02 OCT CORNER CAFE 12.50
            """.trimIndent()

        val text = textOf(checkNotNull(StatementDocument.of(statementPdf(listOf(page)))).pages.single())

        assertThat(text)
            .doesNotContain("JOHN", "EXAMPLE", "SAMPLE STREET", "238888", "4111")
            .contains("STATEMENT DATE 15 OCT 2026", "XXXX4444", "02 OCT CORNER CAFE 12.50")
    }

    @Test
    fun `should keep a bank account's number from the model, and beside its pages`() {
        val page = "ACCOUNT STATEMENT 012-345678-9\n02 JAN SHOP 12.50 87.50"

        val document =
            checkNotNull(StatementDocument.of(statementPdf(listOf(page)), kind = StatementKind.BANK))

        assertThat(document.printedNumbers).containsExactly("012-345678-9")
        assertThat(textOf(document.pages.single())).contains("XXXX6789").doesNotContain("345678")
    }

    @Test
    fun `should render a scanned statement, one image a page, with consent`() {
        val document = checkNotNull(StatementDocument.of(statementPdf(listOf(null, null)), consent = true))

        assertThat(document.pages).hasSize(2).allMatch { it is StatementPage.Image }
        val image = (document.pages.first() as StatementPage.Image).image
        assertThat(image.mediaType).isEqualTo("image/jpeg")
        assertThat(ImageIO.read(image.bytes.inputStream())).isNotNull
    }

    @Test
    fun `should take an image as one page, with consent`() {
        val document = checkNotNull(StatementDocument.of(PNG, consent = true))

        assertThat((document.pages.single() as StatementPage.Image).image.bytes).isEqualTo(PNG)
    }

    @Test
    fun `should make no image of a scan or a photo without consent`() {
        assertThatThrownBy { StatementDocument.of(PNG) }.isInstanceOf(ImageConsentRequiredException::class.java)
        assertThatThrownBy { StatementDocument.of(statementPdf(listOf(null))) }
            .isInstanceOf(ImageConsentRequiredException::class.java)
    }

    @Test
    fun `should know nothing else`() {
        assertThat(StatementDocument.of("PK\u0003\u0004 a word file".toByteArray())).isNull()
    }

    @Test
    fun `should refuse a scanned statement with more pages than it will render`() {
        val scan = statementPdf(List(StatementDocument.MAX_PAGES + 1) { null })

        assertThatThrownBy { StatementDocument.of(scan, consent = true) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("pages")
    }

    @Test
    fun `should refuse a statement that is password protected or broken`() {
        assertThatThrownBy { StatementDocument.of(statementPdf(listOf("SECRET"), protect = true)) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("password")
        assertThatThrownBy { StatementDocument.of("%PDF-1.7 truncated".toByteArray()) }
            .isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should keep a bank page whole at a line naming a card, with the lines printed under each transaction`() {
        val page = "02 JAN DEBIT CARD 12.50 87.50\nCARD NO 4000 1111 2222 3333\nCORNER CAFE\n03 JAN FEE 1.00 86.50"

        val document =
            checkNotNull(
                StatementDocument.of(statementPdf(listOf("02 JAN SHOP 1.00", page)), kind = StatementKind.BANK)
            )

        assertThat(document.pages).hasSize(2)
        assertThat(textOf(document.pages.last())).contains("CORNER CAFE", "XXXX3333").doesNotContain("4000")
    }
}