package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import javax.imageio.ImageIO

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
        assertThat(document.sentWhole).isFalse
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
    fun `should render a scanned statement, one image a page, sent whole`() {
        val document = checkNotNull(StatementDocument.of(statementPdf(listOf(null, null))))

        assertThat(document.pages).hasSize(2).allMatch { it is StatementPage.Image }
        val image = (document.pages.first() as StatementPage.Image).image
        assertThat(image.mediaType).isEqualTo("image/jpeg")
        assertThat(ImageIO.read(image.bytes.inputStream())).isNotNull
        assertThat(document.sentWhole).isTrue
    }

    @Test
    fun `should take an image as one page, sent whole`() {
        val png = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 2)

        val document = checkNotNull(StatementDocument.of(png))

        assertThat((document.pages.single() as StatementPage.Image).image.bytes).isEqualTo(png)
        assertThat(document.sentWhole).isTrue
    }

    @Test
    fun `should know nothing else`() {
        assertThat(StatementDocument.of("PK\u0003\u0004 a word file".toByteArray())).isNull()
    }

    @Test
    fun `should refuse a scanned statement with more pages than it will render`() {
        val scan = statementPdf(List(StatementDocument.MAX_PAGES + 1) { null })

        assertThatThrownBy { StatementDocument.of(scan) }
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
}