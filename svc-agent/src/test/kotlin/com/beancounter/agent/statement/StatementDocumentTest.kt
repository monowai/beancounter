package com.beancounter.agent.statement

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** Statements are built here, page by page, so no real statement is ever a fixture. */
class StatementDocumentTest {
    private fun pdf(
        pages: List<String?>,
        protect: Boolean = false
    ): ByteArray =
        PDDocument().use { document ->
            pages.forEach { text -> page(document, text) }
            if (protect) {
                document.protect(StandardProtectionPolicy("owner", "user", AccessPermission()))
            }
            val out = ByteArrayOutputStream()
            document.save(out)
            out.toByteArray()
        }

    /** A page carrying [text] on one line, or blank, as a scan's page reads, when null. */
    private fun page(
        document: PDDocument,
        text: String?
    ) {
        val page = PDPage()
        document.addPage(page)
        if (text == null) return
        PDPageContentStream(document, page).use { content ->
            content.beginText()
            content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            content.newLineAtOffset(50f, 700f)
            content.showText(text)
            content.endText()
        }
    }

    @Test
    fun `should read a statement with a text layer as its text`() {
        val document =
            StatementDocument.of(
                pdf(listOf("STATEMENT DATE 15 Jan 2027", "02 JAN  SHOP A  12.50"))
            )

        assertThat(document).isInstanceOfSatisfying(StatementDocument.Text::class.java) {
            assertThat(it.text).contains("STATEMENT DATE 15 Jan 2027", "02 JAN  SHOP A  12.50")
        }
    }

    @Test
    fun `should render a scanned statement, one image a page`() {
        val document = StatementDocument.of(pdf(listOf(null, null)))

        assertThat(document).isInstanceOfSatisfying(StatementDocument.Pages::class.java) { pages ->
            assertThat(pages.pages).hasSize(2)
            assertThat(pages.pages.map { it.mediaType }).containsOnly("image/jpeg")
            assertThat(
                ImageIO.read(
                    pages.pages
                        .first()
                        .bytes
                        .inputStream()
                )
            ).isNotNull
        }
    }

    @Test
    fun `should take an image as one page`() {
        val png = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 2)

        val document = StatementDocument.of(png)

        assertThat(document).isInstanceOfSatisfying(StatementDocument.Pages::class.java) {
            assertThat(it.pages.single().bytes).isEqualTo(png)
        }
    }

    @Test
    fun `should know nothing else`() {
        assertThat(StatementDocument.of("PK\u0003\u0004 a word file".toByteArray())).isNull()
    }

    @Test
    fun `should refuse a scanned statement with more pages than it will render`() {
        val scan = pdf(List(StatementDocument.MAX_PAGES + 1) { null })

        assertThatThrownBy { StatementDocument.of(scan) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("pages")
    }

    @Test
    fun `should refuse a statement that is password protected or broken`() {
        assertThatThrownBy { StatementDocument.of(pdf(listOf("SECRET"), protect = true)) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("password")
        assertThatThrownBy { StatementDocument.of("%PDF-1.7 truncated".toByteArray()) }
            .isInstanceOf(UnreadableStatementException::class.java)
    }
}