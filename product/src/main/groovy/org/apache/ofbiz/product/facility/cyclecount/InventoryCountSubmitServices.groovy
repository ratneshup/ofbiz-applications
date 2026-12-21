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

import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue

/*
 * The counting side of the Cycle Count workflow: submitting the quantity counted for a Count Item.
 */

/**
 * Submit the quantity counted for a Count Item.
 *
 * The counted quantity is stored together with a fresh snapshot of the quantity on hand, taken now rather than when the
 * item was created, because stock can legitimately move in between. Any variance between the two, however small, sends
 * the item to the Supervisor as submitted. An exact match needs no decision: the item is completed at once, no adjustment
 * is posted, and the last-counted date is stamped as an accepted count would.
 *
 * An item that is created or assigned but not yet started is started and submitted in one step, which is how a count made away from
 * the system, on a printed list or a spreadsheet, is entered afterwards. Nothing was held while the counting happened, so
 * stock that moved meanwhile shows up as variance.
 *
 * The count is credited to the worker the item is assigned to, or to the user submitting it when nobody is assigned.
 * @return Map with outcomeStatusId (INV_CNTI_SUBMITTED or INV_CNTI_COMPLETED), the variance and the on-hand snapshot.
 */
Map submitInventoryCountItem() {
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    BigDecimal counted = parameters.quantity
    require(counted >= BigDecimal.ZERO, 'ProductUiLabels', 'ProductCycleCountInvalidQuantity', [itemSeqId: item.itemSeqId])
    require(InventoryCountStatuses.ITEM_COUNTABLE.contains(item.statusId), 'ProductUiLabels', 'ProductCycleCountNotSubmittable',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountStatuses.describe(delegator, item.statusId)])
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    require(InventoryCountStatuses.COUNT_OPEN.contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountStatuses.describe(delegator, inventoryCount.statusId)])
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', item.inventoryItemId).queryOne()
    require(inventoryItem as boolean, 'ProductUiLabels', 'ProductCycleCountNothingToAccept', itemKey)

    if (item.statusId != 'INV_CNTI_IN_PROGRESS') {
        run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
                itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_IN_PROGRESS', expectedStatusId: item.statusId,
                changeReason: label('ProductUiLabels', 'ProductCycleCountStartedWithSubmit')])
    }

    BigDecimal systemQuantity = inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO
    BigDecimal variance = counted - systemQuantity
    Map fieldUpdates = [quantity: counted, systemQuantityOnHand: systemQuantity]
    if (!item.countedByUserLogin) {
        fieldUpdates.countedByUserLogin = parameters.userLogin.userLoginId
    }
    boolean exactMatch = variance == BigDecimal.ZERO
    String outcomeStatusId = exactMatch ? 'INV_CNTI_COMPLETED' : 'INV_CNTI_SUBMITTED'
    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: outcomeStatusId, expectedStatusId: 'INV_CNTI_IN_PROGRESS',
            changeReason: exactMatch ? label('ProductUiLabels', 'ProductCycleCountAutoCompleteReason') : parameters.changeReason]
            + fieldUpdates)
    if (exactMatch) {
        run(service: 'stampProductFacilityLocationCountDate', with: [productId: item.productId,
                facilityId: inventoryCount.facilityId, locationSeqId: item.locationSeqId, countDate: UtilDateTime.nowTimestamp()])
    }

    return success('ProductUiLabels', exactMatch ? 'ProductCycleCountAutoCompleted' : 'ProductCycleCountSubmitted',
            [itemSeqId: item.itemSeqId, inventoryCountId: item.inventoryCountId, counted: counted,
             systemQuantity: systemQuantity, variance: variance],
            [outcomeStatusId: outcomeStatusId, variance: variance, systemQuantityOnHand: systemQuantity])
}
