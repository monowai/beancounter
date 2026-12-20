package com.beancounter.marketdata.trn.io.csv

import com.beancounter.marketdata.trn.io.TrnIoDefinition.Columns
import com.beancounter.marketdata.trn.io.csv.CsvRowMapping.BC_COLUMNS

/**
 * The caller reference of each mapped row, worked out as bc-view's `csvMapping.ts` does, down
 * to the hash, so the web and the phone give one file the same references.
 */
internal object CallerRefs {
    // FNV-1a 32-bit, as published: offset basis and prime.
    private const val FNV_OFFSET_BASIS = 0x811c9dc5L
    private const val FNV_PRIME = 0x01000193
    private const val HEX = 16
    private const val HASH_HEX_DIGITS = 8

    private val CONTENT_KEY = listOf(Columns.Date, Columns.Type, Columns.Code, Columns.Quantity, Columns.Price)

    /** FNV-1a over UTF-16 code units, as JavaScript's `charCodeAt` reads them. */
    private fun fnv1a(text: String): String {
        var hash = FNV_OFFSET_BASIS.toInt()
        for (char in text) {
            hash = (hash xor char.code) * FNV_PRIME
        }
        return Integer.toUnsignedString(hash, HEX).padStart(HASH_HEX_DIGITS, '0')
    }

    private fun refKey(
        batch: String,
        callerId: String
    ): String = "$batch|$callerId"

    /**
     * Each row's caller reference, which the import uses to update a row recorded before. The
     * batch is the mapped Batch, else the trade date as YYYYMMDD. The id is the mapped ID, else
     * a key from the row's content, numbered when the same content repeats, so re-importing the
     * file gives the same references. A mapped ID that repeats in its batch stops the later row.
     */
    fun withCallerRefs(rows: List<MappedRow>): List<MappedRow> {
        val used = mutableSetOf<String>()
        return rows.map { row ->
            fun get(column: Columns): String = row.values[BC_COLUMNS.indexOf(column)]
            val problems = row.problems.toMutableList()
            val batch = get(Columns.Batch).ifEmpty { get(Columns.Date).replace("-", "") }
            val mappedId = get(Columns.CallerId)
            val callerId =
                if (mappedId.isNotEmpty()) {
                    if (refKey(batch, mappedId) in used) problems += "ID \"$mappedId\" is already used in batch $batch"
                    mappedId
                } else {
                    val hash = fnv1a(CONTENT_KEY.joinToString("|") { get(it) })
                    val key = "${get(Columns.Code)}-${get(Columns.Type)}-$hash"
                    // The same content again: number it, from 2.
                    (sequenceOf(key) + generateSequence(2) { it + 1 }.map { "$key-$it" })
                        .first { refKey(batch, it) !in used }
                }
            used += refKey(batch, callerId)
            val values = row.values.toMutableList()
            values[BC_COLUMNS.indexOf(Columns.Batch)] = batch
            values[BC_COLUMNS.indexOf(Columns.CallerId)] = callerId
            MappedRow(values, problems)
        }
    }
}