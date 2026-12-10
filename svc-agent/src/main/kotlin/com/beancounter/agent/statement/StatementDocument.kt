package com.beancounter.agent.statement

import com.beancounter.agent.vision.ImageFormat
import com.beancounter.agent.vision.Screenshot
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.ImageIO

/** One page of a statement as the model reads it: its text, or an image of it. */
sealed interface StatementPage {
    /** The page's text, laid out as printed. */
    class Text(
        val text: String
    ) : StatementPage

    /** An image of the page, for a scan or a photo. */
    class Image(
        val image: Screenshot
    ) : StatementPage
}

/**
 * An uploaded card statement as the pages the model reads, one at a time: the text of each
 * page of a PDF that has a text layer, which is exact and cheap, or images of its pages for a
 * scan or a photo. Of a PDF with text, only the first page (where the statement date is
 * printed) and the pages that print a transaction are kept: the points tables, terms and
 * offers a bank adds are never sent, and each page is [StatementScrubber.scrub]bed of the
 * card holder's name, address and card number. An image cannot be scrubbed: it is sent
 * whole, so only with the user's consent ([sentWhole]). Held in memory for one read and
 * never stored.
 */
class StatementDocument(
    val pages: List<StatementPage>
) {
    /** True when a page is an image, which reaches the model as it is, name and card number too. */
    val sentWhole: Boolean get() = pages.any { it is StatementPage.Image }

    companion object {
        /** A statement longer than this is refused rather than read. */
        const val MAX_PAGES = 12

        /** Fewer letters and digits than this in a PDF's text layer means it is a scan. */
        private const val MIN_TEXT = 20
        private const val SCAN_DPI = 150f
        private val PDF = "%PDF-".toByteArray(Charsets.ISO_8859_1)
        private val TRANSACTION = StatementScrubber.TRANSACTION

        /**
         * [bytes] as a statement the model can read, known by the bytes and not by a declared
         * content type; null when they are neither a PDF nor an image.
         *
         * @throws UnreadableStatementException for a PDF that cannot be opened, is password
         * protected or has more than [MAX_PAGES] pages
         */
        fun of(bytes: ByteArray): StatementDocument? {
            if (bytes.size >= PDF.size && PDF.indices.all { bytes[it] == PDF[it] }) return pdf(bytes)
            return ImageFormat
                .of(
                    bytes
                )?.let { StatementDocument(listOf(StatementPage.Image(Screenshot(bytes, it.mediaType)))) }
        }

        private fun pdf(bytes: ByteArray): StatementDocument =
            try {
                Loader.loadPDF(bytes).use { document ->
                    if (document.numberOfPages > MAX_PAGES) {
                        throw UnreadableStatementException("The statement has more than $MAX_PAGES pages")
                    }
                    val texts = texts(document)
                    if (texts.sumOf { it.count(Char::isLetterOrDigit) } >= MIN_TEXT) {
                        StatementDocument(read(texts).map { StatementPage.Text(StatementScrubber.scrub(it)) })
                    } else {
                        StatementDocument(rendered(document))
                    }
                }
            } catch (e: InvalidPasswordException) {
                throw UnreadableStatementException("The statement is password protected", e)
            } catch (e: IOException) {
                throw UnreadableStatementException("The statement is not a readable PDF", e)
            }

        private fun texts(document: PDDocument): List<String> {
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            return (1..document.numberOfPages).map { page ->
                stripper.startPage = page
                stripper.endPage = page
                stripper.getText(document)
            }
        }

        /** The first page and every page that prints a transaction; every page when none seems to. */
        private fun read(texts: List<String>): List<String> {
            if (texts.none(TRANSACTION::containsMatchIn)) return texts
            return texts.filterIndexed { page, text -> page == 0 || TRANSACTION.containsMatchIn(text) }
        }

        private fun rendered(document: PDDocument): List<StatementPage> {
            val renderer = PDFRenderer(document)
            return (0 until document.numberOfPages).map { page ->
                val out = ByteArrayOutputStream()
                ImageIO.write(renderer.renderImageWithDPI(page, SCAN_DPI, ImageType.RGB), "jpg", out)
                StatementPage.Image(Screenshot(out.toByteArray(), ImageFormat.JPEG.mediaType))
            }
        }
    }
}