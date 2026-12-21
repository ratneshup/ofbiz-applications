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
import org.apache.commons.csv.CSVPrinter
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator

/*
 * The CSV a worker takes away to count with, away from the system.
 */

/**
 * Build the CSV of the Count Items of a Cycle Count that are still waiting to be counted: the items that are created,
 * assigned or in progress.
 *
 * It holds only what is needed to find and count the stock: the count and item keys, the product, the location, the container ID,
 * the assigned worker, and an empty Counted Quantity column to fill in. The system quantity is deliberately left out, so
 * that the count stays blind and is not biased by what the system expects to find. The two key columns, and the counted
 * quantity, are what the matching upload of the filled-in file reads back.
 *
 * The text starts with a byte order mark so that spreadsheets read the product names as UTF-8, and text cells that a
 * spreadsheet could take for a formula are prefixed with a quote.
 * @return Map with the csvContent, the fileName and the number of items exported.
 */
Map exportInventoryCountCsv() {
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    // Counting starts at approval, and the upload of the filled-in file is accepted only from then on.
    require(InventoryCountStatuses.COUNT_OPEN.contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountStatuses.describe(delegator, inventoryCount.statusId)])
    List<GenericValue> items = from('InventoryCountItem')
            .where(EntityCondition.makeCondition([
                    EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, inventoryCount.inventoryCountId),
                    EntityCondition.makeCondition('statusId', EntityOperator.IN,
                            InventoryCountStatuses.ITEM_COUNTABLE)]))
            .orderBy('itemSeqId').queryList()
    require(items as boolean, 'ProductUiLabels', 'ProductCycleCountNothingToExport',
            [inventoryCountId: inventoryCount.inventoryCountId])

    // The ids are looked up in chunks, so that a count with many items stays under the limit a database puts on the values
    // of one IN condition.
    int chunkSize = 500
    Map<String, String> productNames = [:]
    items*.productId.unique().collate(chunkSize).each { List<String> productIds ->
        List<GenericValue> products = from('Product')
                .where(EntityCondition.makeCondition('productId', EntityOperator.IN, productIds))
                .select('productId', 'internalName').queryList()
        products.each { GenericValue product ->
            productNames[product.productId] = product.internalName
        }
    }
    Map<String, String> containers = [:]
    items*.inventoryItemId.unique().collate(chunkSize).each { List<String> inventoryItemIds ->
        List<GenericValue> inventoryItems = from('InventoryItem')
                .where(EntityCondition.makeCondition('inventoryItemId', EntityOperator.IN, inventoryItemIds))
                .select('inventoryItemId', 'containerId').queryList()
        inventoryItems.each { GenericValue inventoryItem ->
            containers[inventoryItem.inventoryItemId] = inventoryItem.containerId
        }
    }

    StringWriter writer = new StringWriter()
    writer.write('\uFEFF')
    CSVFormat format = CSVFormat.DEFAULT.builder().setHeader(exportColumns() as String[]).build()
    CSVPrinter printer = new CSVPrinter(writer, format)
    items.each { GenericValue item ->
        printer.printRecord(item.inventoryCountId, item.itemSeqId, spreadsheetSafe(item.productId),
                spreadsheetSafe(productNames[item.productId]), spreadsheetSafe(item.locationSeqId),
                spreadsheetSafe(containers[item.inventoryItemId]), spreadsheetSafe(item.countedByUserLogin), '')
    }
    printer.flush()

    return success([csvContent: writer.toString(), fileName: "cycle-count-${inventoryCount.inventoryCountId}.csv".toString(),
                    itemCount: items.size()])
}

/**
 * The columns of the export, in order. The upload of the filled-in file reads the same names.
 * @return the column names
 */
private List<String> exportColumns() {
    return ['inventoryCountId', 'itemSeqId', 'productId', 'productName', 'locationSeqId', 'containerId', 'assignedTo',
            'countedQuantity']
}

/**
 * Prefix a text cell that a spreadsheet would read as a formula with a quote, so that opening the file cannot run anything.
 * @return the cell text, an empty text for null
 */
private String spreadsheetSafe(String text) {
    if (!text) {
        return ''
    }
    return '=+-@\t\r'.contains(text.substring(0, 1)) ? "'" + text : text
}
