/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
*/
package org.apache.ofbiz.product.facility.cyclecount

import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVParser
import org.apache.commons.csv.CSVRecord
import org.apache.ofbiz.base.util.UtilProperties
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.service.GenericServiceException
import org.apache.ofbiz.service.ServiceUtil

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/*
 * The upload of a Cycle Count CSV that workers filled in away from the system (see exportInventoryCountCsv).
 */

/**
 * Read the counted quantities of a filled-in Cycle Count CSV and submit them, one Count Item per row.
 *
 * The file arrives as the uploaded bytes, as in OFBiz's other CSV imports (importInvoice, importParty): it is decoded here, as
 * UTF-8 or, for a spreadsheet saved in a Windows code page, as ISO-8859-1, and parsed with the commons-csv builder. A file that
 * cannot be parsed is refused with the place of the fault in the message, and nothing is applied.
 *
 * The file must have the inventoryCountId, itemSeqId and countedQuantity columns, in any order and in any letter case;
 * comma or semicolon separated, with or without a byte order mark. Rows are independent: a row that cannot be applied is
 * skipped and reported with its reason, and every other row is still applied, each in a transaction of its own, so that
 * a bad row can never undo a good one. Uploading the same file again is safe, since rows already counted are skipped.
 *
 * A row is skipped when it names another Cycle Count or an unknown item, repeats an item of the file, has a counted
 * quantity that is not a plain non-negative number, or names an item that cannot be counted now. Created and
 * in-progress items are submitted. A row with an empty counted
 * quantity is simply a count not yet made, and is neither applied nor reported as an error.
 * @return Map with the rows read, the items submitted for review and completed, the rows left blank, and the skipped rows
 * (each with its row number, item sequence and reason).
 */
Map importInventoryCountCsv() {
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])

    ByteBuffer fileBytes = parameters.uploadedFile
    require(fileBytes != null && fileBytes.hasRemaining(), 'ProductUiLabels', 'ProductCycleCountNoFile')
    int maxFileBytes = UtilProperties.getPropertyAsInteger('facility', 'cyclecount.import.max.file.bytes', 5000000)
    require(fileBytes.remaining() <= maxFileBytes, 'ProductUiLabels', 'ProductCycleCountFileTooLarge',
            [maxMegaBytes: maxFileBytes.intdiv(1000000)])
    // A spreadsheet saved under a .csv name is the usual way a file goes wrong: say so rather than report a parser fault.
    require(!looksLikeSpreadsheetDocument(fileBytes), 'ProductUiLabels', 'ProductCycleCountCsvIsSpreadsheet')
    require(!looksBinary(fileBytes), 'ProductUiLabels', 'ProductCycleCountCsvNotText')
    List<CSVRecord> records
    try {
        records = parseRecords(decode(fileBytes))
    } catch (UncheckedIOException | IOException | IllegalArgumentException e) {
        // commons-csv reports a fault in the file, such as a stray character after a closing quote, with its line and position.
        return error('ProductUiLabels', 'ProductCycleCountCsvUnreadable', [detail: (e.cause?.message ?: e.message) as String])
    }
    require(records as boolean, 'ProductUiLabels', 'ProductCycleCountCsvNoRows')
    Set<String> headers = records[0].parser.headerNames*.toLowerCase() as Set
    String missingColumn = ['inventorycountid', 'itemseqid', 'countedquantity'].find { !headers.contains(it) }
    require(!missingColumn, 'ProductUiLabels', 'ProductCycleCountCsvMissingColumn', [column: missingColumn])
    int maxRows = UtilProperties.getPropertyAsInteger('facility', 'cyclecount.import.max.rows', 2000)
    require(records.size() <= maxRows, 'ProductUiLabels', 'ProductCycleCountCsvTooManyRows',
            [maxRows: maxRows])

    Map<String, GenericValue> items = [:]
    from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId).queryList().each { GenericValue item ->
        items[seqKey(item.itemSeqId)] = item
    }
    Set<String> seen = [] as Set
    List<Map> skippedRows = []
    int submitted = 0
    int completed = 0
    int blank = 0
    records.eachWithIndex { CSVRecord record, int index ->
        int rowNumber = index + 2
        // A row shorter than the header, as a spreadsheet writes when trailing cells are empty, has no value for the missing
        // columns. Reading one with get() would throw and abort the file, so a missing cell is read as empty.
        String itemSeqId = cell(record, 'itemSeqId')
        String quantityText = cell(record, 'countedQuantity')
        if (!quantityText) {
            blank++
            return
        }
        String skipReason = null
        GenericValue item = items[seqKey(itemSeqId)]
        if (cell(record, 'inventoryCountId') != inventoryCount.inventoryCountId) {
            skipReason = reason('ProductCycleCountSkipOtherCount', [inventoryCountId: cell(record, 'inventoryCountId')])
        } else if (!item) {
            skipReason = reason('ProductCycleCountSkipItemNotFound', [:])
        } else if (!seen.add(seqKey(itemSeqId))) {
            skipReason = reason('ProductCycleCountSkipDuplicate', [:])
        } else if (!(quantityText ==~ /\d{1,12}(\.\d{1,6})?/)) {
            skipReason = reason('ProductCycleCountSkipInvalidQuantity', [quantity: quantityText])
        } else if (!['INV_CNTI_CREATED', 'INV_CNTI_IN_PROGRESS'].contains(item.statusId)) {
            String statusDescription = InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)
            skipReason = reason('ProductCycleCountSkipAlreadyCounted', [status: statusDescription])
        }
        if (!skipReason) {
            // A transaction of its own for each row, so that a failure undoes only that row. The service engine throws, rather
            // than returns, a permission or validation failure, so both are caught: one row must not abort the whole file.
            try {
                Map submitResult = dispatcher.runSync('submitInventoryCountItem', [inventoryCountId: inventoryCount.inventoryCountId,
                        itemSeqId: item.itemSeqId, quantity: new BigDecimal(quantityText), userLogin: parameters.userLogin], 600, true)
                if (ServiceUtil.isError(submitResult)) {
                    skipReason = ServiceUtil.getErrorMessage(submitResult)
                } else if (submitResult.outcomeStatusId == 'INV_CNTI_COMPLETED') {
                    completed++
                } else {
                    submitted++
                }
            } catch (GenericServiceException e) {
                skipReason = e.message
            }
        }
        if (skipReason) {
            skippedRows << [rowNumber: rowNumber, itemSeqId: itemSeqId, reason: skipReason]
        }
    }

    String summary = label('ProductUiLabels', 'ProductCycleCountImported',
            [submitted: submitted, completed: completed, skipped: skippedRows.size(), blank: blank])
    return success(summary, [importSummary: summary, rowsRead: records.size(), submittedCount: submitted, completedCount: completed,
                             blankCount: blank, skippedCount: skippedRows.size(), skippedRows: skippedRows])
}

/**
 * Parse the CSV text: comma or semicolon separated (a spreadsheet in some locales saves with semicolons), with a header
 * row, a leading byte order mark tolerated, and header names matched whatever their letter case.
 * @return the data records
 */
private List<CSVRecord> parseRecords(String csv) {
    String text = csv.startsWith('\uFEFF') ? csv.substring(1) : csv
    String headerLine = text.readLines().find { it.trim() } ?: ''
    char delimiter = headerLine.contains(';') && !headerLine.contains(',') ? ';' as char : ',' as char
    CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setHeader().setSkipHeaderRecord(true)
            .setAllowMissingColumnNames(true).setIgnoreEmptyLines(true).setIgnoreHeaderCase(true).setTrim(true).build()
    try (CSVParser parser = format.parse(new StringReader(text))) {
        return parser.getRecords()
    }
}

/**
 * Decode the uploaded bytes as UTF-8, or as ISO-8859-1 when they are not valid UTF-8, which is how a spreadsheet on Windows
 * saves text with accents. A leading byte order mark is dropped.
 * @return the file text
 */
private String decode(ByteBuffer fileBytes) {
    String text
    try {
        text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(fileBytes.duplicate()).toString()
    } catch (CharacterCodingException ignored) {
        text = StandardCharsets.ISO_8859_1.decode(fileBytes.duplicate()).toString()
    }
    return text.startsWith('\uFEFF') ? text.substring(1) : text
}

/**
 * The text of a skip reason.
 * @return the localised reason
 */
private String reason(String labelKey, Map args) {
    return label('ProductUiLabels', labelKey, args)
}

/**
 * Whether the bytes are a zip archive, which is what a Numbers, Excel or OpenDocument spreadsheet is inside, rather than
 * the plain text of a CSV.
 * @return true for the zip signature at the start
 */
private boolean looksLikeSpreadsheetDocument(ByteBuffer fileBytes) {
    ByteBuffer bytes = fileBytes.duplicate()
    return bytes.remaining() >= 4 && bytes.get() == 0x50 && bytes.get() == 0x4B && bytes.get() == 0x03 && bytes.get() == 0x04
}

/**
 * Whether the start of the file holds a null byte, which text never does: a document, an image or any other binary file.
 * @return true when the file is not plain text
 */
private boolean looksBinary(ByteBuffer fileBytes) {
    ByteBuffer bytes = fileBytes.duplicate()
    int toCheck = Math.min(bytes.remaining(), 8192)
    for (int i = 0; i < toCheck; i++) {
        if (bytes.get() == 0) {
            return true
        }
    }
    return false
}

/**
 * The value of a column in a CSV row, or null when the row is shorter than the header and has no such cell.
 */
private String cell(CSVRecord record, String column) {
    return record.isSet(column) ? record.get(column) : null
}

/**
 * Key used to match a CSV item number to a count item. Spreadsheets turn 00001 into 1 when a file is opened and saved, so
 * numeric sequence ids are compared without their leading zeros.
 * @return the id without leading zeros when it is all digits, otherwise the id as given
 */
private String seqKey(String itemSeqId) {
    String trimmed = itemSeqId?.trim()
    return trimmed ==~ /\d+/ ? trimmed.replaceFirst(/^0+(?=\d)/, '') : trimmed
}
