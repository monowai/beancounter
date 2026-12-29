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

/** Which statement the user says they uploaded: it decides how a page is scrubbed and split. */
enum class StatementKind {
    CARD,
    BANK
}

/**
 * An uploaded card or bank account statement as the pages the model reads, one at a time: the text of each
 * page of a PDF that has a text layer, which is exact and cheap, or images of its pages for a
 * scan or a photo. Of a PDF with text, only the first page (where the statement date is
 * printed) and the pages that print a transaction are kept: the points tables, terms and
 * offers a bank adds are never sent, and each page is scrubbed as its [StatementKind] needs
 * ([StatementScrubber.scrub]). A card carried over from the page
 * before is a page of its own, so its figures are not read with those of the next card. An image
 * cannot be scrubbed: it is sent whole, so it is made only with the user's consent. Held in
 * memory for one read and never stored.
 *
 * @property csv a card's transactions before its statement, which has no pages
 * @property printedNumbers the card and account numbers a PDF's text prints whole; null for a scan or an image, which
 * has no text. The model is sent them masked; they are kept here so that a bank account can be given its own. Unmasked:
 * never log them or send them on
 */
class StatementDocument(
    val pages: List<StatementPage>,
    val csv: UnbilledCsv? = null,
    val printedNumbers: List<String>? = null
) {
    init {
        require(csv == null || pages.isEmpty()) { "A CSV has no pages" }
    }

    companion object {
        /** A statement longer than this is refused rather than read. */
        const val MAX_PAGES = 12

        /** Fewer letters and digits than this in a PDF's text layer means it is a scan. */
        private const val MIN_TEXT = 20
        private const val SCAN_DPI = 150f
        private val PDF = "%PDF-".toByteArray(Charsets.ISO_8859_1)

        /**
         * [bytes] as a statement the model can read, known by the bytes and not by a declared
         * content type; null when they are neither a PDF, an image nor an [UnbilledCsv]. A scan or an image is
         * made into pages only with [consent], before any page is rendered.
         *
         * @throws UnreadableStatementException for a PDF that cannot be opened, is password
         * protected or has more than [MAX_PAGES] pages, and for an [UnbilledCsv] that is
         * too large or uploaded as a bank account's
         * @throws ImageConsentRequiredException for a scan or an image without [consent]
         */
        fun of(
            bytes: ByteArray,
            consent: Boolean = false,
            kind: StatementKind = StatementKind.CARD
        ): StatementDocument? {
            if (bytes.size >= PDF.size && PDF.indices.all { bytes[it] == PDF[it] }) return pdf(bytes, consent, kind)
            val format = ImageFormat.of(bytes) ?: return csv(bytes, kind)
            consented(consent)
            return StatementDocument(listOf(StatementPage.Image(Screenshot(bytes, format.mediaType))))
        }

        private fun csv(
            bytes: ByteArray,
            kind: StatementKind
        ): StatementDocument? {
            val csv = UnbilledCsv.of(bytes) ?: return null
            if (kind != StatementKind.CARD) {
                throw UnreadableStatementException("This is a card's transactions, not a bank account's")
            }
            return StatementDocument(emptyList(), csv)
        }

        private fun consented(consent: Boolean) {
            if (!consent) throw ImageConsentRequiredException()
        }

        private fun pdf(
            bytes: ByteArray,
            consent: Boolean,
            kind: StatementKind
        ): StatementDocument =
            try {
                Loader.loadPDF(bytes).use { document ->
                    if (document.numberOfPages > MAX_PAGES) {
                        throw UnreadableStatementException("The statement has more than $MAX_PAGES pages")
                    }
                    val texts = texts(document)
                    if (texts.sumOf { it.count(Char::isLetterOrDigit) } >= MIN_TEXT) {
                        StatementDocument(
                            pages = scrubbed(read(texts), kind).map(StatementPage::Text),
                            printedNumbers = texts.flatMap(AccountNumbers::whole)
                        )
                    } else {
                        consented(consent)
                        StatementDocument(rendered(document))
                    }
                }
            } catch (e: InvalidPasswordException) {
                throw UnreadableStatementException("The statement is password protected", e)
            } catch (e: IOException) {
                throw UnreadableStatementException("The statement is not a readable PDF", e)
            }

        private fun scrubbed(
            texts: List<String>,
            kind: StatementKind
        ): List<String> =
            texts
                .map { StatementScrubber.scrub(it, kind) }
                .flatMapIndexed { page, text ->
                    if (page == 0 || kind == StatementKind.BANK) listOf(text) else parted(text)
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
            if (texts.none(StatementScrubber.TRANSACTION::containsMatchIn)) return texts
            return texts.filterIndexed {
                page,
                text
                ->
                page == 0 || StatementScrubber.TRANSACTION.containsMatchIn(text)
            }
        }

        /** [text] parted at its first card heading when figures of a card carried over are printed above it. */
        private fun parted(text: String): List<String> {
            val lines = text.lines()
            val carried = lines.takeWhile { !StatementScrubber.isCardHeading(it) }
            if (carried.size == lines.size || carried.none(StatementScrubber::printsAmount)) return listOf(text)
            return listOf(carried, lines.drop(carried.size)).map { it.joinToString("\n") }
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

/** A scan or an image of a statement, which reaches the model whole, without the user's consent to that. */
class ImageConsentRequiredException :
    RuntimeException("An image of a statement is sent whole: consent to it before it is read")