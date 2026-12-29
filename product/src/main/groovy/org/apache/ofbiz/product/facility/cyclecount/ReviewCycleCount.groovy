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

import org.apache.ofbiz.base.util.UtilFormatOut
import org.apache.ofbiz.base.util.UtilProperties
import org.apache.ofbiz.base.util.UtilValidate
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator
import org.apache.ofbiz.base.util.collections.PagedList

/*
 * Data preparation for the Review Count screen: the Count Items waiting for a Supervisor's decision.
 *
 * By default the list holds the submitted items; the Supervisor can switch it to the rejected ones. Only items of a Cycle
 * Count that is approved or in review are listed. Each row is enriched with what the decision needs and the entity does
 * not store: the product name, the variance between counted and system quantity, the
 * quantity on hand right now, and when the item was submitted. The list is ordered by that submitted date, latest first.
 */

// Written back to the parameters on purpose: the filter form reads them, so the status it opens with is the one listed.
parameters.itemStatusId = parameters.itemStatusId ?: 'INV_CNTI_SUBMITTED'

List<EntityCondition> conditions = [
        EntityCondition.makeCondition('statusId', EntityOperator.EQUALS, parameters.itemStatusId),
        EntityCondition.makeCondition('countStatusId', EntityOperator.IN, ['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'])]
// The filter parameters carry a review prefix so they never collide with the fields of a row that an action posts back.
[reviewInventoryCountId: 'inventoryCountId', reviewFacilityId: 'facilityId', reviewProductId: 'productId',
 reviewLocationSeqId: 'locationSeqId', reviewCountedBy: 'countedByUserLogin'].each { String parameter, String field ->
    if (parameters[parameter]) {
        conditions << EntityCondition.makeCondition(field, EntityOperator.EQUALS, parameters[parameter])
    }
}

// Latest submission first; an item that was never submitted goes last.
PagedList<GenericValue> pagedItems = from('InventoryCountItemAndCount').where(conditions)
        .orderBy('-submittedDate NULLS LAST', 'dueDate', 'inventoryCountId', 'itemSeqId')
        .queryPagedList(viewIndex, viewSize)
List<GenericValue> items = pagedItems.getData()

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

boolean canDecide = security.hasEntityPermission('FACILITY', '_UPDATE', userLogin)
context.reviewItems = items.collect { GenericValue item ->
    Map row = new HashMap(item.getAllFields())
    row.internalName = productNames[item.productId]
    row.canDecide = canDecide
    row.onHandNow = onHandNow[item.inventoryItemId]
    // Stock that moved since the count was submitted is highlighted. <=> ignores the scale of the two numbers.
    row.stockMoved = row.onHandNow != null && item.systemQuantityOnHand != null &&
            (row.onHandNow <=> item.systemQuantityOnHand) != 0
    if (item.quantity != null && item.systemQuantityOnHand != null) {
        row.variance = item.quantity - item.systemQuantityOnHand
    }
    // Accept applies the variance to the stock as it is now, which need not end at the counted quantity.
    if (row.variance != null && row.onHandNow != null) {
        Map quantities = [onHand: row.onHandNow, newOnHand: row.onHandNow + row.variance, variance: row.variance]
                .collectEntries { String name, BigDecimal value ->
                    [name, UtilFormatOut.formatDecimalNumber(value, '#,##0.00####', locale)]
                }
        row.expectedQuantityOnHand = row.onHandNow.toPlainString()
        row.acceptConfirmation = UtilProperties.getMessage('ProductUiLabels', 'ProductCycleCountConfirmAccept', quantities, locale)
    }
    return row
}
context.reviewItemsSize = pagedItems.getSize()
