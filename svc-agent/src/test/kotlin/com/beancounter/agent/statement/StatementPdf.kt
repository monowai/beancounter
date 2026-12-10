package com.beancounter.agent.statement

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.io.ByteArrayOutputStream

private const val LEADING = 14f

/**
 * A statement PDF built page by page, so no real statement is ever a fixture. Each page is
 * its text, one printed line for each line of it, or blank, as a scan's page reads, when null.
 */
fun statementPdf(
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
        content.setLeading(LEADING)
        content.newLineAtOffset(50f, 700f)
        text.lines().forEach { line ->
            content.showText(line)
            content.newLine()
        }
        content.endText()
    }
}