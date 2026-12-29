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

import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator

/*
 * Data preparation for the View Cycle Count screen: one Cycle Count with its Count Items.
 *
 * Each item row is enriched with what the grid needs but the entity does not store: the product name, the facility of
 * its count (for the location and inventory item links) and the variance between counted and system quantity. Progress
 * (terminal items out of all items) is derived here at read time, as on the Manage Count screen.
 */

GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
context.inventoryCount = inventoryCount
// After an upload the service results (the summary and the skipped rows) are among the request attributes.
// They are read from the request attributes, not from parameters, which also carry the query string a user can type.
String importSummary = request.getAttribute('importSummary')
if (importSummary) {
    String fileName = parameters._uploadedFile_fileName
    context.importSummaryText = fileName ? "${fileName}: ${importSummary}".toString() : importSummary
    context.importSkippedRows = request.getAttribute('skippedRows')
}
// Controls that change the count are offered only to a user the services would allow.
boolean canUpdate = security.hasEntityPermission('FACILITY', '_UPDATE', userLogin)
context.countOpen = inventoryCount && ['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId)
if (inventoryCount) {
    // Who the uploaded counts can be credited to: the user uploading, who is preselected, and the facility's counters.
    List<Map> counters = InventoryCountWorker.facilityCounters(delegator, inventoryCount.facilityId)
    if (!counters.any { Map counter -> counter.userLoginId == userLogin.userLoginId }) {
        counters.add(0, [userLoginId: userLogin.userLoginId, description: userLogin.userLoginId])
    }
    context.counterOptions = counters

    List<GenericValue> items = from('InventoryCountItem').where('inventoryCountId', inventoryCount.inventoryCountId)
            .orderBy('itemSeqId').queryList()

    Map<String, String> productNames = [:]
    List<String> productIds = items*.productId.unique()
    // Looked up in chunks, to stay under the limit a database puts on the values of one IN condition.
    int chunkSize = 500
    productIds.collate(chunkSize).each { List<String> chunk ->
        List<GenericValue> products = from('Product')
                .where(EntityCondition.makeCondition('productId', EntityOperator.IN, chunk))
                .select('productId', 'internalName').queryList()
        products.each { GenericValue product ->
            productNames[product.productId] = product.internalName
        }
    }

    // An item is submitted once; any further Submitted row in its audit log is a Supervisor's correction of its quantity.
    Map<String, Integer> submittedRows = [:].withDefault { 0 }
    from('InventoryCountStatus').where(inventoryCountId: inventoryCount.inventoryCountId, statusId: 'INV_CNTI_SUBMITTED')
            .queryList().each { GenericValue audit -> submittedRows[audit.itemSeqId] += 1 }
    boolean countOpenForCorrection = ['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId)

    // Where the counted stock came from: the container, lot and date received of each inventory item.
    Map<String, GenericValue> inventoryItems = [:]
    items*.inventoryItemId.unique().collate(chunkSize).each { List<String> chunk ->
        List<GenericValue> sources = from('InventoryItem')
                .where(EntityCondition.makeCondition('inventoryItemId', EntityOperator.IN, chunk))
                .select('inventoryItemId', 'containerId', 'lotId', 'datetimeReceived').queryList()
        sources.each { GenericValue inventoryItem ->
            inventoryItems[inventoryItem.inventoryItemId] = inventoryItem
        }
    }

    List<Map> inventoryCountItems = items.collect { GenericValue item ->
        Map row = new HashMap(item.getAllFields())
        row.facilityId = inventoryCount.facilityId
        row.internalName = productNames[item.productId]
        row.containerId = inventoryItems[item.inventoryItemId]?.containerId
        row.lotId = inventoryItems[item.inventoryItemId]?.lotId
        row.datetimeReceived = inventoryItems[item.inventoryItemId]?.datetimeReceived
        row.quantityEdited = submittedRows[item.itemSeqId] > 1
        row.quantityEditable = canUpdate && countOpenForCorrection && item.statusId == 'INV_CNTI_SUBMITTED'
        // An item that has not been submitted can be cancelled while the count is still open to change; a submitted one is rejected.
        row.cancellable = canUpdate && ['INV_COUNT_CREATED', 'INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId) &&
                item.statusId == 'INV_CNTI_CREATED'
        if (item.quantity != null && item.systemQuantityOnHand != null) {
            row.variance = item.quantity - item.systemQuantityOnHand
        }
        return row
    }
    context.inventoryCountItems = inventoryCountItems
    context.canCancelItems = inventoryCountItems.any { Map row -> row.cancellable }
    context.totalItems = items.size()
    context.terminalItems = items.count { GenericValue item ->
        ['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_CANCELLED'].contains(item.statusId)
    }
    // Complete is offered only for a count in review with items, all of which have an outcome; the service checks it again.
    context.canComplete = inventoryCount.statusId == 'INV_COUNT_REVIEW' && items && context.terminalItems == items.size()
}
