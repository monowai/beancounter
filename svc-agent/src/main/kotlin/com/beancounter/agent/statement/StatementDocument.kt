package com.beancounter.agent.statement

import com.beancounter.agent.screenshot.ImageFormat
import com.beancounter.agent.screenshot.Screenshot
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.ImageIO

/**
 * An uploaded card statement in the form the model reads it: the text of a PDF that
 * has a text layer, which is exact and cheap, or images of its pages for a scan or a
 * photo. Held in memory for one read and never stored.
 */
sealed interface StatementDocument {
    /** The statement's text, page after page, laid out as printed. */
    class Text(
        val text: String
    ) : StatementDocument

    /** One image a page. */
    class Pages(
        val pages: List<Screenshot>
    ) : StatementDocument

    companion object {
        /** A statement longer than this is refused rather than read. */
        const val MAX_PAGES = 12

        /** Fewer letters and digits than this in a PDF's text layer means it is a scan. */
        private const val MIN_TEXT = 20
        private const val SCAN_DPI = 150f
        private val PDF = "%PDF-".toByteArray(Charsets.ISO_8859_1)

        /**
         * [bytes] as a statement the model can read, known by the bytes and not by a declared
         * content type; null when they are neither a PDF nor an image.
         *
         * @throws UnreadableStatementException for a PDF that cannot be opened, is password
         * protected or has more than [MAX_PAGES] pages
         */
        fun of(bytes: ByteArray): StatementDocument? {
            if (bytes.size >= PDF.size && PDF.indices.all { bytes[it] == PDF[it] }) return pdf(bytes)
            return ImageFormat.of(bytes)?.let { Pages(listOf(Screenshot(bytes, it.mediaType))) }
        }

        private fun pdf(bytes: ByteArray): StatementDocument =
            try {
                Loader.loadPDF(bytes).use { document ->
                    if (document.numberOfPages > MAX_PAGES) {
                        throw UnreadableStatementException("The statement has more than $MAX_PAGES pages")
                    }
                    val text = PDFTextStripper().apply { sortByPosition = true }.getText(document)
                    if (text.count(Char::isLetterOrDigit) >= MIN_TEXT) Text(text) else Pages(rendered(document))
                }
            } catch (e: InvalidPasswordException) {
                throw UnreadableStatementException("The statement is password protected", e)
            } catch (e: IOException) {
                throw UnreadableStatementException("The statement is not a readable PDF", e)
            }

        private fun rendered(document: PDDocument): List<Screenshot> {
            val renderer = PDFRenderer(document)
            return (0 until document.numberOfPages).map { page ->
                val out = ByteArrayOutputStream()
                ImageIO.write(renderer.renderImageWithDPI(page, SCAN_DPI, ImageType.RGB), "png", out)
                Screenshot(out.toByteArray(), ImageFormat.PNG.mediaType)
            }
        }
    }
}