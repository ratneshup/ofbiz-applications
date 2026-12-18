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

import java.sql.Timestamp

import org.apache.ofbiz.base.util.UtilValidate
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator

/*
 * Data preparation for the Review Count screen: the Count Items waiting for a Supervisor's decision.
 *
 * By default the list holds the submitted items; the Supervisor can switch it to the rejected ones, which can still be sent
 * to recount. Only items of a Cycle Count that is approved or in review are listed. Each row is enriched with what the
 * decision needs and the entity does not store: the product name, the variance between counted and system quantity, the
 * quantity on hand right now, and when the item was submitted. The list is ordered by that submitted date, latest first.
 */

// Written back to the parameters on purpose: the filter form reads them, so the status it opens with is the one listed.
parameters.itemStatusId = parameters.itemStatusId ?: 'INV_CNTI_SUBMITTED'

List<EntityCondition> conditions = [
        EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, parameters.itemStatusId),
        EntityCondition.makeCondition('countStatusId', EntityOperator.IN, InventoryCountStatuses.COUNT_OPEN)]
// The filter parameters carry a review prefix so they never collide with the fields of a row that an action posts back.
[reviewInventoryCountId: 'inventoryCountId', reviewFacilityId: 'facilityId', reviewProductId: 'productId',
 reviewLocationSeqId: 'locationSeqId', reviewCountedBy: 'countedByUserLogin'].each { String parameter, String field ->
    if (parameters[parameter]) {
        conditions << EntityCondition.makeCondition(field, EntityOperator.EQUALS, parameters[parameter])
    }
}

// The submitted date lives in the audit log, not on the item, so the database cannot order by it. The matching items are
// read whole, ordered here with the latest submission first, and the requested page is cut out of that order afterwards.
List<GenericValue> allItems = from('InventoryCountItemAndCount').where(conditions)
        .orderBy('dueDate', 'inventoryCountId', 'itemSeqId').queryList()

Map<String, Timestamp> submittedDates = [:]
if (UtilValidate.isNotEmpty(allItems)) {
    // The audit log is the record of when an item was submitted; ordered by date, the latest entry wins.
    List<GenericValue> submissions = from('InventoryCountStatus')
            .where(EntityCondition.makeCondition([
                    EntityCondition.makeCondition('inventoryCountId', EntityOperator.IN, allItems*.inventoryCountId.unique()),
                    EntityCondition.makeCondition('itemSeqId', EntityOperator.IN, allItems*.itemSeqId.unique()),
                    EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, 'INV_CNTI_SUBMITTED')]))
            .orderBy('statusDate').queryList()
    submissions.each { GenericValue submission ->
        submittedDates["${submission.inventoryCountId}:${submission.itemSeqId}".toString()] = submission.statusDate
    }
}

// Latest submission first; an item with no submission record (not expected) goes last. The sort is stable, so items
// submitted at the same moment keep the due date, count and item order of the query.
List<GenericValue> sortedItems = allItems.sort(false) { GenericValue a, GenericValue b ->
    Timestamp dateA = submittedDates["${a.inventoryCountId}:${a.itemSeqId}".toString()]
    Timestamp dateB = submittedDates["${b.inventoryCountId}:${b.itemSeqId}".toString()]
    if (dateA == null || dateB == null) {
        return dateA == null ? (dateB == null ? 0 : 1) : -1
    }
    return dateB <=> dateA
}
int pageStart = Math.min(viewIndex * viewSize, sortedItems.size())
List<GenericValue> items = sortedItems.subList(pageStart, Math.min(pageStart + viewSize, sortedItems.size()))

Map<String, String> productNames = [:]
Map<String, BigDecimal> onHandNow = [:]
if (UtilValidate.isNotEmpty(items)) {
    List<GenericValue> products = from('Product')
            .where(EntityCondition.makeCondition('productId', EntityOperator.IN, items*.productId.unique()))
            .select('productId', 'internalName').queryList()
    products.each { GenericValue product ->
        productNames[product.productId] = product.internalName
    }
    List<GenericValue> inventoryItems = from('InventoryItem')
            .where(EntityCondition.makeCondition('inventoryItemId', EntityOperator.IN, items*.inventoryItemId.unique()))
            .select('inventoryItemId', 'quantityOnHandTotal').queryList()
    inventoryItems.each { GenericValue inventoryItem ->
        onHandNow[inventoryItem.inventoryItemId] = inventoryItem.quantityOnHandTotal
    }
}

context.reviewItems = items.collect { GenericValue item ->
    Map row = new HashMap(item.getAllFields())
    row.internalName = productNames[item.productId]
    row.onHandNow = onHandNow[item.inventoryItemId]
    row.submittedDate = submittedDates["${item.inventoryCountId}:${item.itemSeqId}".toString()]
    if (item.quantity != null && item.systemQuantityOnHand != null) {
        row.variance = item.quantity - item.systemQuantityOnHand
    }
    return row
}
context.reviewItemsSize = sortedItems.size()
